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

package com.suanran.dreambox.feature.dashboard.presentation.viewmodel

import androidx.lifecycle.viewModelScope
import com.suanran.dreambox.core.model.RuntimeRule
import com.suanran.dreambox.feature.dashboard.domain.RuleToggleUseCase
import com.suanran.dreambox.presentation.viewmodel.BaseViewModel
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

data class RulesUiState(
    val rules: List<RuntimeRule> = emptyList(),
    val isLoading: Boolean = true,
    val isRunning: Boolean = false,
    val error: String? = null,
    val toggleError: String? = null,
    val togglingIndexes: Set<Int> = emptySet(),
    val searchQuery: String = "",
)

class RulesViewModel(
    private val ruleToggle: RuleToggleUseCase,
) : BaseViewModel<RulesUiState>(RulesUiState()) {

    private val toggleMutex = Mutex()
    private val toggleStateLock = Any()
    private val toggleJobs = mutableMapOf<Int, Job>()
    // HOME-32: pending 保存每个 index 的最新期望状态，original 保存最后一次
    // 已确认（核心侧）状态。执行期间再拨只更新 pending，循环会接着应用最新值，
    // 不会把 original 覆盖成乐观值，失败回滚始终有据可依。
    private val pendingEnabledByIndex = mutableMapOf<Int, Boolean>()
    private val originalRuleByIndex = mutableMapOf<Int, RuntimeRule>()
    private var refreshJob: Job? = null
    // HOME-33: 刷新代次，旧查询结果不得覆盖新快照。
    private val refreshGeneration = AtomicInteger(0)

    val state: StateFlow<RulesUiState> get() = uiState

    val filteredRules: StateFlow<List<RuntimeRule>> = state
        .map { current -> ruleToggle.filterRules(current.rules, current.searchQuery) }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.WhileSubscribed(5_000),
            initialValue = emptyList(),
        )

    init {
        // HOME-31: 不无条件 queryRules。只跟随运行状态：未运行不查、显示未运行；
        // 转为运行时才查一次。开关成功后不再校准重查。
        viewModelScope.launch {
            ruleToggle.isProxyRunning.distinctUntilChanged().collect { running ->
                if (running) {
                    refresh()
                } else {
                    refreshGeneration.incrementAndGet()
                    refreshJob?.cancel()
                    synchronized(toggleStateLock) {
                        toggleJobs.values.forEach { it.cancel() }
                        toggleJobs.clear()
                        pendingEnabledByIndex.clear()
                        originalRuleByIndex.clear()
                    }
                    updateState {
                        it.copy(
                            isLoading = false,
                            isRunning = false,
                            rules = emptyList(),
                            error = null,
                            togglingIndexes = emptySet(),
                        )
                    }
                }
            }
        }
    }

    fun setSearchQuery(query: String) {
        updateState { it.copy(searchQuery = query) }
    }

    fun refresh() {
        val generation = refreshGeneration.incrementAndGet()
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch(Dispatchers.IO) {
            if (!ruleToggle.isProxyRunning.value) {
                // HOME-31: 未运行不查询，直接呈现未运行状态。
                updateState {
                    it.copy(isLoading = false, isRunning = false, rules = emptyList(), error = null)
                }
                return@launch
            }
            updateState { it.copy(isLoading = true, error = null) }
            try {
                val rules = ruleToggle.queryRulesIfRunning()
                if (generation != refreshGeneration.get()) return@launch
                if (rules == null) {
                    // 查询前代理刚停止：按未运行呈现，不误报查询失败。
                    updateState {
                        it.copy(isLoading = false, isRunning = false, rules = emptyList(), error = null)
                    }
                    return@launch
                }
                val droppedIndexes = mutableSetOf<Int>()
                val merged = synchronized(toggleStateLock) {
                    rules.map { rule ->
                        val desired = pendingEnabledByIndex[rule.index]
                        val original = originalRuleByIndex[rule.index]
                        when {
                            desired == null || original == null -> rule
                            // HOME-33: 同 index 已是另一条规则，待应用的拨动作废，
                            // 不能把开关打到新规则上。
                            !sameIdentity(rule, original) -> {
                                pendingEnabledByIndex.remove(rule.index)
                                originalRuleByIndex.remove(rule.index)
                                droppedIndexes += rule.index
                                rule
                            }
                            // 刷新不得冲掉尚未落地的乐观开关状态（HOME-32/33）。
                            else -> rule.copy(disabled = !desired)
                        }
                    }
                }
                updateState {
                    it.copy(
                        isLoading = false,
                        isRunning = true,
                        rules = merged,
                        error = null,
                        togglingIndexes = it.togglingIndexes - droppedIndexes,
                        toggleError = if (droppedIndexes.isEmpty()) {
                            it.toggleError
                        } else {
                            "规则列表已变化，未应用的开关已取消，请确认后重试"
                        },
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation != refreshGeneration.get()) return@launch
                Timber.w(e, "Failed to query runtime rules")
                // HOME-31: 查询失败不等于核心未运行。保留已有列表与真实运行状态，
                // 只报查询错误，避免误报「核心未运行」并清空列表。
                updateState {
                    it.copy(
                        isLoading = false,
                        isRunning = ruleToggle.isProxyRunning.value,
                        error = e.message ?: e.javaClass.simpleName,
                    )
                }
            }
        }
    }

    fun setRuleEnabled(index: Int, enabled: Boolean) {
        if (!currentState.isRunning) return
        val currentRule = state.value.rules.firstOrNull { it.index == index } ?: return

        var jobToStart: Job? = null
        synchronized(toggleStateLock) {
            if (!pendingEnabledByIndex.containsKey(index)) {
                // 首次拨动时 currentRule 是已确认状态；后续拨动不覆盖 original。
                originalRuleByIndex[index] = currentRule
            }
            pendingEnabledByIndex[index] = enabled
            if (toggleJobs[index]?.isActive != true) {
                var job: Job? = null
                job = viewModelScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    try {
                        applyToggleLoop(index)
                    } finally {
                        synchronized(toggleStateLock) {
                            if (toggleJobs[index] === job) toggleJobs.remove(index)
                        }
                    }
                }
                toggleJobs[index] = job
                jobToStart = job
            }
        }

        // Optimistic local update so UI responds immediately. 开关在防抖/应用期间
        // 保持可拨（见 RulesScreen），再次拨动只更新 pending（HOME-32）。
        updateState { current ->
            current.copy(
                rules = current.rules.map {
                    if (it.index == index) it.copy(disabled = !enabled) else it
                },
                togglingIndexes = current.togglingIndexes + index,
                toggleError = null,
            )
        }
        jobToStart?.start()
    }

    private suspend fun applyToggleLoop(index: Int) {
        delay(RuleToggleUseCase.TOGGLE_DEBOUNCE_MS)
        while (true) {
            val (desiredEnabled, original) = synchronized(toggleStateLock) {
                pendingEnabledByIndex[index] to originalRuleByIndex[index]
            }
            if (desiredEnabled == null) {
                updateState { it.copy(togglingIndexes = it.togglingIndexes - index) }
                return
            }
            if (original != null && desiredEnabled == !original.disabled) {
                // 防抖内拨回已确认状态：无需调用核心（HOME-32）。
                val finished = synchronized(toggleStateLock) {
                    if (pendingEnabledByIndex[index] == desiredEnabled) {
                        pendingEnabledByIndex.remove(index)
                        originalRuleByIndex.remove(index)
                        true
                    } else {
                        false
                    }
                }
                if (finished) {
                    updateState { it.copy(togglingIndexes = it.togglingIndexes - index) }
                    return
                }
                continue
            }

            // HOME-33: 发出前核对 index 处仍是拨动时那条规则（type/payload/proxy）。
            val currentRule = currentState.rules.firstOrNull { it.index == index }
            if (original == null || currentRule == null || !sameIdentity(currentRule, original)) {
                synchronized(toggleStateLock) {
                    if (pendingEnabledByIndex[index] == desiredEnabled) {
                        pendingEnabledByIndex.remove(index)
                    }
                    originalRuleByIndex.remove(index)
                }
                updateState {
                    it.copy(
                        togglingIndexes = it.togglingIndexes - index,
                        toggleError = "规则已变化，未发送开关，请刷新后重试",
                    )
                }
                return
            }

            val result = toggleMutex.withLock {
                // 等锁期间又被拨动：跳过旧值，直接应用最新期望（HOME-32）。
                val latest = synchronized(toggleStateLock) { pendingEnabledByIndex[index] }
                if (latest != desiredEnabled) {
                    null
                } else {
                    ruleToggle.applyToggle(index, desiredEnabled, expected = original)
                }
            } ?: continue

            when (result) {
                is RuleToggleUseCase.ToggleResult.Success -> {
                    val finished = synchronized(toggleStateLock) {
                        when (pendingEnabledByIndex[index]) {
                            null, desiredEnabled -> {
                                pendingEnabledByIndex.remove(index)
                                originalRuleByIndex.remove(index)
                                true
                            }
                            else -> {
                                // 执行期间又拨了：已确认状态推进到刚应用的值，
                                // 下一轮应用最新期望，失败时回滚到这里（HOME-32）。
                                originalRuleByIndex[index] =
                                    original.copy(disabled = !desiredEnabled)
                                false
                            }
                        }
                    }
                    if (finished) {
                        // HOME-31: 成功后不再校准重查 queryRules。
                        updateState {
                            it.copy(togglingIndexes = it.togglingIndexes - index, toggleError = null)
                        }
                        return
                    }
                }
                is RuleToggleUseCase.ToggleResult.Failed -> {
                    val (finished, rollbackTo) = synchronized(toggleStateLock) {
                        when (pendingEnabledByIndex[index]) {
                            null, desiredEnabled -> {
                                pendingEnabledByIndex.remove(index)
                                true to originalRuleByIndex.remove(index)
                            }
                            // 还有更新的期望待应用：保留 original（最后已确认状态），
                            // 继续应用最新值，不先回滚再拨（HOME-32）。
                            else -> false to null
                        }
                    }
                    if (finished) {
                        rollbackRule(index, rollbackTo, result.error)
                        return
                    }
                    Timber.w(result.error, "Rule toggle failed, newer desired state pending index=%s", index)
                    updateState {
                        it.copy(toggleError = result.error.message ?: result.error.javaClass.simpleName)
                    }
                }
            }
        }
    }

    private fun rollbackRule(index: Int, originalRule: RuntimeRule?, error: Throwable) {
        Timber.w(error, "Failed to toggle rule index=%s", index)
        updateState { current ->
            current.copy(
                rules = current.rules.map { rule ->
                    // 只回滚开关位、保留最新命中计数；身份已变的规则不覆盖（HOME-33）。
                    if (rule.index == index && originalRule != null && sameIdentity(rule, originalRule)) {
                        rule.copy(disabled = originalRule.disabled)
                    } else {
                        rule
                    }
                },
                togglingIndexes = current.togglingIndexes - index,
                toggleError = error.message ?: error.javaClass.simpleName,
            )
        }
    }

    fun consumeToggleError() {
        updateState { it.copy(toggleError = null) }
    }

    fun consumeError() {
        updateState { it.copy(error = null) }
    }

    fun refreshRules() {
        refresh()
    }

    override fun onCleared() {
        refreshGeneration.incrementAndGet()
        refreshJob?.cancel()
        synchronized(toggleStateLock) {
            toggleJobs.values.forEach { it.cancel() }
            toggleJobs.clear()
            pendingEnabledByIndex.clear()
            originalRuleByIndex.clear()
        }
        super.onCleared()
    }

    private fun sameIdentity(a: RuntimeRule, b: RuntimeRule): Boolean =
        a.type == b.type && a.payload == b.payload && a.proxy == b.proxy
}
