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

package com.suanran.dreambox.runtime.service.session.telemetry

import com.suanran.dreambox.core.model.Provider
import com.suanran.dreambox.core.model.proxy.ProxyGroup

internal class SessionRuntimeQueryCache {
    @Volatile
    private var snapshot = SessionRuntimeQuerySnapshot()
    private val lock = Any()

    fun clear() {
        synchronized(lock) { snapshot = SessionRuntimeQuerySnapshot() }
    }

    fun snapshot(): SessionRuntimeQuerySnapshot = snapshot

    fun replace(
        providers: List<Provider>,
        proxyGroups: List<ProxyGroup>,
        trafficNow: Long,
        trafficTotal: Long,
    ) {
        synchronized(lock) {
            snapshot =
                SessionRuntimeQuerySnapshot(
                    // Defensive copies: callers may retain and mutate the lists they passed.
                    providers = providers.toList(),
                    proxyGroups = proxyGroups.toList(),
                    trafficNow = trafficNow,
                    trafficTotal = trafficTotal,
                )
        }
    }

    fun updateTrafficNow(trafficNow: Long) {
        synchronized(lock) { snapshot = snapshot.copy(trafficNow = trafficNow) }
    }

    fun updateTrafficTotal(trafficTotal: Long) {
        synchronized(lock) { snapshot = snapshot.copy(trafficTotal = trafficTotal) }
    }

    fun replaceProxyGroups(proxyGroups: List<ProxyGroup>) {
        synchronized(lock) { snapshot = snapshot.copy(proxyGroups = proxyGroups.toList()) }
    }

    fun upsertProxyGroup(name: String, proxyGroup: ProxyGroup) {
        synchronized(lock) {
            val currentGroups = snapshot.proxyGroups
            val index = currentGroups.indexOfFirst { it.name == name }
            snapshot =
                snapshot.copy(
                    proxyGroups =
                        if (index >= 0) {
                            currentGroups.toMutableList().also { it[index] = proxyGroup }
                        } else {
                            currentGroups + proxyGroup
                        }.toList(),
                )
        }
    }
}

internal data class SessionRuntimeQuerySnapshot(
    val proxyGroups: List<ProxyGroup> = emptyList(),
    val providers: List<Provider> = emptyList(),
    val trafficNow: Long = 0L,
    val trafficTotal: Long = 0L,
)
