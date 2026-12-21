package com.suanran.dreambox.runtime.service.root

import com.suanran.dreambox.core.util.AppBindingStore
import com.topjohnwu.superuser.Shell
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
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

    // D-07：回环放行必须排除本机代理/控制/DNS 端口，否则绑定应用连 127.0.0.1:7890
    // (mihomo mixed-port 默认值)或 9090(external-controller)即可绕过隔离出口；
    // 用户自配的其它 mixed-port 不在此列，属已知残留面（见审计 D-07 报告）。
    private const val LOOPBACK_BLOCKED_TCP_PORTS = "53,7890,9090"
    private const val LOOPBACK_BLOCKED_UDP_PORTS = "53,7890"

    // D-04：libsu 6.0 的 Shell.Job 无超时 API（本仓亦无 submit 用法），统一用守护
    // 子线程 + Future 超时包裹 exec/getShell；超时按失败处理（fail-closed），
    // 调用方据此保留兜底。被放弃的 job 仍在 libsu 主 shell 队列中按提交顺序执行，
    // 不会与后续命令乱序。首次 getShell 可能等 Magisk 授权弹窗，给足时间。
    private const val SHELL_GET_TIMEOUT_MS = 15_000L
    private const val SHELL_EXEC_TIMEOUT_MS = 10_000L
    private const val SHELL_BATCH_TIMEOUT_MS = 20_000L

    internal fun <T> runShellWithTimeout(
        label: String,
        timeoutMs: Long,
        block: () -> T,
    ): T? {
        val task = FutureTask(Callable { block() })
        Thread(task, "root-shell-$label").apply {
            isDaemon = true
            start()
        }
        return try {
            task.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (error: TimeoutException) {
            task.cancel(true)
            Timber.w("RootPrivilegedActions shell timeout label=$label after ${timeoutMs}ms")
            null
        } catch (error: InterruptedException) {
            Thread.currentThread().interrupt()
            Timber.w(error, "RootPrivilegedActions shell interrupted label=$label")
            null
        } catch (error: ExecutionException) {
            Timber.w(error.cause ?: error, "RootPrivilegedActions shell failed label=$label")
            null
        }
    }

    internal fun execShellWithTimeout(
        label: String,
        timeoutMs: Long = SHELL_EXEC_TIMEOUT_MS,
        block: () -> Shell.Result,
    ): Shell.Result? = runShellWithTimeout(label, timeoutMs, block)

    @Volatile
    private var ebpfMatcherSupported: Boolean? = null

    private val ebpfDetecting = AtomicBoolean(false)

    fun isRootAvailable(): Boolean =
        runShellWithTimeout("getShell", SHELL_GET_TIMEOUT_MS) { Shell.getShell().isRoot }
            ?: false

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
                    execShellWithTimeout("ebpf-detect", SHELL_BATCH_TIMEOUT_MS) {
                        Shell.cmd(
                                "zcat /proc/config.gz 2>/dev/null | grep -q '^CONFIG_NETFILTER_XT_MATCH_BPF=[ym]' " +
                                    "&& iptables -w 3 -m bpf --help >/dev/null 2>&1 && echo BPF_OK"
                            )
                            .to(stdout)
                            .exec()
                    }
                result?.isSuccess == true && stdout.any { it.contains("BPF_OK") }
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
        // D-01：任一步失败必须让整批脚本以非零退出，绝不以 true 收尾把失败报成成功——
        // 调用方据此决定是否撤 Shizuku 全断兜底，假成功即绑定应用直连。-N 建链在链已
        // 存在时必然失败，属预期，不计入 fail；其余 -C||-I 复合命令任一支失败都计入。
        val script = buildString {
            append("fail=0; ")
            if (enabling.isNotEmpty()) {
                // 1) 建链并把 DROP 顶到链首：链一旦被挂上，默认即断网。
                append("$binary -w 3 -N $ISO_CHAIN 2>/dev/null; ")
                append("$binary -w 3 -C $ISO_CHAIN -j DROP 2>/dev/null || $binary -w 3 -I $ISO_CHAIN 1 -j DROP || fail=1; ")
                // 2) 先挂 OUTPUT 跳转再补放行：跳转生效瞬间 UID 已被 DROP 兜底，无直连空窗。
                for (uid in enabling) {
                    append(
                        "$binary -w 3 -C OUTPUT -m owner --uid-owner $uid -j $ISO_CHAIN 2>/dev/null || " +
                            "$binary -w 3 -I OUTPUT -m owner --uid-owner $uid -j $ISO_CHAIN || fail=1; "
                    )
                }
                // 3) 放行插到链首（DROP 之上）：回环（排除代理/控制/DNS 端口，D-07）
                // 与当前 TUN 接口。先删旧版无条件 lo 放行（删不掉即 fail，绝不留
                // 全放行回环），再下收窄规则；multiport 不可用时插入失败整批报
                // 失败，调用方保留全断兜底（fail-closed）。
                append(
                    "n=0; while [ \$n -lt 16 ] && $binary -w 3 -C $ISO_CHAIN -o lo -j ACCEPT 2>/dev/null; " +
                        "do $binary -w 3 -D $ISO_CHAIN -o lo -j ACCEPT || break; n=\$((n+1)); done; " +
                        "$binary -w 3 -C $ISO_CHAIN -o lo -j ACCEPT 2>/dev/null && fail=1; "
                )
                val icmpProto = if (binary == "ip6tables") "ipv6-icmp" else "icmp"
                append("$binary -w 3 -C $ISO_CHAIN -o lo -p tcp -m multiport ! --dports $LOOPBACK_BLOCKED_TCP_PORTS -j ACCEPT 2>/dev/null || $binary -w 3 -I $ISO_CHAIN 1 -o lo -p tcp -m multiport ! --dports $LOOPBACK_BLOCKED_TCP_PORTS -j ACCEPT || fail=1; ")
                append("$binary -w 3 -C $ISO_CHAIN -o lo -p udp -m multiport ! --dports $LOOPBACK_BLOCKED_UDP_PORTS -j ACCEPT 2>/dev/null || $binary -w 3 -I $ISO_CHAIN 1 -o lo -p udp -m multiport ! --dports $LOOPBACK_BLOCKED_UDP_PORTS -j ACCEPT || fail=1; ")
                append("$binary -w 3 -C $ISO_CHAIN -o lo -p $icmpProto -j ACCEPT 2>/dev/null || $binary -w 3 -I $ISO_CHAIN 1 -o lo -p $icmpProto -j ACCEPT || fail=1; ")
                for (iface in tunIfaces) {
                    append(
                        "$binary -w 3 -C $ISO_CHAIN -o $iface -j ACCEPT 2>/dev/null || " +
                            "$binary -w 3 -I $ISO_CHAIN 1 -o $iface -j ACCEPT || fail=1; "
                    )
                }
                // 不删 DROP：链首 DROP 被 ACCEPT 逐条顶到链尾，全程至少一条 DROP 在链内，
                // 任何瞬间掉出链尾的流量都被 DROP 兜住，不出现重建空窗。
            }
            for (uid in disabling) {
                // 1.221：删除循环封顶并在删除失败时退出，绝不让 shell 任务无限转圈
                // 堵住 RootService 的根进程启动任务。删不干净（跳转仍在）同样报失败，
                // 不让调用方误以为已解除。
                append(
                    "n=0; while [ \$n -lt 16 ] && $binary -w 3 -C OUTPUT -m owner --uid-owner $uid -j $ISO_CHAIN 2>/dev/null; " +
                        "do $binary -w 3 -D OUTPUT -m owner --uid-owner $uid -j $ISO_CHAIN || break; n=\$((n+1)); done; " +
                        "$binary -w 3 -C OUTPUT -m owner --uid-owner $uid -j $ISO_CHAIN 2>/dev/null && fail=1; "
                )
            }
            append("[ \$fail -eq 0 ]")
        }
        val applied =
            execShellWithTimeout("tunOnly-$binary", SHELL_BATCH_TIMEOUT_MS) {
                    Shell.cmd(script).exec()
                }
                ?.isSuccess ?: false
        if (!applied) {
            // 失败方向朝断网：尽力补上 DROP+jump，绝不撤跳转放直连；且如实报失败，
            // 调用方不得据此撤掉 Shizuku 全断兜底。
            applyDropFallback(binary, enabling)
            return false
        }
        if (enabling.isEmpty()) return true
        // 校验链形态：DROP 必须存在且在所有 ACCEPT 之后；形态不对视为失败（已 fail-closed）。
        // D-01：还必须校验每个启用 UID 的 OUTPUT→链跳转真的在位——链形态再对，
        // 没有跳转流量根本不进链，绑定应用照样直连。
        if (!verifyChainShape(binary) || !verifyOutputJumps(binary, enabling)) {
            Timber.w(
                "RootPrivilegedActions tunOnly $binary verify failed for uids=$enabling, " +
                    "keeping fail-closed fallback"
            )
            applyDropFallback(binary, enabling)
            return false
        }
        // 清掉已不存在的 TUN 接口的旧放行规则；新规则已先插入，不出现空窗。
        // keep 不含 lo：旧版无条件 `-o lo -j ACCEPT` 在此也算 stale 清掉（D-07），
        // 收窄后的 lo 规则带 -p/-m 参数不匹配 stale 正则，不会被误删。
        val stale = staleAcceptIfaces(binary, tunIfaces.toSet())
        for (iface in stale) {
            execShellWithTimeout("stale-$binary") {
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
                execShellWithTimeout("read-chain-$binary") {
                    Shell.cmd("$binary -w 3 -S $ISO_CHAIN").to(stdout).exec()
                } ?: return null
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
                execShellWithTimeout("read-output-$binary") {
                    Shell.cmd("$binary -w 3 -S OUTPUT").to(stdout).exec()
                } ?: return emptySet()
            if (!result.isSuccess) return emptySet()
            val pattern = Regex("""--uid-owner (\d+) -j $ISO_CHAIN""")
            return stdout.mapNotNull { pattern.find(it)?.groupValues?.get(1)?.toIntOrNull() }
                .toSet()
        }
        fun dropPackets(binary: String): Long {
            val stdout = mutableListOf<String>()
            val result =
                execShellWithTimeout("read-counters-$binary") {
                    Shell.cmd("$binary -w 3 -L $ISO_CHAIN -v -n -x").to(stdout).exec()
                } ?: return -1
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
            // D-01：取交集而非并集——只有 v4/v6 两栈跳转都在位的 UID 才算被覆盖，
            // 并集会掩盖单栈（尤其 IPv6）跳转缺失的泄漏，自检据此误报通过。
            coveredUids = coveredUids("iptables") intersect coveredUids("ip6tables"),
            dropPacketsV4 = dropPackets("iptables"),
            dropPacketsV6 = dropPackets("ip6tables"),
        )
    }

    /** 失败兜底：尽力把 DROP+jump 补上（断网方向），结果不影响已判定的失败。 */
    private fun applyDropFallback(binary: String, enabling: Set<Int>) {
        if (enabling.isEmpty()) return
        execShellWithTimeout("drop-fallback-$binary", SHELL_BATCH_TIMEOUT_MS) {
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

    /** 每个启用 UID 都必须有 OUTPUT --uid-owner 跳转进隔离链，缺一即失败。 */
    private fun verifyOutputJumps(binary: String, enabling: Set<Int>): Boolean {
        val stdout = mutableListOf<String>()
        val result =
            execShellWithTimeout("verify-jumps-$binary") {
                Shell.cmd("$binary -w 3 -S OUTPUT").to(stdout).exec()
            } ?: return false
        if (!result.isSuccess) return false
        val pattern = Regex("""--uid-owner (\d+) -j $ISO_CHAIN""")
        val covered =
            stdout.mapNotNull { pattern.find(it)?.groupValues?.get(1)?.toIntOrNull() }.toSet()
        return covered.containsAll(enabling)
    }

    private fun verifyChainShape(binary: String): Boolean {
        val stdout = mutableListOf<String>()
        val result =
            execShellWithTimeout("verify-chain-$binary") {
                Shell.cmd("$binary -w 3 -S $ISO_CHAIN").to(stdout).exec()
            } ?: return false
        if (!result.isSuccess) return false
        val rules = stdout.map { it.trim() }.filter { it.startsWith("-A $ISO_CHAIN") }
        val dropIndex = rules.indexOfFirst { it.endsWith("-j DROP") }
        if (dropIndex < 0) return false
        // DROP 之后不许再有 ACCEPT（否则放行被 DROP 遮住或顺序已乱）。
        return rules.drop(dropIndex + 1).none { it.endsWith("-j ACCEPT") }
    }

    private fun staleAcceptIfaces(binary: String, keep: Set<String>): List<String> {
        val stdout = mutableListOf<String>()
        val result =
            execShellWithTimeout("stale-list-$binary") {
                Shell.cmd("$binary -w 3 -S $ISO_CHAIN").to(stdout).exec()
            } ?: return emptyList()
        if (!result.isSuccess) return emptyList()
        val pattern = Regex("""^-A $ISO_CHAIN -o (\S+) -j ACCEPT$""")
        return stdout.mapNotNull { line ->
            val iface = pattern.find(line.trim())?.groupValues?.get(1) ?: return@mapNotNull null
            iface.takeIf { it !in keep && IFACE_NAME_REGEX.matches(it) }
        }
    }

    /**
     * 当前 TUN 接口名（主 TUN 与守护 TUN）。D-07：不再只认网关地址——须同时满足
     * 接口形态（point-to-point 或 tun 式命名）才认网关地址，避免任意持有该地址的
     * 接口被放行；反之已知命名（FlyCat/tun*）的 p2p 接口即使网关地址被覆写改掉
     * 也能识别，避免误判为空全 DROP 且难定位。找不到时返回空，规则退化为全
     * DROP（fail-closed）并打日志说明。
     */
    private fun tunInterfaceNames(): List<String> {
        val names =
            runCatching {
                    java.net.NetworkInterface.getNetworkInterfaces().toList()
                        .filter { iface ->
                            runCatching { iface.isUp && !iface.isLoopback }
                                .getOrDefault(false) &&
                                IFACE_NAME_REGEX.matches(iface.name)
                        }
                        .filter { iface ->
                            val addresses =
                                iface.inetAddresses.toList().mapNotNull { address ->
                                    address.hostAddress?.substringBefore('%')
                                }
                            val hasGateway =
                                TUN_GATEWAY4 in addresses || TUN_GATEWAY6 in addresses
                            val pointToPoint =
                                runCatching { iface.isPointToPoint }.getOrDefault(false)
                            val tunLikeName =
                                iface.name == "FlyCat" ||
                                    iface.name.startsWith("tun") ||
                                    iface.name.contains("tun", ignoreCase = true)
                            (hasGateway && (pointToPoint || tunLikeName)) ||
                                (tunLikeName && pointToPoint && addresses.isNotEmpty())
                        }
                        .map { it.name }
                        .distinct()
                }
                .getOrDefault(emptyList())
        if (names.isEmpty()) {
            Timber.w(
                "RootPrivilegedActions no TUN interface identified; " +
                    "isolation chain will DROP all bound traffic (fail-closed)"
            )
        }
        return names
    }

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
                // 删不干净（DROP 仍在）必须报失败，不以 true 把残留规则报成已解除。
                "n=0; while [ \$n -lt 16 ] && $binary -w 3 -C $rule 2>/dev/null; do $binary -w 3 -D $rule || break; n=\$((n+1)); done; " +
                    "! $binary -w 3 -C $rule 2>/dev/null"
            }
        return execShellWithTimeout("uid-block-$binary", SHELL_BATCH_TIMEOUT_MS) {
                Shell.cmd(command).exec()
            }
            ?.isSuccess ?: false
    }

    fun forceStopPackage(packageName: String, userId: Int): Boolean {
        if (!AppBindingStore.isValidPackageName(packageName)) return false
        return execShellWithTimeout("force-stop") {
                Shell.cmd("am force-stop --user $userId $packageName").exec()
            }
            ?.isSuccess ?: false
    }

    /** 后台压制：关掉后台运行与后台唤醒（黑阈式待机压制的 root 等价物）。 */
    fun setBackgroundRestricted(packageName: String, userId: Int, restricted: Boolean): Boolean {
        if (!AppBindingStore.isValidPackageName(packageName)) return false
        val mode = if (restricted) "ignore" else "allow"
        return execShellWithTimeout("appops") {
                Shell.cmd(
                        "cmd appops set --user $userId $packageName RUN_IN_BACKGROUND $mode",
                        "cmd appops set --user $userId $packageName RUN_ANY_IN_BACKGROUND $mode",
                    )
                    .exec()
            }
            ?.isSuccess ?: false
    }
}
