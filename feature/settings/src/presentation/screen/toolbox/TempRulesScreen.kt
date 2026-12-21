package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suanran.dreambox.core.contract.NetworkSettingsControllerContract
import com.suanran.dreambox.core.util.TempRule
import com.suanran.dreambox.core.util.TempRuleAction
import com.suanran.dreambox.core.util.TempRuleKind
import com.suanran.dreambox.core.util.TempRuleStore
import com.suanran.dreambox.core.util.ToolboxEvents
import com.suanran.dreambox.presentation.component.dialog.AppDialog
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.misc.BocchiCard
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.theme.AppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 临时规则（1.251，真实现）：排查「这个站走错路了」时，不改配置、不加覆写，
 * 临时把某域名/IP/应用指到直连、代理（Proxy 组）或拒绝。
 *
 * 生效：规则存 temp-rules.json，TempRuleOverride 在下次代理启动/重载时把
 * 规则置顶编译进配置；增删后本页调 requestRestartIfRunning()，运行中即
 * 重载，未运行则下次启动生效。过期自动失效，应用重启自动清空。
 */
@Composable
fun TempRulesScreen(navigator: Navigator) {
    val scrollBehavior = MiuixScrollBehavior()
    val spacing = AppTheme.spacing
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val controller: NetworkSettingsControllerContract = koinInject()

    var target by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(TempRuleKind.DOMAIN) }
    var action by remember { mutableStateOf(TempRuleAction.DIRECT) }
    var expiryMinutes by remember { mutableStateOf(60) }
    var rules by remember { mutableStateOf<List<TempRule>>(emptyList()) }
    var message by remember { mutableStateOf("") }
    // TB-A17：剩余时间定时刷新；TB-B4：增删先确认（会请求重载、可能断连）。
    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }
    var pendingAdd by remember { mutableStateOf<TempRule?>(null) }
    var pendingDelete by remember { mutableStateOf<TempRule?>(null) }

    fun refresh() {
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                TempRuleStore.prune(context.filesDir)
                TempRuleStore.load(context.filesDir)
            }
            rules = loaded
        }
    }

    LaunchedEffect(Unit) { refresh() }

    // TB-A17：每 15 秒推进时钟，过期规则立刻从列表消失并 prune 落盘。
    LaunchedEffect(Unit) {
        while (true) {
            delay(15_000L)
            nowMillis = System.currentTimeMillis()
            if (rules.any { it.isExpired(nowMillis) }) refresh()
        }
    }

    fun doAdd(rule: TempRule) {
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                TempRuleStore.add(context.filesDir, rule)
                // TB-C5（UI 部分）：事件详情不再写目标域名/IP。
                ToolboxEvents.record(
                    context, "rule", "加临时规则",
                    "${kindLabel(rule.kind)} → ${actionLabel(rule)}，${expiryMinutes}分钟后失效",
                )
                TempRuleStore.load(context.filesDir).any { it.id == rule.id }
            }
            target = ""
            // TB-B4：不宣称已生效/已重载——未运行时下次启动才生效，是否编译进
            // 运行配置本页无法核对；只核对已落盘。
            message = if (saved) {
                "已保存并已请求重载：代理运行中现有连接可能断开，未运行时下次启动生效；是否已编译进运行配置无法在此核对"
            } else {
                "保存后回读不到这条规则，可能没写进去"
            }
            controller.requestRestartIfRunning()
            refresh()
        }
    }

    fun doDelete(rule: TempRule) {
        scope.launch {
            val gone = withContext(Dispatchers.IO) {
                TempRuleStore.remove(context.filesDir, rule.id)
                ToolboxEvents.record(context, "rule", "删临时规则", kindLabel(rule.kind))
                TempRuleStore.load(context.filesDir).none { it.id == rule.id }
            }
            message = if (gone) {
                "已删除并已请求重载：代理运行中现有连接可能断开，未运行时下次启动生效"
            } else {
                "删除后回读仍在，可能没删掉"
            }
            controller.requestRestartIfRunning()
            refresh()
        }
    }

    Scaffold(
        topBar = {
            TopBar(
                title = "临时规则",
                scrollBehavior = scrollBehavior,
                navigationIcon = { NavigationBackIcon(navigator = navigator) },
            )
        },
    ) { innerPadding ->
        val mainLikePadding = rememberStandalonePageMainPadding()
        ScreenLazyColumn(
            scrollBehavior = scrollBehavior,
            innerPadding = combinePaddingValues(innerPadding, mainLikePadding),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Text(
                    text = "增删会请求代理重载，运行中现有连接可能断开；代理未运行时下次启动才生效。过期自动失效，应用重启自动清空。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            item {
                BocchiCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                        TextField(
                            value = target,
                            onValueChange = { target = it },
                            label = when (kind) {
                                TempRuleKind.DOMAIN -> "域名，如 example.com"
                                TempRuleKind.IP -> "IP 或 CIDR，如 1.2.3.4 或 10.0.0.0/8"
                                TempRuleKind.APP -> "应用包名，如 com.example.app"
                            },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TempRuleKind.entries.forEach { k ->
                                ChoiceChip(
                                    label = when (k) {
                                        TempRuleKind.DOMAIN -> "域名"
                                        TempRuleKind.IP -> "IP"
                                        TempRuleKind.APP -> "应用"
                                    },
                                    selected = kind == k,
                                    onClick = { kind = k },
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            // NODE 是吞吐测速选节点时程序加的，手动添加不露出这一档
                            TempRuleAction.entries.filter { it != TempRuleAction.NODE }.forEach { a ->
                                ChoiceChip(
                                    label = when (a) {
                                        TempRuleAction.DIRECT -> "直连"
                                        TempRuleAction.PROXY -> "代理"
                                        TempRuleAction.REJECT -> "拒绝"
                                        TempRuleAction.NODE -> "节点"
                                    },
                                    selected = action == a,
                                    onClick = { action = a },
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(15, 60, 360, 1440).forEach { minutes ->
                                ChoiceChip(
                                    label = if (minutes >= 60) "${minutes / 60}小时" else "${minutes}分钟",
                                    selected = expiryMinutes == minutes,
                                    onClick = { expiryMinutes = minutes },
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                        Box(
                            modifier = Modifier.fillMaxWidth()
                                .height(46.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(MiuixTheme.colorScheme.primary)
                                .clickable {
                                    val input = target.trim()
                                    if (!TempRuleStore.isValidTarget(input, kind)) {
                                        message = "目标格式不对，按上面提示重填"
                                        return@clickable
                                    }
                                    pendingAdd = TempRule(
                                        target = input,
                                        kind = kind,
                                        action = action,
                                        expiresAtMillis = System.currentTimeMillis() + expiryMinutes * 60_000L,
                                    )
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "添加临时规则",
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color.White,
                            )
                        }
                        if (message.isNotBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                text = message,
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            }
            val visibleRules = rules.filter { !it.isExpired(nowMillis) }
            if (visibleRules.isEmpty()) {
                item {
                    Text(
                        text = "暂无生效中的临时规则。",
                        style = MiuixTheme.textStyles.body1,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
            items(visibleRules.size) { index ->
                val rule = visibleRules[index]
                val remaining = rule.remainingMillis(nowMillis)
                val remainText = when {
                    remaining >= 3_600_000L -> "剩约 ${remaining / 3_600_000L} 小时"
                    remaining >= 60_000L -> "剩约 ${remaining / 60_000L} 分钟"
                    else -> "剩不到 1 分钟"
                }
                BocchiCard {
                    Row(
                        modifier = Modifier.fillMaxWidth()
                            .padding(horizontal = spacing.space16, vertical = spacing.space14),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = rule.target,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = MiuixTheme.colorScheme.onSurface,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "${kindLabel(rule.kind)} → ${actionLabel(rule)} · $remainText",
                                fontSize = 11.sp,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                            )
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "删除",
                            fontSize = 13.sp,
                            color = Color(0xFFE5484D),
                            modifier = Modifier.clickable { pendingDelete = rule },
                        )
                    }
                }
            }
        }

        // TB-B4：重启前确认，明示断连。
        AppDialog(
            show = pendingAdd != null,
            title = "添加并请求重载？",
            onDismissRequest = { pendingAdd = null },
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "添加后会请求代理重载，运行中现有连接可能断开；代理未运行时下次启动才生效。",
                    style = MiuixTheme.textStyles.body1,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    colors = ButtonDefaults.buttonColorsPrimary(),
                    onClick = {
                        val rule = pendingAdd
                        pendingAdd = null
                        if (rule != null) doAdd(rule)
                    },
                ) {
                    Text(text = "添加", color = MiuixTheme.colorScheme.onPrimary)
                }
            }
        }
        AppDialog(
            show = pendingDelete != null,
            title = "删除并请求重载？",
            onDismissRequest = { pendingDelete = null },
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "删除后会请求代理重载，运行中现有连接可能断开；代理未运行时下次启动才生效。",
                    style = MiuixTheme.textStyles.body1,
                    color = MiuixTheme.colorScheme.onSurface,
                )
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    colors = ButtonDefaults.buttonColorsPrimary(),
                    onClick = {
                        val rule = pendingDelete
                        pendingDelete = null
                        if (rule != null) doDelete(rule)
                    },
                ) {
                    Text(text = "删除", color = MiuixTheme.colorScheme.onPrimary)
                }
            }
        }
    }
}

private fun kindLabel(kind: TempRuleKind): String = when (kind) {
    TempRuleKind.DOMAIN -> "域名"
    TempRuleKind.IP -> "IP"
    TempRuleKind.APP -> "应用"
}

private fun actionLabel(rule: TempRule): String = when (rule.action) {
    TempRuleAction.DIRECT -> "直连"
    TempRuleAction.PROXY -> "代理"
    TempRuleAction.REJECT -> "拒绝"
    TempRuleAction.NODE -> "节点 ${rule.targetName}"
}

@Composable
private fun ChoiceChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val primary = MiuixTheme.colorScheme.primary
    val shape = RoundedCornerShape(999.dp)
    Box(
        modifier = Modifier
            .clip(shape)
            .background(if (selected) primary else Color.Transparent)
            .then(if (selected) Modifier else Modifier.border(1.dp, primary.copy(alpha = 0.55f), shape))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            color = if (selected) Color.White else primary,
        )
    }
}
