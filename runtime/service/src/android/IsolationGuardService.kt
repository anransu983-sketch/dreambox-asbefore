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
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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

    /**
     * D-05：TUN 代次。closeTun 先递增代次再关 fd 并 join drain 线程；drain 线程
     * 只借用 fd（不拥有、不关闭其流），且每轮校验代次，旧线程绝不会误关或误写
     * refresh 后复用同一 fd 号的新 TUN。
     */
    private val tunGeneration = AtomicInteger(0)

    // D-06：SupervisorJob 隔离单个 launch 的异常，绝不让一次失败取消整个 scope
    // 连带杀死 60s 常驻重申；onDestroy 显式取消。
    private val guardScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 已下 Shizuku 全断规则的 UID；守护正常退出时逐个恢复，进程被杀则规则留在 netd 里。 */
    private val firewallBlockedUids: MutableSet<Int> =
        Collections.newSetFromMap(ConcurrentHashMap())
    private val frozenPackages: MutableSet<String> =
        Collections.newSetFromMap(ConcurrentHashMap())

    /** 当前已下常驻 TUN-only 规则的 UID（解绑后据此撤销，D-06）。 */
    private val residentUidsApplied: MutableSet<Int> =
        Collections.newSetFromMap(ConcurrentHashMap())
    private var residentJob: kotlinx.coroutines.Job? = null

    /**
     * D-06：特权隔离下发串行化。applyPrivilegedIsolation/紧急兜底/退出清理/
     * 常驻重申共用同一把锁，绝不并发改规则与集合；applyGeneration 让排队中的
     * 旧下发在更新的下发（或紧急兜底）到达后自动跳过，避免旧状态覆盖新状态。
     */
    private val isolationMutex = Mutex()
    private val applyGeneration = AtomicLong(0)

    /**
     * D-02：守护因建立失败/VPN 被回收/绑定文件损坏而退出时置 true——onDestroy 不得
     * 撤掉已下的全断/常驻规则，否则绑定应用在守护消失瞬间直连真实 IP。正常退出
     * （无启用绑定、主代理接管显式 stop）保持 false，照常清理。
     */
    @Volatile
    private var keepBlocksOnDestroy = false

    /** 最近一次见到的启用绑定：文件损坏读不出时靠它兜底下全断。 */
    @Volatile
    private var lastKnownBindings: List<AppBinding> = emptyList()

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
        // D-02：VPN 被系统回收/被其它 VPN 抢占时绝不撤全断规则放直连——先下特权
        // 兜底全断并保留已有规则，再停服务，并给用户可见告警。
        Timber.w("Isolation guard revoked, applying privileged fallback blocks")
        keepBlocksOnDestroy = true
        val bindings =
            AppBindingStore.load(filesDir).filter { it.enabled }.ifEmpty { lastKnownBindings }
        applyEmergencyBlocks(bindings, "VPN 权限被回收")
        closeTun()
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        closeTun()
        clearFirewallBlocks()
        // D-06：取消 scope（常驻重申与排队中的下发随之停止）；退出清理走独立
        // 线程+isolationMutex，不受 scope 取消影响。
        guardScope.cancel()
        super.onDestroy()
    }

    /**
     * 强隔离增强：守护就位后给绑定应用下常驻内核规则（root 只放行 TUN 出口，梦盒进程
     * 被杀规则还在）；root 不可用时退回 Shizuku 全断规则。开了触发强停则一并强停。
     * 特权层不可用时静默跳过，VPN 守护本身照常工作。
     */
    private fun applyPrivilegedIsolation(bindings: List<AppBinding>) {
        val generation = applyGeneration.incrementAndGet()
        guardScope.launch {
            isolationMutex.withLock {
                if (generation != applyGeneration.get()) {
                    Timber.i("Isolation guard: skipping superseded privileged apply")
                    return@withLock
                }
                runCatching { applyPrivilegedIsolationLocked(bindings) }
                    .onFailure { error ->
                        Timber.e(error, "Isolation guard privileged apply failed")
                    }
            }
        }
    }

    private suspend fun applyPrivilegedIsolationLocked(bindings: List<AppBinding>) {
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
            residentUidsApplied.clear()
            residentUidsApplied.addAll(residentUids)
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

    private fun clearFirewallBlocks() {
        if (keepBlocksOnDestroy) {
            // 失败/被回收退出：全断与常驻规则全部保留，绑定应用继续断网而非直连。
            // 恢复路径：守护下次成功建立（applyPrivilegedIsolation 会清全断）、
            // 主代理启动接管、或用户解绑后 refresh 正常停止。
            Timber.w("Isolation guard: keeping firewall/resident blocks on destroy (fail-closed)")
            return
        }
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
                isolationMutex.withLock {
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
            }
        }.start()
    }

    private fun establishGuard() {
        closeTun()
        // C-01/D-02：绑定文件损坏时 load() 的空表不可信，绝不能当无绑定停守护撤规则。
        if (AppBindingStore.hasCorruptPayload(filesDir)) {
            Timber.e("Isolation guard: binding store corrupt, applying fallback blocks")
            keepBlocksOnDestroy = true
            applyEmergencyBlocks(lastKnownBindings, "隔离绑定文件损坏")
            stopSelf()
            return
        }
        val bindings = AppBindingStore.load(filesDir).filter { it.enabled }
        if (bindings.isEmpty()) {
            stopSelf()
            return
        }
        lastKnownBindings = bindings
        val builder =
            Builder()
                .addAddress(TUN_GATEWAY, TUN_SUBNET_PREFIX)
                .addAddress(TUN_GATEWAY6, TUN_SUBNET_PREFIX6)
                .addRoute(NET_ANY, 0)
                .addRoute(NET_ANY6, 0)
                .addDnsServer(TUN_DNS)
                .addDnsServer(TUN_DNS6)
                // D-05：非阻塞 fd 让 drain 线程可轮询代次并及时退出，closeTun
                // 才能可靠 join；响应写失败本就被 runCatching 吞掉（黑洞兜底）。
                .setBlocking(false)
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
            // D-02：绑定包一个都挂不上守护 TUN 时下特权兜底全断，不裸停放直连。
            Timber.w("Isolation guard: no bound package could be added, applying fallback")
            keepBlocksOnDestroy = true
            applyEmergencyBlocks(bindings, "绑定应用无法加入隔离守护")
            stopSelf()
            return
        }
        val fd = builder.establish()
        if (fd == null) {
            Timber.w("Isolation guard: establish rejected (VPN permission missing?)")
            keepBlocksOnDestroy = true
            applyEmergencyBlocks(bindings, "隔离守护建立失败（VPN 权限缺失或被占用）")
            stopSelf()
            return
        }
        tunFd = fd
        val generation = tunGeneration.incrementAndGet()
        drainThread =
            Thread(
                    {
                        // D-05：drain 线程只借用 fd，绝不关闭 input/output——fd 的
                        // 唯一所有者是 closeTun。旧实现 finally 关流会在 fd 号被新
                        // TUN 复用时误关新守护。代次变化即退出，写响应前再校验。
                        val input = FileInputStream(fd.fileDescriptor)
                        val output = FileOutputStream(fd.fileDescriptor)
                        val buffer = ByteArray(32767)
                        while (generation == tunGeneration.get()) {
                            val length =
                                runCatching { input.read(buffer) }
                                    .onFailure { error ->
                                        if (generation == tunGeneration.get()) {
                                            Timber.w(error, "Isolation guard drain read failed")
                                        }
                                    }
                                    .getOrDefault(-1)
                            if (length < 0) break
                            if (length == 0) {
                                try {
                                    Thread.sleep(DRAIN_POLL_INTERVAL_MS)
                                } catch (error: InterruptedException) {
                                    break
                                }
                                continue
                            }
                            // Fast-fail instead of silent blackhole: answer TCP with
                            // RST and UDP with ICMP port-unreachable so bound apps
                            // stop at once instead of hanging and retrying.
                            val response =
                                runCatching { GuardPacketResponder.respond(buffer, length) }
                                    .getOrNull()
                            if (response != null && generation == tunGeneration.get()) {
                                runCatching {
                                    synchronized(output) {
                                        output.write(response)
                                        output.flush()
                                    }
                                }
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
                    val keepGoing =
                        runCatching { reassertResidentRules() }
                            .onFailure { error ->
                                Timber.e(error, "Isolation guard resident reassert failed")
                            }
                            .getOrDefault(true)
                    if (!keepGoing) break
                }
            }
        Timber.i("Isolation guard active for ${bindings.size} app(s)")
    }

    /**
     * D-06 常驻重申（60s）：整批重申并看返回值——常驻下发失败时回落全断，绝不
     * 假报隔离成功；解绑 UID 的常驻规则在此撤销；绑定已全部移除时清理全部
     * 规则并 stopSelf（绑定文件损坏时空表不可信，走 D-02 紧急兜底不清理）。
     * 返回 false 表示重申循环应结束。
     */
    private suspend fun reassertResidentRules(): Boolean {
        if (AppBindingStore.hasCorruptPayload(filesDir)) {
            Timber.e("Isolation guard: binding store corrupt during reassert, keeping blocks")
            keepBlocksOnDestroy = true
            applyEmergencyBlocks(lastKnownBindings, "隔离绑定文件损坏")
            stopSelf()
            return false
        }
        val current = AppBindingStore.load(filesDir).filter { it.enabled }
        if (current.isEmpty()) {
            isolationMutex.withLock { clearAllIsolationLocked() }
            stopSelf()
            return false
        }
        lastKnownBindings = current
        val currentUids =
            current
                .flatMap { binding ->
                    com.suanran.dreambox.runtime.service.session.AppBindingUids
                        .resolveUids(applicationContext, binding)
                }
                .toSet()
        isolationMutex.withLock {
            val staleUids = residentUidsApplied.filter { it !in currentUids }
            if (staleUids.isNotEmpty()) {
                com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions
                    .syncUidTunOnly(staleUids.associateWith { false })
                for (uid in staleUids) {
                    com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions
                        .clearUidNetworkingBlocks(applicationContext, uid)
                    firewallBlockedUids -= uid
                }
                residentUidsApplied.removeAll(staleUids.toSet())
                Timber.i("Isolation guard: revoked resident rules for unbound uids=$staleUids")
            }
            if (currentUids.isEmpty()) return@withLock
            val batchOk =
                com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions
                    .syncUidTunOnly(currentUids.associateWith { true })
            if (batchOk) {
                residentUidsApplied.addAll(currentUids)
                AppBindingStore.saveResidentUids(filesDir, residentUidsApplied.toList())
            } else {
                // 常驻规则开始失败：回落全断兜底，不撤已有规则、不假报成功。
                Timber.w(
                    "Isolation guard: resident reassert failed, falling back to full block"
                )
                for (uid in currentUids) {
                    if (
                        com.suanran.dreambox.runtime.service.session
                            .IsolationPrivilegedActions.setUidNetworkingBlocked(
                                applicationContext,
                                uid,
                                blocked = true,
                            )
                    ) {
                        firewallBlockedUids += uid
                    } else {
                        Timber.e(
                            "Isolation guard: fallback full block failed for uid=$uid"
                        )
                    }
                }
            }
        }
        return true
    }

    /** 绑定全部移除时的清理（调用方须持有 isolationMutex）：撤销常驻与全断、解冻。 */
    private suspend fun clearAllIsolationLocked() {
        val residentToClear =
            (residentUidsApplied.toList() + AppBindingStore.loadResidentUids(filesDir))
                .distinct()
        if (residentToClear.isNotEmpty()) {
            com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions
                .syncUidTunOnly(residentToClear.associateWith { false })
        }
        for (uid in (residentToClear + firewallBlockedUids.toList()).distinct()) {
            com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions
                .clearUidNetworkingBlocks(applicationContext, uid)
        }
        residentUidsApplied.clear()
        firewallBlockedUids.clear()
        AppBindingStore.saveResidentUids(filesDir, emptyList())
        val toThaw = frozenPackages.toList()
        frozenPackages.clear()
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
        Timber.i("Isolation guard: no enabled bindings left, rules cleared")
    }

    /**
     * D-02 紧急兜底：守护 TUN 起不来/被回收时，给全部绑定 UID 下特权全断
     * （root iptables DROP 优先、Shizuku 系统防火墙回落，见 IsolationPrivilegedActions），
     * 并发用户可见告警通知。异步线程执行（同 clearFirewallBlocks 的既有模式），
     * 服务 stopSelf 后仍跑完；下发结果逐 UID 记日志，全部失败时告警文案明说未兜住。
     * 已知 UID（firewallBlockedUids）一并重申，覆盖绑定文件损坏读不出包名的情形。
     */
    private fun applyEmergencyBlocks(bindings: List<AppBinding>, reason: String) {
        // D-06：作废排队中的旧下发，紧急全断之后旧 apply 不得再清全断规则。
        applyGeneration.incrementAndGet()
        val labels = bindings.map { it.appLabel.ifBlank { it.packageName } }
        Thread {
            val uids =
                (bindings.flatMap { binding ->
                        com.suanran.dreambox.runtime.service.session.AppBindingUids
                            .resolveUids(applicationContext, binding)
                    } + firewallBlockedUids.toList())
                    .distinct()
            var blockedCount = 0
            runBlocking {
                isolationMutex.withLock {
                for (uid in uids) {
                    val ok =
                        com.suanran.dreambox.runtime.service.session.IsolationPrivilegedActions
                            .setUidNetworkingBlocked(applicationContext, uid, blocked = true)
                    if (ok) {
                        blockedCount++
                        firewallBlockedUids += uid
                    } else {
                        Timber.e("Isolation guard: emergency block failed for uid=$uid")
                    }
                }
                }
            }
            val covered = uids.isNotEmpty() && blockedCount == uids.size
            Timber.w(
                "Isolation guard emergency fallback: reason=$reason uids=$uids " +
                    "blocked=$blockedCount/${uids.size}"
            )
            notifyGuardFailure(reason, labels, covered)
        }.start()
    }

    /** 守护失效的用户可见告警（独立通知 id 与高优先级渠道，服务停止后仍保留）。 */
    private fun notifyGuardFailure(reason: String, labels: List<String>, covered: Boolean) {
        val apps = labels.ifEmpty { listOf("绑定应用") }.joinToString("、")
        val text =
            if (covered) {
                "$reason。$apps 已被全断兜底，开启梦盒或恢复隔离守护后按隔离节点恢复。"
            } else {
                "$reason，且特权兜底未能完全下发，$apps 可能直连真实 IP，请尽快打开梦盒处理。"
            }
        val notification =
            NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_logo_service)
                .setContentTitle("梦盒隔离守护失效")
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(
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
                .build()
        runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(ALERT_NOTIFICATION_ID, notification)
        }.onFailure { error -> Timber.w(error, "Isolation guard alert notify failed") }
    }

    private fun closeTun() {
        residentJob?.cancel()
        residentJob = null
        // D-05：先递增代次让 drain 线程退出轮询，再由唯一所有者关 fd 并 join，
        // 确保旧线程彻底结束后新 TUN 才可能复用 fd 号；join 超时也安全——旧
        // 线程不关流、写前校验代次，不会误关/误写新 TUN。
        tunGeneration.incrementAndGet()
        val fd = tunFd
        tunFd = null
        val thread = drainThread
        drainThread = null
        runCatching { fd?.close() }
        if (thread != null && thread !== Thread.currentThread()) {
            runCatching { thread.join(DRAIN_JOIN_TIMEOUT_MS) }
            if (thread.isAlive) {
                Timber.w("Isolation guard: drain thread did not exit within join timeout")
            }
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "隔离守护", NotificationManager.IMPORTANCE_LOW),
            )
        }
        if (manager.getNotificationChannel(ALERT_CHANNEL_ID) == null) {
            manager.createNotificationChannel(
                NotificationChannel(
                    ALERT_CHANNEL_ID,
                    "隔离守护告警",
                    NotificationManager.IMPORTANCE_HIGH,
                ),
            )
        }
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
        private const val ALERT_CHANNEL_ID = "isolation_guard_alert"
        private const val NOTIFICATION_ID = 0x4953
        private const val ALERT_NOTIFICATION_ID = 0x4954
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
        private const val DRAIN_POLL_INTERVAL_MS = 30L
        private const val DRAIN_JOIN_TIMEOUT_MS = 1_000L

        const val SERVICE_CLASS_NAME =
            "com.suanran.dreambox.runtime.service.android.IsolationGuardService"

        /** Starts (or refreshes) the guard when enabled bindings exist; stops it otherwise. */
        fun refresh(context: Context) {
            val appContext = context.applicationContext
            // 绑定文件损坏时空表不可信：仍拉起守护走兜底+告警，绝不 stop 撤规则。
            val hasBindings =
                AppBindingStore.load(appContext.filesDir).any { it.enabled } ||
                    AppBindingStore.hasCorruptPayload(appContext.filesDir)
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
