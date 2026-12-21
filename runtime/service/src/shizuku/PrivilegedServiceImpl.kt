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

package com.suanran.dreambox.runtime.service.shizuku

import android.os.IBinder
import android.util.Log
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Shizuku UserService 用于在超级岛更新期间进行短暂的 XMSF 防火墙绕过。 */
class PrivilegedServiceImpl : IPrivilegedService.Stub() {
    companion object {
        private const val TAG = "FlyCatPrivilegedService"
        private const val TIMEOUT_SECONDS = 3L
    }

    /**
     * D-08 迟到执行防护：每次调用领取该 UID 的代次并登记最新期望状态；工作
     * 线程在 per-UID 锁内执行，执行前校验代次（已被更新调用取代或调用方已
     * 超时放弃的排队任务直接跳过），执行后若发现已被取代则在同一把锁内
     * 补下最新期望状态收敛。系统 binder 调用本身不可取消，跨路径（binder
     * 直连）竞态仍为残留面，但经本服务的调用最终状态必为最新一次的期望。
     */
    private class UidState {
        /** 只护代次/期望状态登记，绝不在执行防火墙调用时持有，避免堵住新调用登记。 */
        val registerLock = Any()

        /** 串行化同一 UID 的实际执行。 */
        val executeLock = Any()
        var generation = 0L
        var desiredEnabled = true
    }

    private fun snapshot(state: UidState): Pair<Long, Boolean> =
        synchronized(state.registerLock) { state.generation to state.desiredEnabled }

    private val uidStates = ConcurrentHashMap<Int, UidState>()

    override fun setPackageNetworkingEnabled(uid: Int, enabled: Boolean): Boolean {
        val connectivity =
            runCatching {
                    Class.forName("android.os.ServiceManager")
                        .getMethod("getService", String::class.java)
                        .invoke(null, "connectivity") as? IBinder
                }
                .getOrNull()
        if (connectivity == null) {
            Log.e(TAG, "Connectivity service is not available")
            return false
        }
        val state = uidStates.getOrPut(uid) { UidState() }
        val generation: Long
        synchronized(state.registerLock) {
            generation = ++state.generation
            state.desiredEnabled = enabled
        }
        val abandoned = AtomicBoolean(false)
        val latch = CountDownLatch(1)
        val result = AtomicBoolean(false)
        // 该更新在自己的线程上运行，因此挂起的事务不会永远阻塞调用者的 binder 调用。
        Thread(
                {
                    try {
                        synchronized(state.executeLock) {
                            if (abandoned.get() || generation != snapshot(state).first) {
                                Log.w(
                                    TAG,
                                    "Skipping superseded/abandoned firewall update uid=$uid",
                                )
                                return@synchronized
                            }
                            var ok =
                                OemDenyFirewall.setPackageDenied(
                                    connectivity,
                                    uid,
                                    denied = !enabled,
                                )
                            // 执行期间被更新调用取代：补下最新期望状态，避免迟到
                            // 的旧规则盖掉新状态（断网残留或反之）。
                            var guard = 0
                            while (guard < 4) {
                                val (latestGeneration, latestEnabled) = snapshot(state)
                                if (latestGeneration == generation) break
                                guard++
                                ok =
                                    OemDenyFirewall.setPackageDenied(
                                        connectivity,
                                        uid,
                                        denied = !latestEnabled,
                                    )
                                if (snapshot(state).first == latestGeneration) break
                            }
                            // 被取代时已收敛到最新期望状态：报成功可避免调用方
                            // 再用旧状态走 binder 直连回落盖掉新状态。
                            result.set(ok)
                        }
                    } finally {
                        latch.countDown()
                    }
                },
                "privileged-firewall-$uid",
            )
            .apply {
                isDaemon = true
                start()
            }
        if (!latch.await(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            // 超时只报失败；abandoned 让尚未开始执行的工作线程跳过，已在执行
            // 的由代次收敛逻辑兜底，绝不让迟到规则静默盖掉后续状态。
            abandoned.set(true)
            Log.w(TAG, "Firewall update timed out uid=$uid")
            return false
        }
        return result.get()
    }
}
