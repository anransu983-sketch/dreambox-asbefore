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
import com.suanran.dreambox.core.util.AppBindingStore
import com.suanran.dreambox.runtime.api.constants.Components
import com.suanran.dreambox.runtime.service.R
import java.io.FileInputStream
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
        super.onDestroy()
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
                            FileInputStream(fd.fileDescriptor).use { input ->
                                val buffer = ByteArray(32767)
                                while (input.read(buffer) >= 0) {
                                    // Discard: bound apps stay offline by design.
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
        Timber.i("Isolation guard active for ${bindings.size} app(s)")
    }

    private fun closeTun() {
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
