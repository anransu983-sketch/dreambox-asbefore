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

package com.suanran.dreambox.runtime.service.shizuku

import android.os.IBinder
import android.util.Log

/**
 * 通过隐藏的连接性 API 添加或删除指定 uid 的 OEM 拒绝防火墙规则；调用方传入在其自身进程中获取的连接性 binder。
 * `dev.flycat.loader.ShizukuUserService` (:pack) 保留自己的副本：它必须位于 loader DEX 中。
 */
internal object OemDenyFirewall {
    private const val TAG = "FlyCatFirewall"
    /** `FirewallChain.OEM_DENY`，HyperOS 用于其自有拒绝列表的链。 */
    private const val CHAIN_OEM_DENY = 9

    /**
     * `ConnectivityManager.FIREWALL_RULE_DEFAULT`：写回默认值即移除该 UID 的
     * 规则（旧代码误名 RULE_ALLOW，语义其实是移除；此处正名并读回校验）。
     */
    private const val RULE_DEFAULT = 0
    private const val RULE_DENY = 2

    /**
     * D-08：下发后必须读回校验——setFirewallChainEnabled/setUidFirewallRule
     * 不抛错不等于规则生效（链号 9 为 OEM 写死值，机型差异下可能静默无效）。
     * 读回不一致重试一次；仍不一致或无法读回一律返回 false（fail-closed），
     * 调用方据此回落其它层/保留兜底，绝不假报成功。
     */
    fun setPackageDenied(connectivity: IBinder, uid: Int, denied: Boolean): Boolean =
        runCatching {
            val manager =
                Class.forName("android.net.IConnectivityManager\$Stub")
                    .getMethod("asInterface", IBinder::class.java)
                    .invoke(null, connectivity)
                    ?: error("connectivity service binder is not available")
            val expected = if (denied) RULE_DENY else RULE_DEFAULT
            repeat(2) {
                manager.javaClass
                    .getMethod(
                        "setFirewallChainEnabled",
                        Int::class.javaPrimitiveType,
                        Boolean::class.javaPrimitiveType,
                    )
                    .invoke(manager, CHAIN_OEM_DENY, true)
                manager.javaClass
                    .getMethod(
                        "setUidFirewallRule",
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                    )
                    .invoke(manager, CHAIN_OEM_DENY, uid, expected)
                val actual = readUidFirewallRule(manager, uid)
                if (actual == expected) return@runCatching true
                Log.w(
                    TAG,
                    "OEM deny read-back mismatch uid=$uid expected=$expected actual=$actual",
                )
            }
            false
        }
            .onFailure { error ->
                Log.e(TAG, "Failed to update the OEM deny rule of uid $uid", error)
            }
            .getOrDefault(false)

    /** 读回当前规则；API 不存在或调用失败返回 null（上层按未校验=失败处理）。 */
    private fun readUidFirewallRule(manager: Any, uid: Int): Int? =
        runCatching {
                manager.javaClass
                    .getMethod(
                        "getUidFirewallRule",
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                    )
                    .invoke(manager, CHAIN_OEM_DENY, uid) as? Int
            }
            .onFailure { error ->
                Log.w(TAG, "getUidFirewallRule unavailable, cannot verify OEM deny rule", error)
            }
            .getOrNull()
}
