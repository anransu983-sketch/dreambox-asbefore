package com.suanran.dreambox.runtime.service.root

import com.suanran.dreambox.core.util.AppBindingStore
import com.topjohnwu.superuser.Shell
import timber.log.Timber

/**
 * 强隔离的 root 特权动作（优先于 Shizuku）：iptables 按 UID 断网、am 强停、AppOps 后台压制。
 * 全部经 libsu root shell 执行；没有 root 或命令失败时返回 false，由调用方回落 Shizuku。
 */
internal object RootPrivilegedActions {

    fun setUidNetworkingBlocked(uid: Int, blocked: Boolean): Boolean {
        if (uid < 0) return false
        val v4 = setIptablesRule("iptables", uid, blocked)
        val v6 = setIptablesRule("ip6tables", uid, blocked)
        Timber.i("RootPrivilegedActions uid $uid blocked=$blocked v4=$v4 v6=$v6")
        return v4 && v6
    }

    private fun setIptablesRule(binary: String, uid: Int, blocked: Boolean): Boolean {
        val rule = "OUTPUT -m owner --uid-owner $uid -j DROP"
        val command =
            if (blocked) {
                "$binary -C $rule 2>/dev/null || $binary -I $rule"
            } else {
                "while $binary -C $rule 2>/dev/null; do $binary -D $rule; done; true"
            }
        return runCatching { Shell.cmd(command).exec().isSuccess }
            .onFailure { error -> Timber.w(error, "RootPrivilegedActions $binary failed") }
            .getOrDefault(false)
    }

    fun forceStopPackage(packageName: String, userId: Int): Boolean {
        if (!AppBindingStore.isValidPackageName(packageName)) return false
        return runCatching {
                Shell.cmd("am force-stop --user $userId $packageName").exec().isSuccess
            }
            .onFailure { error -> Timber.w(error, "RootPrivilegedActions force-stop failed") }
            .getOrDefault(false)
    }

    /** 后台压制：关掉后台运行与后台唤醒（黑阈式待机压制的 root 等价物）。 */
    fun setBackgroundRestricted(packageName: String, userId: Int, restricted: Boolean): Boolean {
        if (!AppBindingStore.isValidPackageName(packageName)) return false
        val mode = if (restricted) "ignore" else "allow"
        return runCatching {
                Shell.cmd(
                        "cmd appops set --user $userId $packageName RUN_IN_BACKGROUND $mode",
                        "cmd appops set --user $userId $packageName RUN_ANY_IN_BACKGROUND $mode",
                    )
                    .exec()
                    .isSuccess
            }
            .onFailure { error -> Timber.w(error, "RootPrivilegedActions appops failed") }
            .getOrDefault(false)
    }
}
