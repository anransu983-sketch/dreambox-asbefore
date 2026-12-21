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

package com.suanran.dreambox.runtime.api.contract

import android.content.Context
import android.util.Log
import com.suanran.dreambox.runtime.api.contract.RuntimeTargetMode
import com.suanran.dreambox.runtime.api.root.RootAccessSupportContract
import com.suanran.dreambox.runtime.api.root.RootPackageQueryContract
import com.suanran.dreambox.runtime.api.root.RootTunBindingContract
import com.suanran.dreambox.runtime.api.root.RootTunForegroundServiceContract
import com.suanran.dreambox.runtime.api.root.RootTunRuntimeRecoveryContract
import com.suanran.dreambox.runtime.api.root.RootTunStateStoreFactoryContract
import com.suanran.dreambox.runtime.api.session.LocalRuntimeSessionHelpers
import java.util.concurrent.atomic.AtomicReference

enum class LocalRuntimePhase {
    Idle,
    Starting,
    Running,
    Stopping,
    Failed;

    /**
     * B-53: same semantics as [RuntimePhase.isActive] — a Failed session is
     * not active. (Previously this included Failed, so the two phase types
     * disagreed on liveness; no caller used this property.) Use [isNotIdle]
     * for the old "anything but Idle" meaning.
     */
    val isActive: Boolean
        get() = this == Starting || this == Running || this == Stopping
    val isNotIdle: Boolean
        get() = this != Idle
    val running: Boolean
        get() = this == Running
}

interface LocalRuntimeServiceContract {
    fun start(
        context: Context,
        mode: RuntimeTargetMode,
        source: String = ProxyServiceContracts.SOURCE_UNKNOWN,
    )
    fun stop(
        context: Context,
        clashRequestStopAction: String,
    )
}

interface LocalRuntimeStatusContract {
    val serviceRunning: Boolean
    fun reconcilePersistedRuntimeState()
    fun clearLegacyStateFiles()
    fun isRuntimeActive(mode: RuntimeTargetMode): Boolean
    fun queryRuntimePhase(mode: RuntimeTargetMode): LocalRuntimePhase
    fun queryRuntimeStartedAt(mode: RuntimeTargetMode): Long?
    fun isLocalRuntimeServiceAlive(mode: RuntimeTargetMode): Boolean
    fun markRuntimeIdle(mode: RuntimeTargetMode)
}

/**
 * Immutable snapshot of all runtime service contracts.
 *
 * Registered atomically in [RuntimeServiceContractRegistry.register] by
 * `StatusProvider.onCreate()` and read lock-free from any thread.
 */
data class RegisteredContracts(
    val localRuntimeService: LocalRuntimeServiceContract,
    val localRuntimeStatus: LocalRuntimeStatusContract,
    val rootAccessSupport: RootAccessSupportContract,
    val rootTunRuntimeRecovery: RootTunRuntimeRecoveryContract,
    val rootTunForegroundService: RootTunForegroundServiceContract,
    val rootTunStateStoreFactory: RootTunStateStoreFactoryContract,
    val rootPackageQuery: RootPackageQueryContract,
    val rootTunBinding: RootTunBindingContract,
    val localRuntimeSessionHelpers: LocalRuntimeSessionHelpers,
)

object RuntimeServiceContractRegistry {
    private const val TAG = "RuntimeContractRegistry"
    private val snapshot = AtomicReference<RegisteredContracts?>(null)

    /**
     * Register all contracts atomically; called from `StatusProvider.onCreate()`.
     *
     * B-52: first registration wins. Consumers cache contracts (some via
     * `lazy`), so silently overwriting the snapshot would split the process
     * between old and new contract instances. A repeat registration (e.g.
     * provider recreation) is logged and ignored; use [unregister] with the
     * exact instance first if replacement is ever intended.
     *
     * @return true if [contracts] became the registered snapshot.
     */
    fun register(contracts: RegisteredContracts): Boolean {
        if (snapshot.compareAndSet(null, contracts)) return true
        if (snapshot.get() !== contracts) {
            Log.w(TAG, "Ignoring duplicate contract registration; keeping first snapshot")
        }
        return snapshot.get() === contracts
    }

    /** Clear the registry only if [contracts] is still the registered instance. */
    fun unregister(contracts: RegisteredContracts): Boolean =
        snapshot.compareAndSet(contracts, null)

    /** Current snapshot, or `null` if [register] has not been called yet. */
    val contracts: RegisteredContracts?
        get() = snapshot.get()

    // -- Read-only convenience accessors (delegating to the immutable snapshot) --

    val localRuntimeService: LocalRuntimeServiceContract?
        get() = snapshot.get()?.localRuntimeService
    val localRuntimeStatus: LocalRuntimeStatusContract?
        get() = snapshot.get()?.localRuntimeStatus
    val rootAccessSupport: RootAccessSupportContract?
        get() = snapshot.get()?.rootAccessSupport
    val rootTunRuntimeRecovery: RootTunRuntimeRecoveryContract?
        get() = snapshot.get()?.rootTunRuntimeRecovery
    val rootTunForegroundService: RootTunForegroundServiceContract?
        get() = snapshot.get()?.rootTunForegroundService
    val rootTunStateStoreFactory: RootTunStateStoreFactoryContract?
        get() = snapshot.get()?.rootTunStateStoreFactory
    val rootPackageQuery: RootPackageQueryContract?
        get() = snapshot.get()?.rootPackageQuery
    val rootTunBinding: RootTunBindingContract?
        get() = snapshot.get()?.rootTunBinding
    val localRuntimeSessionHelpers: LocalRuntimeSessionHelpers?
        get() = snapshot.get()?.localRuntimeSessionHelpers
}

object ProxyServiceContracts {
    const val SOURCE_UI = "ui"
    const val SOURCE_TILE = "tile"
    const val SOURCE_AUTO_RESTART = "auto_restart"
    const val SOURCE_AUTO_RESTART_BOOT = "auto_restart_boot"
    const val SOURCE_AUTO_RESTART_REPLACED = "auto_restart_replaced"
    const val SOURCE_UNKNOWN = "unknown"

    fun intentSelf(action: String, packageName: String? = null): android.content.Intent =
        android.content.Intent(action).apply {
            if (!packageName.isNullOrBlank()) {
                setPackage(packageName)
            }
        }
}
