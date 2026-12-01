/*
 * This file is part of FlyCat.
 *
 * FlyCat is free software: you can redistribute it and/or modify
 * it under the terms of the GNU Affero General Public License as
 * published by the Free Software Foundation, either version 3 of the
 * License.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU Affero General Public License for more details.
 *
 * You should have received a copy of the GNU Affero General Public License
 * along with this program. If not, see <https://www.gnu.org/licenses/>.
 *
 * Copyright (c) YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

package com.suanran.dreambox.runtime.service.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.suanran.dreambox.core.util.AppBinding
import com.suanran.dreambox.core.util.AppBindingStore
import com.suanran.dreambox.runtime.api.constants.Components
import com.suanran.dreambox.runtime.service.R
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import timber.log.Timber

/**
 * Isolation guard: keeps bound apps offline while the main proxy is off.
 *
 * When the user stops DreamBox, the normal TUN disappears and a bound app would fall back to a
 * direct connection with the real IP. This service instead holds a minimal VPN interface that
 * captures only the bound packages (per-app allowed list) and blackholes their traffic: the TUN
 * descriptor is drained and discarded, nothing is forwarded, DNS included. Every other app
 * bypasses the interface entirely and keeps its normal direct network.
 *
 * The guard stops itself when no enabled binding remains, and is stopped explicitly before the
 * main proxy starts. It cannot survive a force-stop of DreamBox or a VPN permission revoke;
 * only the system "always-on VPN + block connections without VPN" lockdown covers those.
 */
class IsolationGuardService : VpnService() {

    private var tunFd: ParcelFileDescriptor? = null
    private var drainThread: Thread? = null
    private val guardScope = CoroutineScope(Dispatchers.IO)
    /** 已下 Shizuku 全断规则的 UID；守护正常退出时逐个恢复，进程被杀则规则留在 netd 里。 */
    private val firewallBlockedUids = mutableSetOf<Int>()
    private val frozenPackages = mutableSetOf<String>()
    private var residentJob: kotlinx.coroutines.Job? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification(emptyList()))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        establishGuard()
        return START_STICKY
    }

    override fun onRevoke() {
        Timber.i("Isolation guard revoked")
        closeTun()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        closeTun()
        clearFirewallBlocks()
        super.onDestroy()
    }

    /**
     * 强隔离增强：守护就位后给绑定应用下常驻内核规则（root 只放行 TUN 出口，梦盒进程
     * 被杀规则还在）；root 不可用时退回 Shizuku 全断规则。开了触发强停则一并强停。
     * 特权层不可用时静默跳过，VPN 守护本身照常工作。
     */
    private fun applyPrivilegedIsolation(bindings: List<AppBinding>) {
        guardScope.launch {
            val residentUids = mutableSetOf<Int>()
            val bindingUids = bindings.map { binding ->
                com.suanran.dreambox.runtime.service.session.AppBindingUids
                    .resolveUids(applicationContext, binding)
                    .also { residentUids += it }
            }
            // 1.220：全部绑定 UID 一次整批下发常驻规则，整批失败才逐个回落全断。
            val batchOk = residentUids.isNotEmpty() &&
                com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions.syncUidTunOnly(
                    residentUids.associateWith { true }
                )
            for ((index, binding) in bindings.withIndex()) {
                val uids = bindingUids[index]
                if (batchOk) {
                    for (uid in uids) {
                        com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions.clearUidNetworkingBlocks(
                            applicationContext,
                            uid,
                        )
                    }
                }
                if (!batchOk || uids.isEmpty()) {
                    for (uid in uids) {
                        if (com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions.setUidNetworkingBlocked(
                                applicationContext,
                                uid,
                                blocked = true,
                            )
                        ) {
                            firewallBlockedUids += uid
                        }
                    }
                }
            }
            val previousResidentUids = AppBindingStore.loadResidentUids(filesDir)
            val staleUids = previousResidentUids.filter { it !in residentUids }
            if (staleUids.isNotEmpty()) {
                com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions.syncUidTunOnly(
                    staleUids.associateWith { false }
                )
                for (uid in staleUids) {
                    com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions.clearUidNetworkingBlocks(
                        applicationContext,
                        uid,
                    )
                }
            }
            AppBindingStore.saveResidentUids(filesDir, residentUids.toList())
            if (AppBindingStore.loadForceStopOnTrip(filesDir)) {
                for (binding in bindings) {
                    for (userId in com.suanran.dreambox.runtime.service.session.AppBindingUids
                        .userIdsOf(binding)) {
                        com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions.forceStopPackage(
                            applicationContext,
                            binding.packageName,
                            userId,
                        )
                    }
                }
            }
            if (AppBindingStore.loadFreezeOnTrip(filesDir)) {
                for (binding in bindings) {
                    com.suanran.dreambox.runtime.service.root.RootFreeze.setFrozen(
                        binding.packageName,
                        frozen = true,
                    )
                    for (userId in com.suanran.dreambox.runtime.service.session.AppBindingUids
                        .userIdsOf(binding)) {
                        com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions.setStandbyRestricted(
                            applicationContext,
                            binding.packageName,
                            userId,
                            restricted = true,
                        )
                    }
                    frozenPackages += binding.packageName
                }
            }
        }
    }

    private fun clearFirewallBlocks() {
        val toClear = firewallBlockedUids.toList()
        firewallBlockedUids.clear()
        val toThaw = frozenPackages.toList()
        frozenPackages.clear()
        // 常驻内核规则不随守护退出撤销：主 TUN 接管后仍靠它堵直连空窗。
        // 只在已无启用绑定时撤掉全部常驻规则。
        val residentToClear =
            if (AppBindingStore.load(filesDir).none { it.enabled }) {
                AppBindingStore.loadResidentUids(filesDir)
            } else {
                emptyList()
            }
        if (toClear.isEmpty() && toThaw.isEmpty() && residentToClear.isEmpty()) return
        Thread {
            runBlocking {
                for (uid in toClear) {
                    com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions
                        .setUidNetworkingBlocked(applicationContext, uid, blocked = false)
                }
                for (uid in residentToClear) {
                    com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions
                        .setUidTunOnly(uid, enabled = false)
                    com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions
                        .clearUidNetworkingBlocks(applicationContext, uid)
                }
                if (residentToClear.isNotEmpty()) {
                    AppBindingStore.saveResidentUids(filesDir, emptyList())
                }
                for (packageName in toThaw) {
                    com.suanran.dreambox.runtime.service.root.RootFreeze.setFrozen(
                        packageName,
                        frozen = false,
                    )
                    com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions
                        .setStandbyRestricted(
                        applicationContext,
                        packageName,
                        android.os.Process.myUid() / 100000,
                        restricted = false,
                    )
                }
            }
        }.start()
    }

    private fun establishGuard() {
        closeTun()
        val bindings = AppBindingStore.load(filesDir).filter { it.enabled }
        if (bindings.isEmpty()) {
            stopSelf()
            return
        }
        val builder =
            Builder()
                .addAddress(TUN_GATEWAY, TUN_SUBNET_PREFIX)
                .addAddress(TUN_GATEWAY6, TUN_SUBNET_PREFIX6)
                .addRoute(NET_ANY, 0)
                .addRoute(NET_ANY6, 0)
                .addDnsServer(TUN_DNS)
                .addDnsServer(TUN_DNS6)
                .setBlocking(true)
                .setMtu(TUN_MTU)
                .setSession("梦盒隔离守护")
                .setConfigureIntent(
                    PendingIntent.getActivity(
                        this,
                        R.id.nf_vpn_status,
                        Intent()
                            .setComponent(Components.PROXY_SHEET_ACTIVITY)
                            .addFlags(
                                Intent.FLAG_ACTIVITY_NEW_TASK or
                                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                    Intent.FLAG_ACTIVITY_NO_ANIMATION,
                            ),
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    ),
                )
        var allowedCount = 0
        for (binding in bindings) {
            try {
                builder.addAllowedApplication(binding.packageName)
                allowedCount++
            } catch (error: PackageManager.NameNotFoundException) {
                Timber.w(error, "Isolation guard: package not found ${binding.packageName}")
            }
        }
        if (allowedCount == 0) {
            stopSelf()
            return
        }
        val fd = builder.establish()
        if (fd == null) {
            Timber.w("Isolation guard: establish rejected (VPN permission missing?)")
            stopSelf()
            return
        }
        tunFd = fd
        drainThread =
            Thread(
                    {
                        runCatching {
                            val input = FileInputStream(fd.fileDescriptor)
                            val output = FileOutputStream(fd.fileDescriptor)
                            try {
                                val buffer = ByteArray(32767)
                                while (true) {
                                    val length = input.read(buffer)
                                    if (length < 0) break
                                    if (length == 0) continue
                                    // Fast-fail instead of silent blackhole: answer TCP with
                                    // RST and UDP with ICMP port-unreachable so bound apps
                                    // stop at once instead of hanging and retrying.
                                    val response =
                                        runCatching {
                                                GuardPacketResponder.respond(buffer, length)
                                            }
                                            .getOrNull()
                                    if (response != null) {
                                        runCatching {
                                            synchronized(output) {
                                                output.write(response)
                                                output.flush()
                                            }
                                        }
                                    }
                                }
                            } finally {
                                runCatching { output.close() }
                                runCatching { input.close() }
                            }
                        }
                    },
                    "isolation-guard-drain",
                )
                .apply {
                    isDaemon = true
                    start()
                }
        val labels = bindings.map { it.appLabel.ifBlank { it.packageName } }
        getSystemService(NotificationManager::class.java)
            ?.notify(NOTIFICATION_ID, buildNotification(labels))
        applyPrivilegedIsolation(bindings)
        residentJob?.cancel()
        residentJob =
            guardScope.launch {
                while (true) {
                    kotlinx.coroutines.delay(RESIDENT_REASSERT_INTERVAL_MS)
                    val current = AppBindingStore.load(filesDir).filter { it.enabled }
                    if (current.isEmpty()) break
                    for (binding in current) {
                        for (uid in com.suanran.dreambox.runtime.service.session.AppBindingUids
                            .resolveUids(applicationContext, binding)) {
                            com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions
                                .setUidTunOnly(uid, enabled = true)
                        }
                    }
                }
            }
        Timber.i("Isolation guard active for ${bindings.size} app(s)")
    }

    private fun closeTun() {
        residentJob?.cancel()
        residentJob = null
        runCatching { tunFd?.close() }
        tunFd = null
        drainThread = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "隔离守护", NotificationManager.IMPORTANCE_LOW),
        )
    }

    private fun buildNotification(labels: List<String>): Notification {
        val text =
            if (labels.isEmpty()) {
                "隔离守护启动中"
            } else {
                "${labels.joinToString("、")} 已断网，开启梦盒后按隔离节点恢复"
            }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_logo_service)
            .setContentTitle("梦盒隔离守护中")
            .setContentText(text)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "isolation_guard"
        private const val NOTIFICATION_ID = 0x4953
        private const val TUN_MTU = 1500
        private const val TUN_SUBNET_PREFIX = 30
        private const val TUN_GATEWAY = "172.19.0.1"
        private const val TUN_SUBNET_PREFIX6 = 126
        private const val TUN_GATEWAY6 = "fdfe:dcba:9876::1"
        private const val TUN_DNS = "172.19.0.2"
        private const val TUN_DNS6 = "fdfe:dcba:9876::2"
        private const val NET_ANY = "0.0.0.0"
        private const val NET_ANY6 = "::"
        private const val RESIDENT_REASSERT_INTERVAL_MS = 60_000L

        const val SERVICE_CLASS_NAME =
            "com.suanran.dreambox.runtime.service.android.IsolationGuardService"

        /** Starts (or refreshes) the guard when enabled bindings exist; stops it otherwise. */
        fun refresh(context: Context) {
            val appContext = context.applicationContext
            val hasBindings =
                AppBindingStore.load(appContext.filesDir).any { it.enabled }
            if (!hasBindings) {
                stop(appContext)
                return
            }
            runCatching {
                    ContextCompat.startForegroundService(
                        appContext,
                        Intent(appContext, IsolationGuardService::class.java),
                    )
                }
                .onFailure { error ->
                    Timber.w(error, "Isolation guard start failed")
                }
        }

        fun stop(context: Context) {
            runCatching {
                context.applicationContext.stopService(
                    Intent(context.applicationContext, IsolationGuardService::class.java),
                )
            }
        }

        /** Component for callers in modules that do not depend on the service module. */
        fun component(context: Context): ComponentName =
            ComponentName(context.packageName, SERVICE_CLASS_NAME)
    }
}

/**
 * Builds fast-fail responses for packets arriving at the guard TUN: TCP segments get a RST,
 * UDP datagrams get an ICMP port-unreachable. Bound apps therefore see an immediate
 * connection failure instead of hanging on a silent blackhole and retrying. Anything else
 * (ICMP, extension headers, malformed packets) is dropped silently.
 */
private object GuardPacketResponder {

    fun respond(packet: ByteArray, length: Int): ByteArray? {
        if (length < 1) return null
        return when ((packet[0].toInt() ushr 4) and 0xF) {
            4 -> respondIpv4(packet, length)
            6 -> respondIpv6(packet, length)
            else -> null
        }
    }

    private fun respondIpv4(packet: ByteArray, length: Int): ByteArray? {
        if (length < 20) return null
        val ihl = (packet[0].toInt() and 0xF) * 4
        if (ihl < 20 || length < ihl) return null
        val totalLength = u16(packet, 2)
        val effective = if (totalLength in ihl..length) totalLength else length
        val src = packet.copyOfRange(12, 16)
        val dst = packet.copyOfRange(16, 20)
        return when (packet[9].toInt() and 0xFF) {
            6 -> tcpRstIpv4(packet, effective, ihl, src, dst)
            17 -> icmpUnreachableIpv4(packet, effective, ihl, src, dst)
            else -> null
        }
    }

    private fun tcpRstIpv4(
        packet: ByteArray,
        effective: Int,
        ihl: Int,
        src: ByteArray,
        dst: ByteArray,
    ): ByteArray? {
        if (effective < ihl + 20) return null
        val flags = packet[ihl + 13].toInt() and 0xFF
        if (flags and 0x04 != 0) return null
        val tcpHeaderLen = ((packet[ihl + 12].toInt() ushr 4) and 0xF) * 4
        if (tcpHeaderLen < 20 || effective < ihl + tcpHeaderLen) return null
        val payloadLen = effective - ihl - tcpHeaderLen
        val segLen =
            payloadLen +
                (if (flags and 0x02 != 0) 1 else 0) +
                (if (flags and 0x01 != 0) 1 else 0)
        val out = ByteArray(40)
        out[0] = 0x45
        put16(out, 2, 40)
        put16(out, 6, 0x4000)
        out[8] = 64
        out[9] = 6
        System.arraycopy(dst, 0, out, 12, 4)
        System.arraycopy(src, 0, out, 16, 4)
        put16(out, 10, checksum(out, 0, 20))
        put16(out, 20, u16(packet, ihl + 2))
        put16(out, 22, u16(packet, ihl))
        if (flags and 0x10 != 0) {
            put32(out, 24, u32(packet, ihl + 8))
            out[33] = 0x04
        } else {
            put32(out, 28, u32(packet, ihl + 4) + segLen)
            out[33] = 0x14
        }
        out[32] = (5 shl 4).toByte()
        val sum = sumWords(out, 12, 8) + 6 + 20 + sumWords(out, 20, 20)
        put16(out, 36, foldComplement(sum))
        return out
    }

    private fun icmpUnreachableIpv4(
        packet: ByteArray,
        effective: Int,
        ihl: Int,
        src: ByteArray,
        dst: ByteArray,
    ): ByteArray? {
        if (effective < ihl + 8) return null
        val quoteLen = minOf(effective, ihl + 8)
        val icmpLen = 8 + quoteLen
        val out = ByteArray(20 + icmpLen)
        out[0] = 0x45
        put16(out, 2, out.size)
        put16(out, 6, 0x4000)
        out[8] = 64
        out[9] = 1
        System.arraycopy(dst, 0, out, 12, 4)
        System.arraycopy(src, 0, out, 16, 4)
        put16(out, 10, checksum(out, 0, 20))
        out[20] = 3
        out[21] = 3
        System.arraycopy(packet, 0, out, 28, quoteLen)
        put16(out, 22, checksum(out, 20, icmpLen))
        return out
    }

    private fun respondIpv6(packet: ByteArray, length: Int): ByteArray? {
        if (length < 40) return null
        val payloadLen = u16(packet, 4)
        val effective = if (payloadLen > 0) minOf(length, 40 + payloadLen) else length
        if (effective < 40) return null
        val src = packet.copyOfRange(8, 24)
        val dst = packet.copyOfRange(24, 40)
        return when (packet[6].toInt() and 0xFF) {
            6 -> tcpRstIpv6(packet, effective, src, dst)
            17 -> icmpUnreachableIpv6(packet, effective, src, dst)
            else -> null
        }
    }

    private fun tcpRstIpv6(
        packet: ByteArray,
        effective: Int,
        src: ByteArray,
        dst: ByteArray,
    ): ByteArray? {
        if (effective < 60) return null
        val flags = packet[53].toInt() and 0xFF
        if (flags and 0x04 != 0) return null
        val tcpHeaderLen = ((packet[52].toInt() ushr 4) and 0xF) * 4
        if (tcpHeaderLen < 20 || effective < 40 + tcpHeaderLen) return null
        val payloadLen = effective - 40 - tcpHeaderLen
        val segLen =
            payloadLen +
                (if (flags and 0x02 != 0) 1 else 0) +
                (if (flags and 0x01 != 0) 1 else 0)
        val out = ByteArray(60)
        out[0] = 0x60
        put16(out, 4, 20)
        out[6] = 6
        out[7] = 64
        System.arraycopy(dst, 0, out, 8, 16)
        System.arraycopy(src, 0, out, 24, 16)
        put16(out, 40, u16(packet, 42))
        put16(out, 42, u16(packet, 40))
        if (flags and 0x10 != 0) {
            put32(out, 44, u32(packet, 48))
            out[53] = 0x04
        } else {
            put32(out, 48, u32(packet, 44) + segLen)
            out[53] = 0x14
        }
        out[52] = (5 shl 4).toByte()
        val sum = sumWords(out, 8, 32) + 20 + 6 + sumWords(out, 40, 20)
        put16(out, 56, foldComplement(sum))
        return out
    }

    private fun icmpUnreachableIpv6(
        packet: ByteArray,
        effective: Int,
        src: ByteArray,
        dst: ByteArray,
    ): ByteArray? {
        if (effective < 48) return null
        val quoteLen = minOf(effective, 48)
        val icmpLen = 8 + quoteLen
        val out = ByteArray(40 + icmpLen)
        out[0] = 0x60
        put16(out, 4, icmpLen)
        out[6] = 58
        out[7] = 64
        System.arraycopy(dst, 0, out, 8, 16)
        System.arraycopy(src, 0, out, 24, 16)
        out[40] = 1
        out[41] = 4
        System.arraycopy(packet, 0, out, 48, quoteLen)
        val sum = sumWords(out, 8, 32) + icmpLen + 58 + sumWords(out, 40, icmpLen)
        put16(out, 42, foldComplement(sum))
        return out
    }

    private fun u16(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun u32(bytes: ByteArray, offset: Int): Long =
        ((bytes[offset].toLong() and 0xFF) shl 24) or
            ((bytes[offset + 1].toLong() and 0xFF) shl 16) or
            ((bytes[offset + 2].toLong() and 0xFF) shl 8) or
            (bytes[offset + 3].toLong() and 0xFF)

    private fun put16(bytes: ByteArray, offset: Int, value: Int) {
        bytes[offset] = (value ushr 8).toByte()
        bytes[offset + 1] = value.toByte()
    }

    private fun put32(bytes: ByteArray, offset: Int, value: Long) {
        bytes[offset] = (value ushr 24).toByte()
        bytes[offset + 1] = (value ushr 16).toByte()
        bytes[offset + 2] = (value ushr 8).toByte()
        bytes[offset + 3] = value.toByte()
    }

    private fun sumWords(bytes: ByteArray, offset: Int, length: Int): Long {
        var sum = 0L
        var index = offset
        val end = offset + length
        while (index + 1 < end) {
            sum += u16(bytes, index)
            index += 2
        }
        if (index < end) {
            sum += (bytes[index].toInt() and 0xFF) shl 8
        }
        return sum
    }

    private fun foldComplement(initial: Long): Int {
        var sum = initial
        while (sum ushr 16 != 0L) {
            sum = (sum and 0xFFFF) + (sum ushr 16)
        }
        return (sum.inv() and 0xFFFF).toInt()
    }

    private fun checksum(bytes: ByteArray, offset: Int, length: Int): Int =
        foldComplement(sumWords(bytes, offset, length))
}
