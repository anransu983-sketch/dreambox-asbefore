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

package com.suanran.dreambox.feature.dashboard.domain

import com.suanran.dreambox.core.contract.ConnectionRepository
import com.suanran.dreambox.core.contract.RuntimeRuleRepository
import com.suanran.dreambox.core.model.RuntimeRule
import kotlinx.coroutines.flow.StateFlow
import timber.log.Timber

/**
 * Encapsulates the rule toggle business logic: debounce, optimistic update,
 * and rollback on failure.
 *
 * HOME-31: queryRules 类调用在核心侧有断代理副作用的风险，dashboard 侧做门控——
 * 代理未运行时绝不查询；开关成功后也不再无条件「校准重查」，一致性靠乐观更新
 * 与失败回滚维护，用户手动刷新时才重新查询。
 */
class RuleToggleUseCase(
    private val runtimeRuleRepository: RuntimeRuleRepository,
    private val connectionRepository: ConnectionRepository,
) {
    companion object {
        const val TOGGLE_DEBOUNCE_MS = 250L
    }

    /** 代理运行状态（来自连接仓库的运行时快照，不触发规则查询）。 */
    val isProxyRunning: StateFlow<Boolean> get() = connectionRepository.isRunning

    /**
     * 仅当代理运行时查询规则；未运行返回 null 且不发出任何查询（HOME-31）。
     * 查询失败抛异常，由调用方区分「查询失败」与「未运行」，不得互相冒充。
     */
    suspend fun queryRulesIfRunning(): List<RuntimeRule>? {
        if (!connectionRepository.isRunning.value) return null
        return runtimeRuleRepository.queryRules()
    }

    /**
     * Apply a debounced toggle to the runtime. 未运行时不发出调用直接失败。
     * [expected] 为拨动时看到的规则身份（type/payload/proxy），仅用于日志与
     * 调用方在发出前做身份核对；核心接口只按 index 寻址，身份竞态的残余风险
     * 需核心侧支持带身份校验的接口才能彻底消除。
     */
    suspend fun applyToggle(
        index: Int,
        desiredEnabled: Boolean,
        expected: RuntimeRule? = null,
    ): ToggleResult {
        if (!connectionRepository.isRunning.value) {
            return ToggleResult.Failed(IllegalStateException("核心未运行，未发送规则开关"))
        }
        val disabled = !desiredEnabled
        return runCatching { runtimeRuleRepository.setRuleDisabled(index, disabled) }
            .fold(
                onSuccess = { ok ->
                    if (ok) {
                        ToggleResult.Success
                    } else {
                        ToggleResult.Failed(IllegalStateException("setRuleDisabled returned false"))
                    }
                },
                onFailure = { error ->
                    Timber.w(
                        error,
                        "Failed to toggle rule index=%s type=%s payload=%s",
                        index,
                        expected?.type,
                        expected?.payload,
                    )
                    ToggleResult.Failed(error)
                },
            )
    }

    /** Filter rules by search query. */
    fun filterRules(rules: List<RuntimeRule>, query: String): List<RuntimeRule> {
        if (query.isBlank()) return rules
        return rules.filter { it.matchesQuery(query) }
    }

    sealed class ToggleResult {
        data object Success : ToggleResult()
        data class Failed(val error: Throwable) : ToggleResult()
    }
}

private fun RuntimeRule.matchesQuery(query: String): Boolean =
    payload.contains(query, ignoreCase = true) ||
        type.contains(query, ignoreCase = true) ||
        proxy.contains(query, ignoreCase = true) ||
        index.toString().contains(query)
