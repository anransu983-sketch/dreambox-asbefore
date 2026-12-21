package com.suanran.dreambox.runtime.service.session

import android.content.Context
import com.suanran.dreambox.runtime.service.root.RootPrivilegedActions
import com.suanran.dreambox.runtime.service.shizuku.ShizukuManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/** 强隔离特权动作门面：root 优先，root 不可用或失败时回落 Shizuku。 */
internal object IsolationPrivilegedActions {

    /**
     * 常驻内核规则（只放行 TUN 出口）只有 root 能下：Shizuku 的系统防火墙是全断形态，
     * 常驻会连 TUN 路径一起断掉，因此这里不回落 Shizuku。
     */
    suspend fun setUidTunOnly(uid: Int, enabled: Boolean): Boolean =
        withContext(Dispatchers.IO) { RootPrivilegedActions.setUidTunOnly(uid, enabled) }

    /** 多个 UID 一次整批同步常驻规则（1.220 批量下发，守护重申走这里）。 */
    suspend fun syncUidTunOnly(states: Map<Int, Boolean>): Boolean =
        withContext(Dispatchers.IO) { RootPrivilegedActions.syncUidTunOnly(states) }

    /**
     * 同时清掉 root 全断规则与 Shizuku 系统防火墙规则，避免旧层残留。
     *
     * A-12：两层都必须尝试且结果必须可见——任一层清失败都返回 false，调用方据此
     * 告警/保留记录重试，而不是误以为旧全断规则已撤（清不掉会让绑定应用连 TUN
     * 都走不了）。root 不可用时 root 侧返回 false：此前 root 下过的规则可能仍在，
     * 因此同样算未清干净。
     */
    suspend fun clearUidNetworkingBlocks(context: Context, uid: Int): Boolean {
        val rootOk =
            withContext(Dispatchers.IO) {
                RootPrivilegedActions.setUidNetworkingBlocked(uid, blocked = false)
            }
        val shizukuOk = ShizukuManager.setUidNetworkingBlocked(context, uid, blocked = false)
        if (!rootOk || !shizukuOk) {
            Timber.w(
                "IsolationPrivilegedActions: clear networking blocks uid=%d rootOk=%s shizukuOk=%s",
                uid,
                rootOk,
                shizukuOk,
            )
        }
        return rootOk && shizukuOk
    }

    suspend fun setUidNetworkingBlocked(context: Context, uid: Int, blocked: Boolean): Boolean {
        if (!blocked) {
            // A-12：解除全断必须两层都清。旧实现 root 成功即 return，Shizuku 侧
            // 旧规则残留会继续全断该 UID。
            return clearUidNetworkingBlocks(context, uid)
        }
        val rootOk =
            withContext(Dispatchers.IO) { RootPrivilegedActions.setUidNetworkingBlocked(uid, blocked) }
        if (rootOk) return true
        val shizukuOk = ShizukuManager.setUidNetworkingBlocked(context, uid, blocked)
        if (!shizukuOk) {
            Timber.w(
                "IsolationPrivilegedActions: set networking blocked uid=%d failed on root and shizuku",
                uid,
            )
        }
        return shizukuOk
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
