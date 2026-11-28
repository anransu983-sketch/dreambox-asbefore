package com.suanran.dreambox.runtime.service.session

import android.content.Context
import com.suanran.dreambox.runtime.service.root.RootPrivilegedActions
import com.suanran.dreambox.runtime.service.shizuku.ShizukuManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** 强隔离特权动作门面：root 优先，root 不可用或失败时回落 Shizuku。 */
internal object IsolationPrivilegedActions {

    suspend fun setUidNetworkingBlocked(context: Context, uid: Int, blocked: Boolean): Boolean {
        val rootOk =
            withContext(Dispatchers.IO) { RootPrivilegedActions.setUidNetworkingBlocked(uid, blocked) }
        if (rootOk) return true
        return ShizukuManager.setUidNetworkingBlocked(context, uid, blocked)
    }

    suspend fun forceStopPackage(context: Context, packageName: String, userId: Int): Boolean {
        val rootOk =
            withContext(Dispatchers.IO) {
                RootPrivilegedActions.forceStopPackage(packageName, userId)
            }
        if (rootOk) return true
        return ShizukuManager.forceStopPackage(context, packageName, userId)
    }

    suspend fun setStandbyRestricted(
        context: Context,
        packageName: String,
        userId: Int,
        restricted: Boolean,
    ): Boolean {
        val rootOk =
            withContext(Dispatchers.IO) {
                RootPrivilegedActions.setBackgroundRestricted(packageName, userId, restricted)
            }
        if (rootOk) return true
        return ShizukuManager.setPackageStandbyRestricted(packageName, userId, restricted)
    }
}
