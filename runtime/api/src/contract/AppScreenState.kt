package com.suanran.dreambox.runtime.api.contract

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.PowerManager
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide screen on/off state.
 *
 * Holds a single registered [BroadcastReceiver] per process so that multiple consumers
 * (proxy event bus, runtime gateways, traffic pollers, …) can observe screen state
 * without each registering their own duplicate receiver.
 *
 * Must be initialized once via [init] during application startup.
 */
object AppScreenState {
    private const val TAG = "AppScreenState"
    private val _screenOn = MutableStateFlow(true)
    val screenOn: StateFlow<Boolean> = _screenOn.asStateFlow()

    // B-52: init/destroy transitions are fully serialised under [lock].
    // Previously init CAS-flipped `initialized` before registering, so a
    // concurrent destroy could "unregister" a not-yet-registered receiver
    // and init then registered it anyway, leaking it with initialized=false.
    private val lock = Any()
    private var initialized = false // guarded by lock
    @Volatile private var appContext: Context? = null
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> _screenOn.value = true
                Intent.ACTION_SCREEN_OFF -> _screenOn.value = false
            }
        }
    }
    @SuppressLint("UnspecifiedRegisterReceiverFlag")
    fun init(context: Context) {
        synchronized(lock) {
            if (initialized) return
            val ctx = context.applicationContext ?: context
            runCatching {
                val pm = ctx.getSystemService(PowerManager::class.java)
                _screenOn.value = pm?.isInteractive != false
            }
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            // ACTION_SCREEN_ON/OFF are protected system broadcasts (other apps
            // cannot send them), so the pre-33 registration without
            // NOT_EXPORTED cannot be forged; a broadcast-permission guard
            // would instead risk blocking the system sender.
            val registered = runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    ctx.registerReceiver(receiver, filter)
                }
            }.onFailure { error ->
                Log.w(TAG, "Failed to register screen-state receiver", error)
            }.isSuccess
            if (registered) {
                appContext = ctx
                initialized = true
            }
        }
    }

    fun destroy() {
        synchronized(lock) {
            if (!initialized) return
            initialized = false
            val ctx = appContext
            appContext = null
            if (ctx != null) {
                runCatching { ctx.unregisterReceiver(receiver) }
                    .onFailure { error ->
                        Log.w(TAG, "Failed to unregister screen-state receiver", error)
                    }
            }
            _screenOn.value = true
        }
    }
}
