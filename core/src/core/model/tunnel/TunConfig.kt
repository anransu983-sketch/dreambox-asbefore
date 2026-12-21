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

package com.suanran.dreambox.core.model.tunnel

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Geometry for the root native-TUN run mode: the core opens its own kernel device from these. */
@Serializable
data class TunConfig(
    val ifName: String = "FlyCat",
    val mtu: Int = 9000,
    val stack: String = "gvisor",
    val inet4Address: List<String> = listOf("172.19.0.1/30"),
    val inet6Address: List<String> = listOf("fdfe:dcba:9876::1/126"),
    val dnsHijack: List<String> = listOf("any:53", "tcp://any:53"),
    val autoRoute: Boolean = true,
    // strict-route adds FR_ACT_UNREACHABLE fallback rules that can black-hole traffic; off by default.
    val strictRoute: Boolean = false,
    // auto-redirect programs the iptables TCP redirect that carries app egress, so on by default.
    val autoRedirect: Boolean = true,
    val includeUid: List<Int> = emptyList(),
    val excludeUid: List<Int> = emptyList(),
    // Exclude system uids (0–9999, incl. the root core's own uid 0) or the core's egress loops back into the tun it created and no traffic passes. Grammar is mihomo's "start:end" (colon, NOT a hyphen).
    val excludeUidRange: List<String> = listOf("0:9999"),
    // Empty = cover every Android user. overrideDocument() emits the empty list
    // explicitly (C-10) so a subscription's include-android-user cannot linger;
    // whether mihomo/liboverride treat [] exactly like an absent key is a
    // merge-semantics item to verify on device.
    // A non-empty list is a hard allowlist and excludes every other user via ExcludeUID.
    val includeAndroidUser: List<Int> = emptyList(),
    val routeAddress: List<String> = emptyList(),
    val routeExcludeAddress: List<String> = emptyList(),
    val dnsMode: TunDnsMode = TunDnsMode.RedirHost,
    val fakeIpRange: String? = "198.18.0.1/16",
    val fakeIpRange6: String? = "fc00::/18",
    val allowIpv6: Boolean = true,
    val debugLogPath: String? = null,
) {
    /**
     * 生成侧规范化（C-10 审计指出本类此前无任何校验）：只做不改变用户
     * 意图的修正——空白/重复/负 uid 清理、mtu 钳到合法区间、fake-ip
     * 模式下缺失的地址池回填默认值、关 IPv6 时清掉 inet6 地址。
     * 不抛异常：构造点（RootTunConfigFactory/SessionRuntimeSpecFactory）
     * 没有兜底 catch，init 里 require 失败会把设置错误变成启动崩溃；
     * 无法自动修正的值（如未知 stack、格式错误的 CIDR）原样保留，
     * 让 mihomo 给出明确报错而不是静默改义。
     */
    fun normalized(): TunConfig =
        copy(
            ifName = ifName.trim().ifBlank { DEFAULT_IF_NAME },
            mtu = mtu.coerceIn(MIN_MTU, MAX_MTU),
            stack = stack.trim().lowercase().ifBlank { DEFAULT_STACK },
            inet4Address = inet4Address.cleanedStrings()
                .ifEmpty { listOf(DEFAULT_INET4_ADDRESS) },
            inet6Address = if (allowIpv6) inet6Address.cleanedStrings() else emptyList(),
            dnsHijack = dnsHijack.cleanedStrings(),
            includeUid = includeUid.cleanedUids(),
            excludeUid = excludeUid.cleanedUids(),
            excludeUidRange = excludeUidRange.cleanedStrings(),
            includeAndroidUser = includeAndroidUser.cleanedUids(),
            routeAddress = routeAddress.cleanedStrings(),
            routeExcludeAddress = routeExcludeAddress.cleanedStrings(),
            fakeIpRange =
                if (dnsMode == TunDnsMode.FakeIp) {
                    fakeIpRange?.trim()?.takeIf { it.isNotEmpty() } ?: DEFAULT_FAKE_IP_RANGE
                } else {
                    fakeIpRange?.trim()?.takeIf { it.isNotEmpty() }
                },
            fakeIpRange6 =
                if (dnsMode == TunDnsMode.FakeIp && allowIpv6) {
                    fakeIpRange6?.trim()?.takeIf { it.isNotEmpty() }
                        ?: DEFAULT_FAKE_IP_RANGE6
                } else {
                    fakeIpRange6?.trim()?.takeIf { it.isNotEmpty() }
                },
            debugLogPath = debugLogPath?.trim()?.takeIf { it.isNotEmpty() },
        )

    /**
     * 生成 tun/dns 覆写文档（C-10）。
     *
     * 旧生成侧（runtime TunOverride）只在列表非空/allowIpv6 时才发对应键：
     * 用户清空 includeUid/excludeUid/routeAddress 或关 IPv6 后，键整键不发，
     * 按字段合并时订阅自带的 include-uid/exclude-uid/route-address/
     * inet6-address 残留生效，「改了设置没生效」。这里所有受控键恒发：
     * 空列表发 `[]`、false 发 `false`、不适用的 fake-ip 池发 `null`，
     * 明确表达「清掉订阅残留」而不是「没意见」。
     *
     * 刻意不发的键：dns.nameserver / fake-ip-filter / default-nameserver。
     * 发了会冲掉订阅精心调过的解析配置；不发则靠编译器回填（TunOverride
     * 注释口径：部分 dns 块会抑制编译器 fake-ip 注入并回填 nameserver）。
     * fake-ip 模式且订阅无 fake-ip-filter 时局域网域名可能被 fake-ip
     * 劫持，这一残余风险靠编译器回填是否带默认 filter 决定，待真机核。
     *
     * runtime 的 TunOverride.buildYaml 已改走本方法
     * （`YamlCodec.dumpMap(config.overrideDocument())`）。
     * 合并语义已对 Rust 编译器核实（patch/document.rs +
     * schema/behavior.rs）：列表键与 schema 外键整键替换（`[]` 清残留）、
     * 标量键替换（`false`/`null` 亦然）；normalize 不剥 null，
     * `fake-ip-range: null` 原样进 mihomo。剩余待真机验证的是 mihomo
     * 侧对 null 池与 include-android-user: [] 的接受口径。
     */
    fun overrideDocument(): Map<String, Any?> {
        val config = normalized()
        val fakeIp = config.dnsMode == TunDnsMode.FakeIp
        val tun =
            linkedMapOf<String, Any?>(
                "enable" to true,
                "device" to config.ifName,
                "stack" to config.stack,
                "mtu" to config.mtu,
                "auto-route" to config.autoRoute,
                "strict-route" to config.strictRoute,
                "auto-redirect" to config.autoRedirect,
                // Tun mode replaces the VpnService's per-socket protect with
                // auto-detect-interface: the core follows the real default
                // route so its own egress never loops into the tun.
                "auto-detect-interface" to true,
                "dns-hijack" to config.dnsHijack,
                "inet4-address" to config.inet4Address,
                // allowIpv6=false 时 normalized 已清空，这里恒发 [] 清残留。
                "inet6-address" to config.inet6Address,
                "include-android-user" to config.includeAndroidUser,
                "include-uid" to config.includeUid,
                "exclude-uid" to config.excludeUid,
                "exclude-uid-range" to config.excludeUidRange,
                "route-address" to config.routeAddress,
                "route-exclude-address" to config.routeExcludeAddress,
            )
        val dns =
            linkedMapOf<String, Any?>(
                "enable" to true,
                "enhanced-mode" to if (fakeIp) "fake-ip" else "redir-host",
                // 关 IPv6 必须显式发 false，否则订阅 dns.ipv6: true 残留。
                "ipv6" to config.allowIpv6,
                // redir-host / 关 IPv6 时发 null 清掉订阅残留的 fake-ip 池，
                // 而不是整键不发让它继续生效。
                "fake-ip-range" to if (fakeIp) config.fakeIpRange else null,
                "fake-ip-range6" to
                    if (fakeIp && config.allowIpv6) config.fakeIpRange6 else null,
            )
        return linkedMapOf("tun" to tun, "dns" to dns)
    }

    private fun List<String>.cleanedStrings(): List<String> =
        map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    private fun List<Int>.cleanedUids(): List<Int> =
        filter { it >= 0 }.distinct().sorted()

    companion object {
        const val DEFAULT_IF_NAME = "FlyCat"
        const val DEFAULT_STACK = "gvisor"
        const val DEFAULT_INET4_ADDRESS = "172.19.0.1/30"
        const val DEFAULT_FAKE_IP_RANGE = "198.18.0.1/16"
        const val DEFAULT_FAKE_IP_RANGE6 = "fc00::/18"
        const val MIN_MTU = 576
        const val MAX_MTU = 65535
    }
}

@Serializable
enum class TunDnsMode {
    @SerialName("redir-host") RedirHost,
    @SerialName("fake-ip") FakeIp,
}
