package com.suanran.dreambox.runtime.client.internal

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import com.suanran.dreambox.runtime.api.constants.Intents
import com.suanran.dreambox.runtime.api.contract.AppScreenState
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import timber.log.Timber

internal sealed interface ProxyServiceEvent {
    data object ClashStarted : ProxyServiceEvent
    data class ClashStopped(val reason: String?) : ProxyServiceEvent
    data object ProfileChanged : ProxyServiceEvent
    data object ProfileLoaded : ProxyServiceEvent
    data object OverrideChanged : ProxyServiceEvent
    data object ServiceRecreated : ProxyServiceEvent
    data class RootRuntimeFailed(val error: String?) : ProxyServiceEvent
}

internal class ProxyEventBus(private val appContext: Context) {
    // B-54: 256-deep SUSPEND buffer. tryEmit failure is no longer silent:
    // the event is handed to an ordered overflow queue whose single consumer
    // suspends on emit until the collector catches up, so Started/Stopped
    // are not lost while reconcile is slow. Only if even the overflow queue
    // is full/closed is an event dropped, and that is counted + logged.
    private val _events = MutableSharedFlow<ProxyServiceEvent>(
        extraBufferCapacity = EVENT_BUFFER_CAPACITY,
        onBufferOverflow = BufferOverflow.SUSPEND,
    )
    val events: SharedFlow<ProxyServiceEvent> = _events.asSharedFlow()
    private val overflowedEventCount = AtomicLong(0L)
    private val droppedEventCount = AtomicLong(0L)
    private val overflowScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stateLock = Any()
    private var overflowChannel: Channel<ProxyServiceEvent>? = null // guarded by stateLock
    private var overflowJob: Job? = null // guarded by stateLock
    private var serviceEventsRegistered = false // guarded by stateLock
    val screenOn: StateFlow<Boolean> get() = AppScreenState.screenOn
    val actionClashRequestStop: String get() = Intents.actionClashRequestStop(appContext.packageName)
    private val actionServiceRecreated: String get() = Intents.actionServiceRecreated(appContext.packageName)
    private val actionClashStarted: String get() = Intents.actionClashStarted(appContext.packageName)
    private val actionClashStopped: String get() = Intents.actionClashStopped(appContext.packageName)
    private val actionProfileChanged: String get() = Intents.actionProfileChanged(appContext.packageName)
    private val actionProfileLoaded: String get() = Intents.actionProfileLoaded(appContext.packageName)
    private val actionOverrideChanged: String get() = Intents.actionOverrideChanged(appContext.packageName)
    private val actionRootRuntimeFailed: String get() = Intents.actionRootRuntimeFailed(appContext.packageName)
    private val serviceEventsReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val event = when (intent?.action ?: return) {
                actionClashStarted -> ProxyServiceEvent.ClashStarted
                actionClashStopped -> ProxyServiceEvent.ClashStopped(
                    intent.getStringExtra(Intents.EXTRA_STOP_REASON),
                )
                actionProfileLoaded -> ProxyServiceEvent.ProfileLoaded
                actionProfileChanged -> ProxyServiceEvent.ProfileChanged
                actionOverrideChanged -> ProxyServiceEvent.OverrideChanged
                actionServiceRecreated -> ProxyServiceEvent.ServiceRecreated
                actionRootRuntimeFailed -> ProxyServiceEvent.RootRuntimeFailed(
                    intent.getStringExtra("error"),
                )
                else -> return
            }
            emitEvent(event)
        }
    }

    private fun emitEvent(event: ProxyServiceEvent) {
        if (_events.tryEmit(event)) return
        val overflowed = overflowedEventCount.incrementAndGet()
        val channel = synchronized(stateLock) { overflowChannel }
        if (channel != null && channel.trySend(event).isSuccess) {
            Timber.w(
                "ProxyEventBus buffer full; queued %s for ordered overflow delivery (overflowed=%d)",
                event.javaClass.simpleName,
                overflowed,
            )
        } else {
            val dropped = droppedEventCount.incrementAndGet()
            Timber.e(
                "ProxyEventBus dropped %s: buffer and overflow queue unavailable (dropped=%d)",
                event.javaClass.simpleName,
                dropped,
            )
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun register() {
        registerServiceEventReceiver()
        AppScreenState.init(appContext)
    }

    fun unregister() {
        synchronized(stateLock) {
            if (!serviceEventsRegistered) return
            serviceEventsRegistered = false
            runCatching { appContext.unregisterReceiver(serviceEventsReceiver) }
                .onFailure { Timber.w(it, "Failed to unregister service event receiver") }
            overflowChannel?.close()
            overflowChannel = null
            overflowJob?.cancel()
            overflowJob = null
        }
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun registerServiceEventReceiver() {
        synchronized(stateLock) {
            if (serviceEventsRegistered) return
            val filter = IntentFilter().apply {
                addAction(actionClashStarted)
                addAction(actionClashStopped)
                addAction(actionProfileChanged)
                addAction(actionProfileLoaded)
                addAction(actionOverrideChanged)
                addAction(actionServiceRecreated)
                addAction(actionRootRuntimeFailed)
            }
            val registered = runCatching {
                when {
                    Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU ->
                        appContext.registerReceiver(
                            serviceEventsReceiver,
                            filter,
                            Context.RECEIVER_NOT_EXPORTED,
                        )
                    else -> registerReceiverNotExportedPre33(filter)
                }
            }.onFailure { error ->
                Timber.w(error, "Failed to register service event receiver")
            }.isSuccess
            if (!registered) return
            serviceEventsRegistered = true
            // Ordered overflow delivery: one consumer, so overflowed events
            // keep their relative order. (An overflowed event can still be
            // overtaken by a later event that fits the main buffer again;
            // that only happens after a >256-event backlog.)
            val channel = Channel<ProxyServiceEvent>(OVERFLOW_QUEUE_CAPACITY)
            overflowChannel = channel
            overflowJob = overflowScope.launch {
                for (event in channel) {
                    _events.emit(event)
                }
            }
        }
    }

    /**
     * B-54: pre-API-33 there is no RECEIVER_NOT_EXPORTED flag, and these
     * custom actions could be forged by other apps (fake ClashStopped).
     * Replicate the AndroidX ContextCompat mechanism manually (this module
     * has no androidx.core dependency): guard the receiver with the
     * signature-level `<package>.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`
     * that androidx.core's merged manifest declares (the app depends on
     * core-ktx) and that only same-signature senders hold. All legitimate
     * senders are this app itself (setPackage broadcasts). If the
     * permission is absent from the merged manifest, fall back to the
     * plain registration rather than silently receiving nothing.
     */
    private fun registerReceiverNotExportedPre33(filter: IntentFilter) {
        val permission = "${appContext.packageName}.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        val permissionDeclared = runCatching {
            @Suppress("DEPRECATION")
            appContext.packageManager.getPermissionInfo(permission, 0)
        }.isSuccess
        if (permissionDeclared) {
            appContext.registerReceiver(serviceEventsReceiver, filter, permission, null)
        } else {
            Timber.w(
                "Signature permission %s not declared; service event receiver " +
                    "is exported on this pre-33 device",
                permission,
            )
            appContext.registerReceiver(serviceEventsReceiver, filter)
        }
    }

    private companion object {
        private const val EVENT_BUFFER_CAPACITY = 256
        private const val OVERFLOW_QUEUE_CAPACITY = 1_024
    }
}
