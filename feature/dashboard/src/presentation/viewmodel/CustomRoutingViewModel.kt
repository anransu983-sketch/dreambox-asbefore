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

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suanran.dreambox.core.contract.OverrideApplier
import com.suanran.dreambox.core.contract.OverrideConfigRepository
import com.suanran.dreambox.core.model.override.OverrideInternalConstants
import com.suanran.dreambox.core.util.YamlCodec
import com.suanran.dreambox.feature.dashboard.presentation.util.OverridePresetTemplateSelection
import com.suanran.dreambox.feature.dashboard.presentation.util.analyzePresetTemplateContent
import com.suanran.dreambox.feature.dashboard.presentation.util.buildPresetTemplateYaml
import com.suanran.dreambox.feature.dashboard.presentation.util.defaultOverridePresetTemplateSelection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

class CustomRoutingViewModel(
    private val overrideConfigRepository: OverrideConfigRepository,
    private val activeProfileOverrideApplier: OverrideApplier,
) : ViewModel() {
    private val presetSelectionState = MutableStateFlow(defaultOverridePresetTemplateSelection())
    val presetSelection: StateFlow<OverridePresetTemplateSelection> =
        presetSelectionState.asStateFlow()

    private val customRoutingContentState = MutableStateFlow("")
    val customRoutingContent: StateFlow<String> = customRoutingContentState.asStateFlow()

    private val templateRoundTripSafeState = MutableStateFlow(false)
    val templateRoundTripSafe: StateFlow<Boolean> = templateRoundTripSafeState.asStateFlow()

    // HOME-36: 加载完成前界面不可拨开关/开编辑器，避免拿空内容保存覆盖已有 YAML；
    // 加载失败单独呈现，不装作空配置。
    private val isLoadingState = MutableStateFlow(true)
    val isLoading: StateFlow<Boolean> = isLoadingState.asStateFlow()

    private val loadErrorState = MutableStateFlow<String?>(null)
    val loadError: StateFlow<String?> = loadErrorState.asStateFlow()

    init {
        reload()
    }

    fun reload() {
        isLoadingState.value = true
        loadErrorState.value = null
        viewModelScope.launch(Dispatchers.Default) {
            try {
                // HOME-38: 进页面只读加载，不再 ensureDefaultContent——看一眼页面
                // 不应生成默认 YAML、补元数据而把覆写激活进配置链。无内容时呈现
                // 默认预设供编辑，用户显式保存才落盘。
                val content = overrideConfigRepository.loadCustomRoutingContent()
                applyContentState(content)
                isLoadingState.value = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.e(e, "Failed to load custom routing content")
                loadErrorState.value = e.message ?: e.javaClass.simpleName
                isLoadingState.value = false
            }
        }
    }

    suspend fun savePresetSelection(
        updatedPresetSelection: OverridePresetTemplateSelection
    ): Result<Unit> = runCatching {
        checkLoaded()
        check(templateRoundTripSafeState.value) {
            "Preset changes cannot overwrite manually edited custom routing YAML"
        }
        val generatedYaml = withContext(Dispatchers.Default) {
            buildPresetTemplateYaml(updatedPresetSelection)
        }
        persistAndApply(generatedYaml)
    }

    suspend fun saveCustomRoutingYaml(content: String): Result<Unit> = runCatching {
        checkLoaded()
        // HOME-37: 清空 YAML 保存 = 关闭自定义路由（落盘空内容会删除该覆写），
        // 不再偷偷装上默认预设重新应用。
        if (content.isBlank()) {
            persistAndApply("")
            return@runCatching
        }
        withContext(Dispatchers.Default) { validateCustomRoutingYaml(content) }
        persistAndApply(content)
    }

    private fun checkLoaded() {
        check(!isLoadingState.value) { "自定义路由仍在加载，请稍候再保存" }
        check(loadErrorState.value == null) { "自定义路由加载失败，未保存以免覆盖已有内容" }
    }

    /**
     * HOME-37: 落盘后重应用；重应用失败/返回 false 时回滚到保存前内容并再次
     * 重应用，坏配置不留在磁盘上等下次启动爆。回滚也失败时在异常里明说。
     */
    private suspend fun persistAndApply(newContent: String) {
        val previousContent = overrideConfigRepository.loadCustomRoutingContent().orEmpty()
        try {
            overrideConfigRepository.saveCustomRoutingContent(newContent)
            val applied = activeProfileOverrideApplier.reapplyActiveProfileIfUsingOverride(
                OverrideInternalConstants.CUSTOM_ROUTING_OVERRIDE_ID
            )
            check(applied) { "自定义路由已保存但重应用到当前配置失败" }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val rollbackError = runCatching {
                overrideConfigRepository.saveCustomRoutingContent(previousContent)
                activeProfileOverrideApplier.reapplyActiveProfileIfUsingOverride(
                    OverrideInternalConstants.CUSTOM_ROUTING_OVERRIDE_ID
                )
            }.exceptionOrNull()
            if (rollbackError != null) {
                Timber.e(rollbackError, "Failed to roll back custom routing content")
                throw IllegalStateException(
                    "保存失败且回滚失败，自定义路由内容可能不一致：${e.message}",
                    e,
                )
            }
            throw IllegalStateException("保存失败，已回滚到保存前内容：${e.message}", e)
        }
        applyContentState(newContent)
    }

    private fun applyContentState(content: String?) {
        val analysis = analyzePresetTemplateContent(content)
        customRoutingContentState.value = content.orEmpty()
        presetSelectionState.value = analysis.selection
        templateRoundTripSafeState.value = analysis.matchesTemplateExactly
    }
}

/**
 * HOME-37: 手动 YAML 的结构语义校验（语法之外）。只拒绝无歧义的错误：
 * 根非 map、rules 非字符串列表/字段为空、proxy-groups 缺 name/type 或重名、
 * 组引用自己、rule-providers 结构错误。规则目标组可能定义在基础配置里
 * （覆写是片段），故不因「片段内未定义」拒绝；真正的生效校验靠重应用
 * 失败回滚（见 persistAndApply）。
 */
private fun validateCustomRoutingYaml(content: String) {
    YamlCodec.validate(content)
    val document = YamlCodec.loadMap(content)

    (document["rules"] as? List<*>)?.let { rules ->
        rules.forEachIndexed { i, rule ->
            val line = rule as? String
                ?: throw IllegalArgumentException("rules 第 ${i + 1} 条不是字符串")
            val fields = line.split(",").map { it.trim() }
            require(fields.size >= 2 && fields.all { it.isNotEmpty() }) {
                "rules 第 ${i + 1} 条格式错误：$line"
            }
            if (fields[0].equals("MATCH", ignoreCase = true)) {
                require(fields.size == 2) { "MATCH 规则只能是 MATCH,<目标组>：$line" }
                require(i == rules.lastIndex) { "MATCH 兜底规则必须放在 rules 最后一条" }
            }
        }
    } ?: run {
        require(document["rules"] == null) { "rules 必须是列表" }
    }

    (document["proxy-groups"] as? List<*>)?.let { groups ->
        val names = mutableSetOf<String>()
        groups.forEachIndexed { i, entry ->
            val group = (entry as? Map<*, *>)
                ?: throw IllegalArgumentException("proxy-groups 第 ${i + 1} 项不是 map")
            val name = group["name"]?.toString()?.takeIf { it.isNotBlank() }
                ?: throw IllegalArgumentException("proxy-groups 第 ${i + 1} 项缺少 name")
            require(names.add(name)) { "proxy-groups 组名重复：$name" }
            require(!group["type"]?.toString().isNullOrBlank()) {
                "proxy-groups 组 $name 缺少 type"
            }
            val proxies = group["proxies"] as? List<*>
            require(proxies == null || proxies.none { it?.toString() == name }) {
                "proxy-groups 组 $name 不能引用自己"
            }
        }
    } ?: run {
        require(document["proxy-groups"] == null) { "proxy-groups 必须是列表" }
    }

    (document["rule-providers"] as? Map<*, *>)?.let { providers ->
        providers.forEach { (key, value) ->
            val provider = value as? Map<*, *>
                ?: throw IllegalArgumentException("rule-providers.$key 不是 map")
            val type = provider["type"]?.toString()
            require(!type.isNullOrBlank()) { "rule-providers.$key 缺少 type" }
            if (type == "http") {
                require(!provider["url"]?.toString().isNullOrBlank()) {
                    "rule-providers.$key（http）缺少 url"
                }
            }
        }
    } ?: run {
        require(document["rule-providers"] == null) { "rule-providers 必须是 map" }
    }
}
