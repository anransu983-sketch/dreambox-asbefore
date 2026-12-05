package com.suanran.dreambox.runtime.service.root

import com.suanran.dreambox.core.util.AppBindingStore
import com.topjohnwu.superuser.Shell
import java.util.concurrent.atomic.AtomicBoolean
import timber.log.Timber

/**
 * 强隔离的 root 特权动作（优先于 Shizuku）：常驻内核规则（绑定 UID 只放行 TUN 出口）、
 * iptables 按 UID 断网、am 强停、AppOps 后台压制。
 * 全部经 libsu root shell 执行；没有 root 或命令失败时返回 false，由调用方回落 Shizuku。
 *
 * 1.220 借鉴 BoxProxy/boxctl 的批量下发：隔离规则不再逐条 -C/-I 试探，而是单次 shell
 * 按 fail-closed 顺序整批提交——先把 DROP 顶到链首并挂上 OUTPUT 跳转（此刻起该 UID
 * 已断网兜底），再把回环/TUN 放行插到 DROP 之上，最后清过期接口。任一步失败时
 * 保留 DROP+jump（断网）而不是撤掉跳转（直连），失败方向永远朝断网一侧。
 */
internal object RootPrivilegedActions {

    private const val ISO_CHAIN = "DREAMBOX_ISO"
    private const val TUN_GATEWAY4 = "172.19.0.1"
    private const val TUN_GATEWAY6 = "fdfe:dcba:9876::1"
    private val IFACE_NAME_REGEX = Regex("^[A-Za-z0-9._-]+$")

    @Volatile
    private var ebpfMatcherSupported: Boolean? = null

    private val ebpfDetecting = AtomicBoolean(false)

    fun isRootAvailable(): Boolean =
        runCatching { Shell.getShell().isRoot }.getOrDefault(false)

    /**
     * eBPF xt_bpf 匹配器能力检测（BoxProxy boxbpf 同路）：内核配置与 iptables 模块
     * 两处都确认才算支持。1.221 起检测只在后台线程跑、结果缓存，同步路径只读缓存，
     * 绝不让一次能力探测占住主 shell 拖慢 RootService 绑定。检测只决定日志与后续
     * 可选路径，隔离规则本身仍走 owner 匹配，不因检测结果切换数据面。
     */
    fun detectEbpfMatcherSupport(): Boolean {
        ebpfMatcherSupported?.let { return it }
        if (!isRootAvailable()) return false
        if (ebpfDetecting.compareAndSet(false, true)) {
            Thread(
                    {
                        try {
                            val supported = computeEbpfMatcherSupport()
                            ebpfMatcherSupported = supported
                            Timber.i(
                                "RootPrivilegedActions eBPF xt_bpf matcher supported=$supported"
                            )
                        } finally {
                            ebpfDetecting.set(false)
                        }
                    },
                    "ebpf-matcher-detect",
                )
                .apply {
                    isDaemon = true
                    start()
                }
        }
        return false
    }

    private fun computeEbpfMatcherSupport(): Boolean =
        runCatching {
                val stdout = mutableListOf<String>()
                val result =
                    Shell.cmd(
                            "zcat /proc/config.gz 2>/dev/null | grep -q '^CONFIG_NETFILTER_XT_MATCH_BPF=[ym]' " +
                                "&& iptables -w 3 -m bpf --help >/dev/null 2>&1 && echo BPF_OK"
                        )
                        .to(stdout)
                        .exec()
                result.isSuccess && stdout.any { it.contains("BPF_OK") }
            }
            .getOrDefault(false)

    /**
     * 常驻规则：绑定 UID 的出站只放行回环与 TUN 接口，其余 DROP。规则常驻内核，
     * 梦盒进程被杀、主 TUN 与守护切换、重启运行时都不出现直连空窗；重启手机后规则随
     * 内核一起消失，且临时 root 需重新取得，调用方在同步时重新下发。
     */
    fun setUidTunOnly(uid: Int, enabled: Boolean): Boolean =
        syncUidTunOnly(mapOf(uid to enabled))

    /** 多个 UID 一次整批同步（守护周期重申走这里，避免逐 UID 多次 shell 往返）。 */
    fun syncUidTunOnly(states: Map<Int, Boolean>): Boolean {
        val valid = states.filterKeys { it >= 0 }
        if (valid.isEmpty() || !isRootAvailable()) return false
        val tunIfaces = tunInterfaceNames()
        val v4 = applyTunOnlyBatch("iptables", valid, tunIfaces)
        val v6 = applyTunOnlyBatch("ip6tables", valid, tunIfaces)
        Timber.i(
            "RootPrivilegedActions tunOnly batch=$valid ifaces=$tunIfaces v4=$v4 v6=$v6 " +
                "ebpf=${detectEbpfMatcherSupport()}"
        )
        return v4 && v6
    }

    private fun applyTunOnlyBatch(
        binary: String,
        states: Map<Int, Boolean>,
        tunIfaces: List<String>,
    ): Boolean {
        val enabling = states.filterValues { it }.keys
        val disabling = states.filterValues { !it }.keys
        val script = buildString {
            if (enabling.isNotEmpty()) {
                // 1) 建链并把 DROP 顶到链首：链一旦被挂上，默认即断网。
                append("$binary -w 3 -N $ISO_CHAIN 2>/dev/null; ")
                append("$binary -w 3 -C $ISO_CHAIN -j DROP 2>/dev/null || $binary -w 3 -I $ISO_CHAIN 1 -j DROP; ")
                // 2) 先挂 OUTPUT 跳转再补放行：跳转生效瞬间 UID 已被 DROP 兜底，无直连空窗。
                for (uid in enabling) {
                    append(
                        "$binary -w 3 -C OUTPUT -m owner --uid-owner $uid -j $ISO_CHAIN 2>/dev/null || " +
                            "$binary -w 3 -I OUTPUT -m owner --uid-owner $uid -j $ISO_CHAIN; "
                    )
                }
                // 3) 放行插到链首（DROP 之上）：回环与当前 TUN 接口。
                append("$binary -w 3 -C $ISO_CHAIN -o lo -j ACCEPT 2>/dev/null || $binary -w 3 -I $ISO_CHAIN 1 -o lo -j ACCEPT; ")
                for (iface in tunIfaces) {
                    append(
                        "$binary -w 3 -C $ISO_CHAIN -o $iface -j ACCEPT 2>/dev/null || " +
                            "$binary -w 3 -I $ISO_CHAIN 1 -o $iface -j ACCEPT; "
                    )
                }
                // 不删 DROP：链首 DROP 被 ACCEPT 逐条顶到链尾，全程至少一条 DROP 在链内，
                // 任何瞬间掉出链尾的流量都被 DROP 兜住，不出现重建空窗。
            }
            for (uid in disabling) {
                // 1.221：删除循环封顶并在删除失败时退出，绝不让 shell 任务无限转圈
                // 堵住 RootService 的根进程启动任务。
                append(
                    "n=0; while [ \$n -lt 16 ] && $binary -w 3 -C OUTPUT -m owner --uid-owner $uid -j $ISO_CHAIN 2>/dev/null; " +
                        "do $binary -w 3 -D OUTPUT -m owner --uid-owner $uid -j $ISO_CHAIN || break; n=\$((n+1)); done; "
                )
            }
            append("true")
        }
        val applied =
            runCatching { Shell.cmd(script).exec().isSuccess }
                .onFailure { error -> Timber.w(error, "RootPrivilegedActions tunOnly batch $binary failed") }
                .getOrDefault(false)
        if (!applied) {
            // 失败方向朝断网：尽力补上 DROP+jump，绝不撤跳转放直连。
            if (enabling.isNotEmpty()) {
                runCatching {
                    Shell.cmd(
                            "$binary -w 3 -N $ISO_CHAIN 2>/dev/null; " +
                                "$binary -w 3 -C $ISO_CHAIN -j DROP 2>/dev/null || $binary -w 3 -A $ISO_CHAIN -j DROP; " +
                                enabling.joinToString("") { uid ->
                                    "$binary -w 3 -C OUTPUT -m owner --uid-owner $uid -j $ISO_CHAIN 2>/dev/null || " +
                                        "$binary -w 3 -I OUTPUT -m owner --uid-owner $uid -j $ISO_CHAIN; "
                                } + "true"
                        )
                        .exec()
                }
            }
            return false
        }
        if (enabling.isEmpty()) return true
        // 校验链形态：DROP 必须存在且在所有 ACCEPT 之后；形态不对视为失败（已 fail-closed）。
        if (!verifyChainShape(binary)) return false
        // 清掉已不存在的 TUN 接口的旧放行规则；新规则已先插入，不出现空窗。
        val stale = staleAcceptIfaces(binary, tunIfaces.toSet() + "lo")
        for (iface in stale) {
            runCatching {
                Shell.cmd("$binary -w 3 -D $ISO_CHAIN -o $iface -j ACCEPT").exec()
            }
        }
        return true
    }

    /**
     * 一键自检用：只读常驻链现状（链在位、形态、OUTPUT 跳转覆盖的 UID），不改任何规则。
     * 无 root 或命令失败返回 null，调用方报「无法核」。
     */
    fun readIsolationChain(): com.suanran.dreambox.core.contract.IsolationChainSnapshot? {
        if (!isRootAvailable()) return null
        fun chainRules(binary: String): List<String>? {
            val stdout = mutableListOf<String>()
            val result =
                runCatching { Shell.cmd("$binary -w 3 -S $ISO_CHAIN").to(stdout).exec() }
                    .getOrNull() ?: return null
            if (!result.isSuccess) return null
            return stdout.map { it.trim() }.filter { it.startsWith("-A $ISO_CHAIN") }
        }
        fun shapeOk(rules: List<String>): Boolean {
            val dropIndex = rules.indexOfFirst { it.endsWith("-j DROP") }
            if (dropIndex < 0) return false
            return rules.drop(dropIndex + 1).none { it.endsWith("-j ACCEPT") }
        }
        fun coveredUids(binary: String): Set<Int> {
            val stdout = mutableListOf<String>()
            val result =
                runCatching { Shell.cmd("$binary -w 3 -S OUTPUT").to(stdout).exec() }
                    .getOrNull() ?: return emptySet()
            if (!result.isSuccess) return emptySet()
            val pattern = Regex("""--uid-owner (\d+) -j $ISO_CHAIN""")
            return stdout.mapNotNull { pattern.find(it)?.groupValues?.get(1)?.toIntOrNull() }
                .toSet()
        }
        fun dropPackets(binary: String): Long {
            val stdout = mutableListOf<String>()
            val result =
                runCatching { Shell.cmd("$binary -w 3 -L $ISO_CHAIN -v -n -x").to(stdout).exec() }
                    .getOrNull() ?: return -1
            if (!result.isSuccess) return -1
            var total = -1L
            for (line in stdout) {
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size >= 3 && parts[2] == "DROP") {
                    val pkts = parts[0].toLongOrNull() ?: continue
                    total = if (total < 0) pkts else total + pkts
                }
            }
            return total
        }
        val v4Rules = chainRules("iptables")
        val v6Rules = chainRules("ip6tables")
        return com.suanran.dreambox.core.contract.IsolationChainSnapshot(
            v4ChainPresent = v4Rules != null,
            v6ChainPresent = v6Rules != null,
            v4ShapeOk = v4Rules?.let(::shapeOk) ?: false,
            v6ShapeOk = v6Rules?.let(::shapeOk) ?: false,
            coveredUids = coveredUids("iptables") + coveredUids("ip6tables"),
            dropPacketsV4 = dropPackets("iptables"),
            dropPacketsV6 = dropPackets("ip6tables"),
        )
    }

    private fun verifyChainShape(binary: String): Boolean {
        val stdout = mutableListOf<String>()
        val result =
            runCatching { Shell.cmd("$binary -w 3 -S $ISO_CHAIN").to(stdout).exec() }.getOrNull()
                ?: return false
        if (!result.isSuccess) return false
        val rules = stdout.map { it.trim() }.filter { it.startsWith("-A $ISO_CHAIN") }
        val dropIndex = rules.indexOfFirst { it.endsWith("-j DROP") }
        if (dropIndex < 0) return false
        // DROP 之后不许再有 ACCEPT（否则放行被 DROP 遮住或顺序已乱）。
        return rules.drop(dropIndex + 1).none { it.endsWith("-j ACCEPT") }
    }

    private fun staleAcceptIfaces(binary: String, keep: Set<String>): List<String> {
        val stdout = mutableListOf<String>()
        val result = runCatching { Shell.cmd("$binary -w 3 -S $ISO_CHAIN").to(stdout).exec() }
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
                "$binary -w 3 -C $rule 2>/dev/null || $binary -w 3 -I $rule"
            } else {
                "n=0; while [ \$n -lt 16 ] && $binary -w 3 -C $rule 2>/dev/null; do $binary -w 3 -D $rule || break; n=\$((n+1)); done; true"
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
