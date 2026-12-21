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

package com.suanran.dreambox.runtime.client.util

import android.content.Intent
import android.net.Uri
import com.suanran.dreambox.core.contract.NetworkSettingsReader
import com.suanran.dreambox.core.util.coroutine.AutoStartSessionGate
import com.suanran.dreambox.runtime.api.constants.Intents
import com.suanran.dreambox.runtime.client.ProfilesRepository
import com.suanran.dreambox.runtime.client.ProxyFacade
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.koin.core.component.KoinComponent
import org.koin.core.component.inject
import timber.log.Timber

private const val CLASH_SCHEME = "clash"
private const val CLASH_META_SCHEME = "clashmeta"
private const val INSTALL_CONFIG_HOST = "install-config"
private const val INSTALL_CONFIG_QUERY_PARAM = "url"

fun extractPendingImportUrl(intent: Intent?): String? {
    val uri = intent?.data ?: return null
    val scheme = uri.scheme
    if (scheme != CLASH_SCHEME && scheme != CLASH_META_SCHEME) {
        return null
    }
    if (uri.host != INSTALL_CONFIG_HOST) {
        return null
    }
    val innerUrl = uri.getQueryParameter(INSTALL_CONFIG_QUERY_PARAM)
        ?.trim()
        ?.takeIf { it.isNotBlank() }
        ?: return null
    // B-49: validate the inner import URL here instead of trusting every
    // caller. Only http(s) subscription URLs with a host are importable;
    // file/content/intent/javascript etc. deep-link payloads are rejected.
    // (http stays allowed: plain-http subscriptions are still in use;
    // tightening to https-only needs the same user confirmation as the
    // override-import change.)
    val innerUri = runCatching { Uri.parse(innerUrl) }.getOrNull() ?: return null
    val innerScheme = innerUri.scheme?.lowercase()
    if (innerScheme != "https" && innerScheme != "http") {
        Timber.w("Rejecting pending import url with scheme=%s", innerScheme)
        return null
    }
    if (innerUri.host.isNullOrBlank()) {
        Timber.w("Rejecting pending import url without host")
        return null
    }
    return innerUrl
}

class IntentController(private val scope: CoroutineScope, private val packageName: String) : KoinComponent {

    private val proxyFacade: ProxyFacade by inject()
    private val profilesRepository: ProfilesRepository by inject()
    private val networkSettingsStorage: NetworkSettingsReader by inject()

    private enum class ExternalAction { START, STOP }

    // B-49: external START/STOP intents are executed strictly in arrival
    // order through one queue + one consumer. Previously each intent was
    // its own scope.launch, so a fast START→STOP could execute reversed
    // and leave the proxy in the opposite of the last requested state.
    // (A Mutex alone would not guarantee this: launch/mutex acquisition
    // order on a multi-thread dispatcher is not FIFO.)
    private val actionQueue = Channel<ExternalAction>(Channel.UNLIMITED)
    private val consumerLock = Any()
    private var consumerJob: Job? = null // guarded by consumerLock

    fun handleIntent(intent: Intent?) {
        intent?.let { safeIntent ->
            when (safeIntent.action) {
                Intents.actionStartClash(packageName) -> enqueue(ExternalAction.START)
                Intents.actionStopClash(packageName) -> enqueue(ExternalAction.STOP)
                else -> {}
            }
        }
    }

    private fun enqueue(action: ExternalAction) {
        ensureConsumer()
        if (actionQueue.trySend(action).isFailure) {
            Timber.e("External intent queue closed; dropping %s", action)
        }
    }

    private fun ensureConsumer() {
        synchronized(consumerLock) {
            if (consumerJob?.isActive == true) return
            consumerJob = scope.launch {
                for (action in actionQueue) {
                    when (action) {
                        ExternalAction.START -> handleStartClash()
                        ExternalAction.STOP -> handleStopClash()
                    }
                }
            }
        }
    }

    // Fault barrier: external intents must never crash the app; any failure
    // is logged only. CancellationException is rethrown so scope teardown
    // is not swallowed (B-49).
    @Suppress("TooGenericExceptionCaught")
    private suspend fun handleStartClash() {
        try {
            val activeProfile = profilesRepository.queryActiveProfile()
            if (activeProfile == null) {
                Timber.w("Skip external start: no active profile")
                return
            }

            Timber.i("External start: profile=${activeProfile.name}")
            AutoStartSessionGate.clearManualPaused()

            val mode = networkSettingsStorage.runMode.value
            proxyFacade.startProxy(mode)

            Timber.i("External start ok")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.e(error, "External start failed")
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun handleStopClash() {
        Timber.i("External stop")
        try {
            AutoStartSessionGate.markManualPaused()
            proxyFacade.stopProxy()
            Timber.i("External stop ok")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            Timber.e(error, "External stop failed")
        }
    }
}
