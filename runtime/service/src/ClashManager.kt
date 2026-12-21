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
 * Copyright (c)  YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

package com.suanran.dreambox.runtime.service

import android.content.Context
import android.content.Intent
import com.suanran.dreambox.core.Clash
import com.suanran.dreambox.core.model.LogMessage
import com.suanran.dreambox.core.model.tunnel.RunMode
import com.suanran.dreambox.runtime.api.constants.Intents
import com.suanran.dreambox.runtime.api.contract.RuntimePhase
import com.suanran.dreambox.runtime.api.remote.ILogObserver
import com.suanran.dreambox.runtime.service.android.IsolationGuardService
import com.suanran.dreambox.runtime.service.android.RootTunService
import com.suanran.dreambox.runtime.service.android.TunService
import com.suanran.dreambox.runtime.service.util.Log
import com.suanran.dreambox.runtime.service.util.sendBroadcastSelf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

/**
 * Stops all local proxy services (TUN and HTTP) and resets the Clash core.
 * Extracted from the former `ClashManager.requestStop()`.
 *
 * D-15 所有权协调：核心归 SessionRuntime 所有时（VpnService phase 为
 * Starting/Running/Stopping），只发停止广播 + stopService，由控制器/
 * session 串行 teardown（先拉隔离守护、停 session、reset 核心、清
 * phase）；此前紧接着直接 Clash.stopTun/reset 与 session 竞争核心
 * 所有权，且不清 phase。仅当无所有者（phase Idle/Failed）时才直接
 * 清理残留核心并清 phase。Tun/Ebpf 活跃时经 RootTunService 的停止
 * action 走 root 桥接停机，不直接动主进程核心冒充已停。
 *
 * 隔离守护不随代理停止而撤：绑定应用的 fail-closed 隔离在代理停止后
 * 仍须成立，故这里 refresh 守护（与控制器停机路径一致），而不是 stop。
 */
fun Context.requestClashStop() {
    val vpnPhase = StatusProvider.queryRuntimePhase(RunMode.VpnService)
    val rootPhase = listOf(RunMode.Tun, RunMode.Ebpf)
        .firstNotNullOfOrNull { mode ->
            StatusProvider.queryRuntimePhase(mode).takeIf { it.isActiveOrStopping }
        }

    if (rootPhase != null) {
        // RootTunService.ACTION_STOP（公开常量）：
        // 其处理走 RootTunServiceBridge.stop 停 root 守护并同步 phase。
        runCatching {
            startService(
                Intent(this, RootTunService::class.java)
                    .setAction(RootTunService.ACTION_STOP),
            )
        }.onFailure { Log.w("requestClashStop: RootTun stop dispatch failed: ${it.message}") }
    }

    if (vpnPhase.isActiveOrStopping) {
        // 先拉隔离守护再停主代理，避免主 TUN 先下、守护后起的直连空窗。
        runCatching { IsolationGuardService.refresh(this) }
        runCatching { sendBroadcastSelf(Intent(Intents.actionClashRequestStop(packageName))) }
        runCatching { stopService(Intent(this, TunService::class.java)) }
        return
    }

    // 无 session 所有者：清理可能残留的核心并清 phase。重置前复查
    // phase，若期间已有新会话 Starting/Running 则让新所有者接管。
    runCatching { stopService(Intent(this, TunService::class.java)) }
    val rechecked = StatusProvider.queryRuntimePhase(RunMode.VpnService)
    if (rechecked.isActiveOrStopping) {
        runCatching { IsolationGuardService.refresh(this) }
        runCatching { sendBroadcastSelf(Intent(Intents.actionClashRequestStop(packageName))) }
        return
    }
    runCatching {
        Clash.stopHttp()
        Clash.stopTun()
        Clash.reset()
    }.onFailure { Log.w("requestClashStop: core cleanup failed: ${it.message}") }
    if (rechecked != RuntimePhase.Idle) {
        StatusProvider.markRuntimeIdle(RunMode.VpnService)
    }
}

/**
 * Manages a logcat subscription from the Clash core. Attach an [ILogObserver] to receive
 * log messages; detach to cancel the subscription and release resources.
 * Extracted from the former `ClashManager.setLogObserver()`.
 */
class ClashLogcatSubscription(private val scope: CoroutineScope) {
    // D-15：代次 + Mutex 串行化 JNI 订阅/退订。此前 synchronized 内直接
    // 调 Clash.unsubscribe/subscribe（JNI 阻塞面），且旧 receiver 的
    // finally 无条件 unsubscribeLogcat，新订阅刚建好就可能被旧协程退订
    // （native 只有一个订阅者）。现在 attach 只递增代次并排队，JNI 在
    // Mutex 内按代次执行；过期代次跳过，finally 只退订自己那一代。
    private val generation = AtomicLong(0L)
    private val jniMutex = Mutex()

    @Volatile
    private var logReceiver: ReceiveChannel<LogMessage>? = null

    fun attach(observer: ILogObserver?) {
        val gen = generation.incrementAndGet()
        val previous = logReceiver
        logReceiver = null
        previous?.cancel()
        scope.launch(Dispatchers.IO) {
            jniMutex.withLock {
                // 已被更新的 attach/detach 超越：不碰 native 订阅，
                // 避免退掉新一代刚建好的订阅。
                if (gen != generation.get()) return@withLock
                runCatching { Clash.unsubscribeLogcat() }
                if (observer == null) return@withLock
                val receiver = runCatching { Clash.subscribeLogcat() }
                    .getOrElse { error ->
                        Log.w("subscribeLogcat failed: ${error.message}")
                        return@withLock
                    }
                if (gen != generation.get()) {
                    // 订阅期间已被超越；新一代的排队操作会在 Mutex 内
                    // 先退订再订阅，这里不抢先退订以免竞态。
                    receiver.cancel()
                    return@withLock
                }
                logReceiver = receiver
                launch {
                    try {
                        while (isActive) {
                            observer.newItem(receiver.receive())
                        }
                    } catch (_: CancellationException) {
                    } catch (_: ClosedReceiveChannelException) {
                        // 核心侧关闭通道（退订/被新订阅替换），正常结束。
                    } catch (error: Exception) {
                        Log.w("UI crashed", error)
                    } finally {
                        withContext(NonCancellable) {
                            receiver.cancel()
                            // D-15 代次校验：只有仍是当前一代才退订 native，
                            // 旧协程收尾不得退掉新订阅。
                            if (gen == generation.get()) {
                                jniMutex.withLock {
                                    if (gen == generation.get()) {
                                        if (logReceiver === receiver) {
                                            logReceiver = null
                                        }
                                        runCatching { Clash.unsubscribeLogcat() }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    fun detach() {
        attach(null)
    }
}
