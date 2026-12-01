package com.suanran.dreambox.core.model

import kotlinx.serialization.Serializable

/**
 * 双卡自动切配置规则（1.220 借鉴 BoxProxy 的 SIM 状态切换）：当默认数据卡切到
 * [subscriptionId] 时，把激活配置切到 [profileUuid] 并确保代理运行。
 * subscriptionId 是系统分配的订阅号，换卡后会变，规则按号匹配、失效不删。
 */
@Serializable
data class SimAutomationRule(
    val subscriptionId: Int,
    val profileUuid: String? = null,
)
