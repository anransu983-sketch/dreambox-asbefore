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

package com.suanran.dreambox.feature.dashboard.presentation.screen

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suanran.dreambox.core.model.RuntimeRule
import com.suanran.dreambox.feature.dashboard.presentation.viewmodel.RulesViewModel
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.card.Card
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.misc.CenteredText
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.component.state.SearchBarPadding
import com.suanran.dreambox.presentation.component.state.SearchPager
import com.suanran.dreambox.presentation.component.state.SearchStatus
import com.suanran.dreambox.presentation.component.state.TopAppBarAnim
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.theme.AppTheme
import com.suanran.dreambox.presentation.util.toast
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.androidx.compose.koinViewModel
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.InputField
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.Search
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun RulesScreen(navigator: Navigator) {
    val density = LocalDensity.current
    val viewModel = koinViewModel<RulesViewModel>()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val filteredRules by viewModel.filteredRules.collectAsStateWithLifecycle()
    val scrollBehavior = MiuixScrollBehavior()
    val spacing = AppTheme.spacing
    val mainListState = rememberLazyListState()
    val context = androidx.compose.ui.platform.LocalContext.current
    val mainLikePadding = rememberStandalonePageMainPadding()

    var searchStatus by remember {
        mutableStateOf(
            SearchStatus(
                label = FlyTxt.Rules.SearchHint,
                searchText = state.searchQuery,
            )
        )
    }
    val dynamicTopPadding by remember {
        derivedStateOf { spacing.space12 * (1f - scrollBehavior.state.collapsedFraction) }
    }
    val listStartPadding = spacing.screenHorizontal
    val listEndPadding = spacing.screenHorizontal
    val currentSearchStatus =
        remember(searchStatus, filteredRules) {
            searchStatus.copy(
                resultStatus =
                    when {
                        searchStatus.searchText.isBlank() -> SearchStatus.ResultStatus.DEFAULT
                        filteredRules.isEmpty() -> SearchStatus.ResultStatus.EMPTY
                        else -> SearchStatus.ResultStatus.SHOW
                    }
            )
        }

    // HOME-31: 查询失败与未运行分开呈现；有旧列表时 toast 提示且保留列表。
    LaunchedEffect(state.error) {
        val error = state.error ?: return@LaunchedEffect
        if (state.rules.isNotEmpty()) {
            context.toast("规则查询失败：$error（显示的是上次结果）")
            viewModel.consumeError()
        }
    }

    LaunchedEffect(state.toggleError) {
        val error = state.toggleError ?: return@LaunchedEffect
        context.toast(FlyTxt.Rules.Message.ToggleFailed.format(error))
        viewModel.consumeToggleError()
    }

    LaunchedEffect(searchStatus.searchText) {
        if (searchStatus.searchText != state.searchQuery) {
            viewModel.setSearchQuery(searchStatus.searchText)
        }
    }

    LaunchedEffect(state.searchQuery) {
        if (searchStatus.searchText != state.searchQuery) {
            searchStatus = searchStatus.copy(searchText = state.searchQuery)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Scaffold(
            topBar = {
                currentSearchStatus.TopAppBarAnim {
                    TopBar(
                        title = FlyTxt.Rules.Title,
                        scrollBehavior = scrollBehavior,
                        navigationIconPadding = 0.dp,
                        navigationIcon = { NavigationBackIcon(navigator = navigator) },
                        actions = {
                            Text(
                                text = "刷新",
                                style = MiuixTheme.textStyles.body1,
                                color = MiuixTheme.colorScheme.primary,
                                modifier = Modifier
                                    .clickable(enabled = !state.isLoading) { // 未运行时 refresh 内部会门控不查询（HOME-31）
                                        viewModel.refreshRules()
                                    }
                                    .padding(horizontal = spacing.space12, vertical = spacing.space8),
                            )
                        },
                        bottomContent = {
                            Box(
                                modifier =
                                    Modifier.alpha(if (currentSearchStatus.isCollapsed()) 1f else 0f)
                                        .onGloballyPositioned { coordinates ->
                                            with(density) {
                                                val collapsedBarOffset = coordinates.positionInWindow().y.toDp()
                                                if (currentSearchStatus.offsetY != collapsedBarOffset) {
                                                    searchStatus = currentSearchStatus.copy(offsetY = collapsedBarOffset)
                                                }
                                            }
                                        }
                                        .then(
                                            if (currentSearchStatus.isCollapsed()) {
                                                Modifier.pointerInput(currentSearchStatus.current) {
                                                    detectTapGestures {
                                                        searchStatus = currentSearchStatus.copy(current = SearchStatus.Status.EXPANDING)
                                                    }
                                                }
                                            } else {
                                                Modifier
                                            }
                                        )
                            ) {
                                RulesCollapsedSearchBar(
                                    label = currentSearchStatus.label,
                                    topPadding = dynamicTopPadding,
                                    startPadding = listStartPadding,
                                    endPadding = listEndPadding,
                                )
                            }
                        },
                    )
                }
            },
        ) { innerPadding ->
            if (currentSearchStatus.shouldCollapse()) {
                when {
                    state.isLoading && state.rules.isEmpty() -> {
                        CenteredText(
                            firstLine = FlyTxt.Rules.Empty.Loading,
                            secondLine = FlyTxt.Rules.Empty.LoadingHint,
                        )
                    }

                    // HOME-31: 查询失败单独呈现，不冒充「核心未运行」。
                    state.error != null && state.rules.isEmpty() -> {
                        CenteredText(
                            firstLine = "规则查询失败",
                            secondLine = state.error ?: "请确认核心状态后点右上角刷新重试",
                        )
                    }

                    !state.isRunning && state.rules.isEmpty() -> {
                        CenteredText(
                            firstLine = FlyTxt.Rules.Empty.NotRunning,
                            secondLine = FlyTxt.Rules.Empty.NotRunningHint,
                        )
                    }

                    state.rules.isEmpty() -> {
                        CenteredText(
                            firstLine = FlyTxt.Rules.Empty.NoRules,
                            secondLine = FlyTxt.Rules.Empty.NoRulesHint,
                        )
                    }

                    else -> {
                        ScreenLazyColumn(
                            scrollBehavior = scrollBehavior,
                            innerPadding = combinePaddingValues(innerPadding, mainLikePadding),
                            lazyListState = mainListState,
                        ) {
                            item(key = "rule_test_card", contentType = "ruleTest") {
                                RuleTestCard(rules = state.rules)
                            }
                            items(items = filteredRules, key = { it.index }, contentType = { "rule" }) { rule ->
                                RuleCard(
                                    rule = rule,
                                    enabled = !rule.disabled,
                                    toggling = rule.index in state.togglingIndexes,
                                    onEnabledChange = { enabled ->
                                        viewModel.setRuleEnabled(rule.index, enabled)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        currentSearchStatus.SearchPager(
            onSearchStatusChange = { searchStatus = it },
            padding =
                SearchBarPadding(
                    top = dynamicTopPadding,
                    start = listStartPadding,
                    end = listEndPadding,
                ),
            emptyResult = {
                CenteredText(
                    firstLine = FlyTxt.Rules.Empty.NoResults,
                    secondLine = currentSearchStatus.searchText,
                )
            },
        ) {
            val searchListState = rememberLazyListState()
            val listBottomPadding =
                maxOf(
                    mainLikePadding.calculateBottomPadding(),
                    WindowInsets.ime.asPaddingValues().calculateBottomPadding(),
                )
            androidx.compose.foundation.lazy.LazyColumn(
                state = searchListState,
                modifier = Modifier.fillMaxSize(),
                contentPadding =
                    PaddingValues(
                        top = spacing.space6,
                        bottom = listBottomPadding,
                    ),
            ) {
                items(items = filteredRules, key = { it.index }, contentType = { "rule" }) { rule ->
                    RuleCard(
                        rule = rule,
                        enabled = !rule.disabled,
                        toggling = rule.index in state.togglingIndexes,
                        onEnabledChange = { enabled -> viewModel.setRuleEnabled(rule.index, enabled) },
                    )
                }
            }
        }
    }
}

@Composable
private fun RulesCollapsedSearchBar(
    label: String,
    topPadding: androidx.compose.ui.unit.Dp,
    startPadding: androidx.compose.ui.unit.Dp,
    endPadding: androidx.compose.ui.unit.Dp,
) {
    InputField(
        query = "",
        onQueryChange = {},
        label = label,
        leadingIcon = {
            Icon(
                imageVector = MiuixIcons.Basic.Search,
                contentDescription = FlyTxt.Component.Editor.Action.Search,
                modifier =
                    Modifier.size(AppTheme.sizes.searchIconTouchTarget)
                        .padding(start = AppTheme.spacing.space16, end = AppTheme.spacing.space8),
                tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        },
        modifier =
            Modifier.fillMaxWidth()
                .padding(start = startPadding, end = endPadding)
                .padding(top = topPadding, bottom = AppTheme.sizes.searchBarBottomPadding),
        onSearch = {},
        enabled = false,
        expanded = false,
        onExpandedChange = {},
    )
}

@Composable
private fun RuleCard(
    rule: RuntimeRule,
    enabled: Boolean,
    toggling: Boolean,
    onEnabledChange: (Boolean) -> Unit,
) {
    val spacing = AppTheme.spacing
    val totalCount = rule.hitCount + rule.missCount
    val hitRate =
        if (totalCount > 0L) {
            String.format(Locale.getDefault(), "%.1f%%", rule.hitCount * 100.0 / totalCount)
        } else {
            "-"
        }

    Card(modifier = Modifier.padding(vertical = spacing.space4)) {
        Column(
            modifier =
                Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space12)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spacing.space12),
            ) {
                Text(
                    text = rule.payload.ifBlank { "#${rule.index}" },
                    modifier = Modifier.weight(1f),
                    style = MiuixTheme.textStyles.body1,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                // HOME-32: 防抖/应用期间保持可拨，用户能立刻拨回；透明度表示尚未落地。
                Box(modifier = Modifier.alpha(if (toggling) 0.55f else 1f)) {
                    Switch(
                        checked = enabled,
                        onCheckedChange = onEnabledChange,
                    )
                }
            }
            Spacer(modifier = Modifier.size(spacing.space4))
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spacing.space12),
            ) {
                Text(
                    text = "${rule.type.ifBlank { "-" }}  ·  ${rule.proxy.ifBlank { "-" }}",
                    modifier = Modifier.weight(1f),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = FlyTxt.Rules.Label.HitRate.format(hitRate),
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                )
            }
        }
    }
}


// ── 规则测试（Surge 式）：离线按顺序算某个域名/IP 会命中哪条规则 ──────────────

@Composable
private fun RuleTestCard(rules: List<RuntimeRule>) {
    val spacing = AppTheme.spacing
    val scope = rememberCoroutineScope()
    var input by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<String?>(null) }
    var testing by remember { mutableStateOf(false) }
    var testJob by remember { mutableStateOf<Job?>(null) }
    // HOME-34: 输入或规则变化后旧结论立即失效，不挂着误导。
    LaunchedEffect(rules) {
        testJob?.cancel()
        testing = false
        result = null
    }
    Card(modifier = Modifier.padding(vertical = spacing.space4)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space12),
        ) {
            Text(
                text = "规则测试",
                style = MiuixTheme.textStyles.body1,
                color = MiuixTheme.colorScheme.onSurface,
            )
            Text(
                text = "输入域名或 IP，按当前生效规则从上到下离线估算。依赖端口/进程/入站/规则集等上下文的规则无法离线判定，会明确标注，实际以核心为准。",
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(top = spacing.space2),
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = spacing.space10),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spacing.space10),
            ) {
                top.yukonga.miuix.kmp.basic.TextField(
                    value = input,
                    onValueChange = {
                        input = it
                        // HOME-34: 输入一变旧结论失效，并取消在跑的测试。
                        result = null
                        testJob?.cancel()
                        testing = false
                    },
                    label = "如 example.com 或 1.2.3.4",
                    singleLine = true,
                    modifier = Modifier.weight(1f),
                )
                top.yukonga.miuix.kmp.basic.Button(
                    enabled = !testing,
                    onClick = {
                        val snapshotInput = input
                        val snapshotRules = rules
                        testing = true
                        result = null
                        testJob = scope.launch {
                            // HOME-35: 正则/IP 解析在后台线程跑并设超时，不冻界面。
                            // 注：病态正则的阻塞无法被协程取消打断，超时只放弃结果。
                            val evaluated = withTimeoutOrNull(2_000) {
                                withContext(Dispatchers.Default) {
                                    evaluateRuleTest(snapshotInput, snapshotRules)
                                }
                            }
                            result = evaluated ?: "规则测试超时（可能有过复杂的 DOMAIN-REGEX），无法离线判定。"
                            testing = false
                        }
                    },
                ) {
                    Text(text = if (testing) "测试中…" else "测试", color = MiuixTheme.colorScheme.onPrimary)
                }
            }
            result?.let {
                Text(
                    text = it,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(top = spacing.space10),
                )
            }
        }
    }
}

/**
 * 离线判定：true=命中，false=确定不命中，null=离线无法判定（需核心）。
 * HOME-34: 只有能凭域名/IP 字面量确定的类型才给 true/false；其余一律 null，
 * 不再默认 false 把 MATCH 误报为命中。
 */
private fun evaluateRuleTest(rawInput: String, rules: List<RuntimeRule>): String {
    val host = normalizeTestTarget(rawInput)
    if (host.isBlank()) return "先输入一个域名或 IP。"
    if (host.length > 253) return "输入过长，无法判定。"
    if (rules.isEmpty()) return "当前没有生效中的规则（核心未运行或配置无规则）。"
    val ipBytes = parseIpLiteral(host)
    val isIp = ipBytes != null
    if (!isIp && host.all { it.isDigit() || it == '.' }) {
        return "「$host」不是合法的 IPv4 地址，无法判定。"
    }
    var deferredNote: String? = null
    for (rule in rules.sortedBy { it.index }) {
        if (rule.disabled) continue
        val type = rule.type.uppercase()
        val payload = rule.payload.trim().lowercase()
        val hit: Boolean? = when (type) {
            "DOMAIN" -> if (!isIp) host == payload else false
            "DOMAIN-SUFFIX" -> if (!isIp) (host == payload || host.endsWith(".$payload")) else false
            "DOMAIN-KEYWORD" -> if (!isIp) payload.isNotBlank() && host.contains(payload) else false
            "DOMAIN-WILDCARD" -> if (!isIp) wildcardMatch(payload, host) else false
            "DOMAIN-REGEX" -> when {
                isIp -> false
                // 过长正则离线不跑，标注需核心判定（HOME-35）。
                rule.payload.trim().length > 512 -> null
                else -> runCatching {
                    Regex(rule.payload.trim(), RegexOption.IGNORE_CASE).containsMatchIn(host)
                }.getOrNull() // 正则非法 -> null，不冒充不命中
            }
            // 输入域名时 IP 规则要等解析后才能判；输入 IP 时可离线算 CIDR。
            "IP-CIDR", "IP-CIDR6" -> if (ipBytes != null) cidrContains(rule.payload.trim(), ipBytes) else null
            "MATCH" -> true
            // GEOIP/GEOSITE/RULE-SET/AND/OR/NOT/SUB-RULE 以及 PROCESS-NAME、
            // DST-PORT、SRC-IP-CIDR、NETWORK、IN-TYPE、UID 等依赖上下文的类型，
            // 全部需核心判定（HOME-34）。
            else -> null
        }
        when {
            hit == true -> {
                val base = "离线命中第 ${rule.index + 1} 条：${rule.type} ${rule.payload} → ${rule.proxy.ifBlank { "-" }}"
                return if (deferredNote != null) {
                    "$base（注意：$deferredNote，实际可能先被它截走）"
                } else {
                    base
                }
            }
            hit == null && deferredNote == null -> {
                deferredNote = "它前面的第 ${rule.index + 1} 条 ${rule.type} 需核心判定（依赖解析/规则集/端口/进程等上下文）"
            }
        }
    }
    return if (deferredNote != null) {
        "没有离线命中的规则；但$deferredNote，实际可能先被它截走。"
    } else {
        "没有命中任何规则——检查一下配置末尾的 MATCH 兜底，或这个目标走了默认直连。"
    }
}

private fun normalizeTestTarget(raw: String): String {
    var v = raw.trim().lowercase()
    if (v.isBlank()) return ""
    v = v.substringAfter("://", v)
    v = v.substringBefore("/").substringBefore("?").substringBefore("#")
    // 去端口（域名:443 / [ipv6]:443）
    if (v.startsWith("[")) {
        v = v.substringBefore("]").removePrefix("[")
    } else if (v.count { it == ':' } == 1) {
        v = v.substringBefore(":")
    }
    return v.trimEnd('.')
}

private fun wildcardMatch(pattern: String, host: String): Boolean? {
    if (pattern.length > 512) return null
    val regex = StringBuilder("^")
    for (c in pattern) {
        when (c) {
            '*' -> regex.append(".*")
            '?' -> regex.append(".")
            else -> regex.append(java.util.regex.Pattern.quote(c.toString()))
        }
    }
    regex.append("$")
    return runCatching { Regex(regex.toString()).matches(host) }.getOrNull()
}

/** CIDR 是否包含目标 IP；payload 非法返回 null（无法判定），不冒充不命中。 */
private fun cidrContains(cidr: String, target: ByteArray): Boolean? {
    val parts = cidr.split("/")
    if (parts.size > 2) return null
    val network = parseIpLiteral(parts[0].trim()) ?: return null
    if (network.size != target.size) return false
    val maxPrefix = network.size * 8
    val prefix = if (parts.size == 2) {
        parts[1].trim().toIntOrNull()?.takeIf { it in 0..maxPrefix } ?: return null
    } else {
        maxPrefix
    }
    val fullBytes = prefix / 8
    val restBits = prefix % 8
    for (i in 0 until fullBytes) {
        if (network[i] != target[i]) return false
    }
    if (restBits > 0) {
        val mask = (0xFF shl (8 - restBits)) and 0xFF
        if ((network[fullBytes].toInt() and mask) != (target[fullBytes].toInt() and mask)) {
            return false
        }
    }
    return true
}

/**
 * HOME-35: 只解析 IP 字面量，绝不走 DNS（不用 InetAddress.getByName，
 * 非法输入不会触发域名解析）。支持 IPv4 与 IPv6（含 :: 压缩与内嵌 IPv4）。
 */
private fun parseIpLiteral(text: String): ByteArray? {
    val value = text.trim()
    if (value.isEmpty()) return null
    return if (value.contains(':')) parseIpv6Literal(value) else parseIpv4Literal(value)
}

private fun parseIpv4Literal(text: String): ByteArray? {
    val parts = text.split(".")
    if (parts.size != 4) return null
    val bytes = ByteArray(4)
    for ((i, part) in parts.withIndex()) {
        if (part.isEmpty() || part.length > 3 || !part.all { it.isDigit() }) return null
        // 拒绝前导零（010 这类在不同解析器里可能被当八进制）。
        if (part.length > 1 && part.startsWith("0")) return null
        val octet = part.toInt()
        if (octet > 255) return null
        bytes[i] = octet.toByte()
    }
    return bytes
}

private fun parseIpv6Literal(text: String): ByteArray? {
    // zone id（fe80::1%wlan0）离线不处理。
    if (text.contains('%')) return null
    val halves = text.split("::")
    if (halves.size > 2) return null

    fun parseGroups(part: String): List<Int>? {
        if (part.isEmpty()) return emptyList()
        val groups = mutableListOf<Int>()
        val tokens = part.split(":")
        for ((i, token) in tokens.withIndex()) {
            if (token.contains('.')) {
                // 内嵌 IPv4 只能出现在末尾，占两组。
                if (i != tokens.lastIndex) return null
                val v4 = parseIpv4Literal(token) ?: return null
                groups += ((v4[0].toInt() and 0xFF) shl 8) or (v4[1].toInt() and 0xFF)
                groups += ((v4[2].toInt() and 0xFF) shl 8) or (v4[3].toInt() and 0xFF)
            } else {
                if (token.isEmpty() || token.length > 4) return null
                val group = token.toIntOrNull(16) ?: return null
                groups += group
            }
        }
        return groups
    }

    val head = parseGroups(halves[0]) ?: return null
    val tail = if (halves.size == 2) parseGroups(halves[1]) ?: return null else emptyList()
    val groups = if (halves.size == 2) {
        val missing = 8 - head.size - tail.size
        if (missing < 1) return null
        head + List(missing) { 0 } + tail
    } else {
        if (head.size != 8) return null
        head
    }
    val bytes = ByteArray(16)
    for ((i, group) in groups.withIndex()) {
        bytes[i * 2] = (group shr 8).toByte()
        bytes[i * 2 + 1] = group.toByte()
    }
    return bytes
}
