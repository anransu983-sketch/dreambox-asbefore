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

package com.suanran.dreambox.runtime.client.remote

import android.content.Context
import com.suanran.dreambox.core.Global
import com.suanran.dreambox.core.appContextOrSelf
import com.suanran.dreambox.core.contract.RemoteControllerStoreReader
import com.suanran.dreambox.runtime.api.remote.IClashManager
import com.suanran.dreambox.runtime.api.remote.IProfileManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import timber.log.Timber

object ServiceClient {
    private const val CONNECT_TIMEOUT_MS = 10_000L
    private const val PROFILE_MANAGER_CLASS = "com.suanran.dreambox.runtime.service.profile.ProfileManager"

    /** Serializes connect() attempts against each other. */
    private val mutex = Mutex()

    /**
     * Guards every state field below. disconnect()/clash()/profile() are
     * non-suspending and can race a connect() in flight, so compound
     * read/publish/clear operations go through this lock (B-22).
     */
    private val stateLock = Any()

    @Volatile
    private var initialized = false

    @Volatile
    private var gateway: ClashGateway? = null

    @Volatile
    private var httpManager: HttpClashManager? = null

    @Volatile
    private var profileManager: IProfileManager? = null

    @Volatile
    private var remoteStore: RemoteControllerStoreReader? = null

    /**
     * Bumped by every disconnect(). A connect() that started before a
     * disconnect must not publish its half-built state afterwards and
     * resurrect a connection the caller just tore down (B-22).
     */
    @Volatile
    private var generation = 0L

    fun configure(store: RemoteControllerStoreReader) {
        synchronized(stateLock) {
            remoteStore = store
        }
    }

    @Suppress("TooGenericExceptionCaught")
    suspend fun connect(ctx: Context) {
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val appContext = ctx.appContextOrSelf
                val staleGateway: ClashGateway?
                val staleHttp: HttpClashManager?
                synchronized(stateLock) {
                    if (initialized && gateway != null && profileManager != null) {
                        return@withLock
                    }
                    // Partial state from an earlier attempt: clear it so the
                    // rebuild below cannot overwrite (and leak) live objects.
                    staleGateway = gateway
                    staleHttp = httpManager
                    gateway = null
                    httpManager = null
                    profileManager = null
                    initialized = false
                }
                staleGateway?.close()
                staleHttp?.destroy()
                val connectGeneration = generation
                val startedAt = System.currentTimeMillis()

                // Build into locals first and publish atomically on success,
                // so a timeout/cancellation mid-init leaves no half-initialized
                // state behind and the created gateway/http client can always
                // be torn down (B-21/B-22).
                var createdHttp: HttpClashManager? = null
                var createdGateway: ClashGateway? = null
                try {
                    val createdProfile: IProfileManager = withTimeout(CONNECT_TIMEOUT_MS) {
                        Global.init(appContext)
                        val store = remoteStore
                            ?: error("ServiceClient not configured: call configure() before connect()")
                        val http = HttpClashManager(backendProvider = { store.activeBackend() })
                        createdHttp = http
                        createdGateway = ClashGateway(
                            appContext,
                            remote = http,
                            isRemoteControllerActive = {
                                store.isActive()
                            },
                        )
                        instantiateServiceObject(
                            className = PROFILE_MANAGER_CLASS,
                            context = appContext,
                        )
                    }
                    val published = synchronized(stateLock) {
                        if (generation != connectGeneration) {
                            false
                        } else {
                            httpManager = createdHttp
                            gateway = createdGateway
                            profileManager = createdProfile
                            initialized = true
                            true
                        }
                    }
                    if (!published) {
                        // disconnect() raced this connect; do not resurrect.
                        Timber.w("ServiceClient connect superseded by disconnect; discarding new gateway")
                        createdGateway?.close()
                        createdHttp?.destroy()
                        return@withLock
                    }
                    Timber.d(
                        "ServiceClient gateway initialized in pid=${android.os.Process.myPid()}, process=${android.app.Application.getProcessName()}, cost=${System.currentTimeMillis() - startedAt}ms"
                    )
                } catch (error: Exception) {
                    // fault barrier: gateway init spans MMKV/native/service wiring; tear down
                    // whatever was created (including on cancellation/timeout), log, and
                    // rethrow so the caller sees the original failure.
                    createdGateway?.close()
                    createdHttp?.destroy()
                    if (error is CancellationException) throw error
                    Timber.e(error, "Failed to initialize local service gateway")
                    throw error
                }
            }
        }
    }

    fun disconnect() {
        val oldGateway: ClashGateway?
        val oldHttp: HttpClashManager?
        synchronized(stateLock) {
            generation++
            oldGateway = gateway
            oldHttp = httpManager
            gateway = null
            httpManager = null
            profileManager = null
            initialized = false
        }
        // Actually close both layers (B-21): gateway first so it unsubscribes
        // its log observers, then the HTTP client / connection pool.
        oldGateway?.close()
        oldHttp?.destroy()
    }

    fun clash(): IClashManager =
        gateway ?: throw IllegalStateException("ServiceClient not connected")

    fun profile(): IProfileManager =
        profileManager ?: throw IllegalStateException("ServiceClient not connected")

    fun isConnected(): Boolean = synchronized(stateLock) {
        initialized && gateway != null && profileManager != null
    }

    /** 探测已配置的远程后端，无需执行完整的 [connect] 调用。可在 [connect] 之前安全调用；临时 [HttpClashManager] 用完即销毁。 */
    suspend fun probe(): Boolean {
        val store = remoteStore ?: return false
        val backend = store.activeBackend() ?: return false
        val probeManager = HttpClashManager(backendProvider = { backend })
        return try {
            probeManager.probe()
        } finally {
            probeManager.destroy()
        }
    }

    private inline fun <reified T> instantiateServiceObject(className: String, context: Context): T {
        val clazz = Class.forName(className)
        val instance = clazz.getConstructor(Context::class.java).newInstance(context)
        return (instance as? T) ?: error("$className does not implement ${T::class.java.name}")
    }
}
