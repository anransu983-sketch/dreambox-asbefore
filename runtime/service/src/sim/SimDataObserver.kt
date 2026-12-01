package com.suanran.dreambox.runtime.service.sim

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.telephony.SubscriptionManager

/**
 * 观察默认数据卡（双卡切换）变化，不申请 READ_PHONE_STATE：
 * 只读系统公开的默认数据订阅号。Android 12+ 从默认网络能力的 subscriptionIds 取，
 * 更早版本回落 SubscriptionManager.getDefaultDataSubscriptionId()。
 */
class SimDataObserver(
    context: Context,
    private val onChanged: (Int) -> Unit,
) {
    private val appContext = context.applicationContext
    private val connectivity = appContext.getSystemService(ConnectivityManager::class.java)
    private val lock = Any()
    private var started = false
    private var lastSubscriptionId: Int = SubscriptionManager.INVALID_SUBSCRIPTION_ID
    private var hasEmitted = false

    private val callback =
        object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                emit(currentSubscriptionId(capabilities))
            }

            override fun onLost(network: Network) {
                emit(currentSubscriptionId(null))
            }
        }

    fun start() {
        synchronized(lock) {
            if (started) return
            started = true
        }
        emit(currentSubscriptionId(null), force = true)
        runCatching { connectivity?.registerDefaultNetworkCallback(callback) }
    }

    fun stop() {
        val shouldUnregister =
            synchronized(lock) {
                if (!started) {
                    false
                } else {
                    started = false
                    hasEmitted = false
                    true
                }
            }
        if (shouldUnregister) {
            runCatching { connectivity?.unregisterNetworkCallback(callback) }
        }
    }

    fun refresh() {
        emit(currentSubscriptionId(null), force = true)
    }

    private fun currentSubscriptionId(capabilities: NetworkCapabilities?): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && capabilities != null) {
            val ids = runCatching { capabilities.subscriptionIds }.getOrDefault(emptySet())
            ids.firstOrNull()?.let { return it }
        }
        return runCatching { SubscriptionManager.getDefaultDataSubscriptionId() }
            .getOrDefault(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
    }

    private fun emit(subscriptionId: Int, force: Boolean = false) {
        val shouldEmit =
            synchronized(lock) {
                if (!started) {
                    false
                } else {
                    val changed = !hasEmitted || lastSubscriptionId != subscriptionId
                    lastSubscriptionId = subscriptionId
                    hasEmitted = true
                    force || changed
                }
            }
        if (shouldEmit) onChanged(subscriptionId)
    }

    companion object {
        fun currentDataSubscriptionId(context: Context): Int {
            val connectivity = context.getSystemService(ConnectivityManager::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val network = connectivity?.activeNetwork
                val capabilities = network?.let { connectivity.getNetworkCapabilities(it) }
                val ids = runCatching { capabilities?.subscriptionIds }.getOrDefault(null)
                ids?.firstOrNull()?.let { return it }
            }
            return runCatching { SubscriptionManager.getDefaultDataSubscriptionId() }
                .getOrDefault(SubscriptionManager.INVALID_SUBSCRIPTION_ID)
        }
    }
}
