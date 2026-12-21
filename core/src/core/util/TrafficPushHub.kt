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

package com.suanran.dreambox.core.util

import android.os.SystemClock
import com.suanran.dreambox.core.model.traffic.Traffic
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 流量数据统一数据源（唯一 truth）。
 * 所有模式（LOCAL_TUN / ROOT_TUN / REMOTE）的流量数据统一写入此中心，
 * 所有消费者（TrafficStatsPoller、SessionRuntimeTelemetry、通知栏）从此处读取。
 */
object TrafficPushHub {
    private val _trafficNow = MutableStateFlow(0L)
    val trafficNow: StateFlow<Traffic> = _trafficNow.asStateFlow()
    private val _trafficTotal = MutableStateFlow(0L)
    val trafficTotal: StateFlow<Traffic> = _trafficTotal.asStateFlow()

    /** Serialises update/reset so a pair + timestamp is never torn or
     *  half-reset by a concurrent writer. (Readers of the two separate flows
     *  can still observe now/total from adjacent updates; that is inherent to
     *  the two-flow API.) */
    private val lock = Any()

    @Volatile
    var lastUpdateTimestampMs: Long = 0L
        private set

    fun update(trafficNowPacked: Long, trafficTotalPacked: Long) {
        synchronized(lock) {
            _trafficTotal.value = trafficTotalPacked
            _trafficNow.value = trafficNowPacked
            lastUpdateTimestampMs = SystemClock.elapsedRealtime()
        }
    }

    /** 在 [thresholdMs] 内是否收到过推送事件。Never updated (or after
     *  [reset]) is always inactive, including shortly after boot when
     *  elapsedRealtime is still below the threshold. */
    fun isActive(thresholdMs: Long): Boolean {
        if (thresholdMs <= 0L) return false
        val last = lastUpdateTimestampMs
        if (last <= 0L) return false
        val elapsed = SystemClock.elapsedRealtime() - last
        return elapsed in 0 until thresholdMs
    }

    fun reset() {
        synchronized(lock) {
            _trafficNow.value = 0L
            _trafficTotal.value = 0L
            lastUpdateTimestampMs = 0L
        }
    }
}
