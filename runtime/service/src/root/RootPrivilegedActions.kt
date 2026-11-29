package com.suanran.dreambox.runtime.service.root

import com.suanran.dreambox.core.util.AppBindingStore
import com.topjohnwu.superuser.Shell
import timber.log.Timber

/**
 * 强隔离的 root 特权动作（优先于 Shizuku）：常驻内核规则（绑定 UID 只放行 TUN 出口）、
 * iptables 按 UID 断网、am 强停、AppOps 后台压制。
 * 全部经 libsu root shell 执行；没有 root 或命令失败时返回 false，由调用方回落 Shizuku。
 */
internal object RootPrivilegedActions {

    private const val ISO_CHAIN = "DREAMBOX_ISO"
    private const val TUN_GATEWAY4 = "172.19.0.1"
    private const val TUN_GATEWAY6 = "fdfe:dcba:9876::1"
    private val IFACE_NAME_REGEX = Regex("^[A-Za-z0-9._-]+$")

    fun isRootAvailable(): Boolean =
        runCatching { Shell.getShell().isRoot }.getOrDefault(false)

    /**
     * 常驻规则：绑定 UID 的出站只放行回环与 TUN 接口，其余 DROP。规则常驻内核，
     * 梦盒进程被杀、主 TUN 与守护切换、重启运行时都不出现直连空窗；重启手机后规则随
     * 内核一起消失，且临时 root 需重新取得，调用方在同步时重新下发。
     */
    fun setUidTunOnly(uid: Int, enabled: Boolean): Boolean {
        if (uid < 0 || !isRootAvailable()) return false
        val tunIfaces = if (enabled) tunInterfaceNames() else emptyList()
        val v4 = setTunOnlyRule("iptables", uid, enabled, tunIfaces)
        val v6 = setTunOnlyRule("ip6tables", uid, enabled, tunIfaces)
        Timber.i("RootPrivilegedActions uid $uid tunOnly=$enabled ifaces=$tunIfaces v4=$v4 v6=$v6")
        return v4 && v6
    }

    private fun setTunOnlyRule(
        binary: String,
        uid: Int,
        enabled: Boolean,
        tunIfaces: List<String>,
    ): Boolean {
        val jump = "OUTPUT -m owner --uid-owner $uid -j $ISO_CHAIN"
        val command =
            if (!enabled) {
                "while $binary -w -C $jump 2>/dev/null; do $binary -w -D $jump; done; true"
            } else {
                buildString {
                    append("$binary -w -N $ISO_CHAIN 2>/dev/null; ")
                    append("$binary -w -C $ISO_CHAIN -o lo -j ACCEPT 2>/dev/null || $binary -w -I $ISO_CHAIN 1 -o lo -j ACCEPT; ")
                    for (iface in tunIfaces) {
                        append("$binary -w -C $ISO_CHAIN -o $iface -j ACCEPT 2>/dev/null || $binary -w -I $ISO_CHAIN 1 -o $iface -j ACCEPT; ")
                    }
                    append("$binary -w -C $ISO_CHAIN -j DROP 2>/dev/null || $binary -w -A $ISO_CHAIN -j DROP; ")
                    append("$binary -w -C $jump 2>/dev/null || $binary -w -I $jump")
                }
            }
        val applied =
            runCatching { Shell.cmd(command).exec().isSuccess }
                .onFailure { error -> Timber.w(error, "RootPrivilegedActions tunOnly $binary failed") }
                .getOrDefault(false)
        if (!applied || !enabled) return applied
        // 清掉已不存在的 TUN 接口的旧放行规则；新规则已先插入，不出现空窗。
        val stale = staleAcceptIfaces(binary, tunIfaces.toSet() + "lo")
        for (iface in stale) {
            runCatching {
                Shell.cmd("$binary -w -D $ISO_CHAIN -o $iface -j ACCEPT").exec()
            }
        }
        return true
    }

    private fun staleAcceptIfaces(binary: String, keep: Set<String>): List<String> {
        val stdout = mutableListOf<String>()
        val result = runCatching { Shell.cmd("$binary -w -S $ISO_CHAIN").to(stdout).exec() }
            .getOrNull() ?: return emptyList()
        if (!result.isSuccess) return emptyList()
        val pattern = Regex("""^-A $ISO_CHAIN -o (\S+) -j ACCEPT$""")
        return stdout.mapNotNull { line ->
            val iface = pattern.find(line.trim())?.groupValues?.get(1) ?: return@mapNotNull null
            iface.takeIf { it !in keep && IFACE_NAME_REGEX.matches(it) }
        }
    }

    /** 当前承载 TUN 网关地址的接口名（主 TUN 与守护 TUN 同网关）；找不到时返回空，规则退化为全 DROP。 */
    private fun tunInterfaceNames(): List<String> =
        runCatching {
                java.net.NetworkInterface.getNetworkInterfaces().toList()
                    .filter { iface ->
                        runCatching { iface.isUp }.getOrDefault(false) &&
                            IFACE_NAME_REGEX.matches(iface.name)
                    }
                    .filter { iface ->
                        iface.inetAddresses.toList().any { address ->
                            address.hostAddress == TUN_GATEWAY4 ||
                                address.hostAddress == TUN_GATEWAY6
                        }
                    }
                    .map { it.name }
                    .distinct()
            }
            .getOrDefault(emptyList())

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
