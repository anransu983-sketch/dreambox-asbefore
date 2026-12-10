package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.core.util.CloudNotifyStore
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.misc.BocchiCard
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.theme.AppTheme
import com.suanran.dreambox.runtime.api.contract.ProfileRepositoryContract
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 云通知（工具箱第 9 项）。
 * 节点切失败、隔离熔断、订阅更新失败/将到期，按这里的配置推到 Telegram
 * Bot 或通用 Webhook。Bot token 只存本机，不进日志。订阅到期按配置里的
 * expire 算：更新订阅成功后 3 天内到期自动推一次；本页也能手动检查并推送。
 */
@Composable
fun CloudNotifyScreen(navigator: Navigator) {
    val scrollBehavior = MiuixScrollBehavior()
    val spacing = AppTheme.spacing
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val profilesRepo: ProfileRepositoryContract = koinInject()

    val saved = remember { CloudNotifyStore.load(context.filesDir) }
    var mode by remember { mutableStateOf(saved.mode) }
    var botToken by remember { mutableStateOf(saved.botToken) }
    var chatId by remember { mutableStateOf(saved.chatId) }
    var webhookUrl by remember { mutableStateOf(saved.webhookUrl) }
    var notifyNode by remember { mutableStateOf(saved.notifyNode) }
    var notifyIsolation by remember { mutableStateOf(saved.notifyIsolation) }
    var notifySubscription by remember { mutableStateOf(saved.notifySubscription) }
    var message by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var profiles by remember { mutableStateOf<List<Profile>>(emptyList()) }

    LaunchedEffect(Unit) {
        profiles = withContext(Dispatchers.IO) {
            runCatching { profilesRepo.queryAllProfiles() }.getOrDefault(emptyList())
        }
    }

    fun currentConfig() = CloudNotifyStore.Config(
        mode = mode,
        botToken = botToken.trim(),
        chatId = chatId.trim(),
        webhookUrl = webhookUrl.trim(),
        notifyNode = notifyNode,
        notifyIsolation = notifyIsolation,
        notifySubscription = notifySubscription,
    )

    fun save() {
        CloudNotifyStore.save(context.filesDir, currentConfig())
        message = "已保存"
    }

    Scaffold(
        topBar = {
            TopBar(
                title = "云通知",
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
                    text = "切节点失败、隔离熔断、订阅更新失败或 3 天内到期时，按这里推到你的 TG 机器人或 Webhook。通知失败不影响主流程。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            item {
                BocchiCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                        Text(text = "通道")
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            CloudNotifyStore.Mode.entries.forEach { m ->
                                ToolboxChip(
                                    label = when (m) {
                                        CloudNotifyStore.Mode.OFF -> "关闭"
                                        CloudNotifyStore.Mode.TELEGRAM -> "Telegram Bot"
                                        CloudNotifyStore.Mode.WEBHOOK -> "Webhook"
                                    },
                                    selected = mode == m,
                                    onClick = { mode = m },
                                )
                            }
                        }
                        if (mode == CloudNotifyStore.Mode.TELEGRAM) {
                            Spacer(modifier = Modifier.height(10.dp))
                            TextField(
                                value = botToken,
                                onValueChange = { botToken = it },
                                label = "Bot token（@BotFather 处取，只存本机）",
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            TextField(
                                value = chatId,
                                onValueChange = { chatId = it },
                                label = "chat id（收通知的聊天/群组 id）",
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        if (mode == CloudNotifyStore.Mode.WEBHOOK) {
                            Spacer(modifier = Modifier.height(10.dp))
                            TextField(
                                value = webhookUrl,
                                onValueChange = { webhookUrl = it },
                                label = "Webhook 地址（POST {\"text\": \"...\"}）",
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        ToggleRow("节点失败", notifyNode) { notifyNode = it }
                        ToggleRow("隔离熔断", notifyIsolation) { notifyIsolation = it }
                        ToggleRow("订阅到期/更新失败", notifySubscription) { notifySubscription = it }
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { save() }, colors = ButtonDefaults.buttonColorsPrimary()) {
                                Text(text = "保存", color = MiuixTheme.colorScheme.onPrimary)
                            }
                            Button(
                                onClick = {
                                    if (testing) return@Button
                                    save()
                                    testing = true
                                    message = ""
                                    scope.launch {
                                        val err = withContext(Dispatchers.IO) {
                                            CloudNotifyStore.send(
                                                context,
                                                CloudNotifyStore.Kind.NODE,
                                                "测试通知",
                                                "梦盒云通知通道正常。",
                                            )
                                        }
                                        message = err ?: "测试通知已发出，去 TG/接收端看一眼"
                                        testing = false
                                    }
                                },
                            ) {
                                Text(text = if (testing) "发送中…" else "测试发送", color = MiuixTheme.colorScheme.onSurface)
                            }
                        }
                        if (message.isNotBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(text = message)
                        }
                    }
                }
            }
            item {
                BocchiCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                        Text(text = "订阅到期（${profiles.size} 个配置）")
                        Spacer(modifier = Modifier.height(8.dp))
                        if (profiles.isEmpty()) {
                            Text(text = "没有读到配置。")
                        } else {
                            profiles.forEach { p ->
                                val days = daysLeft(p.expire)
                                Text(
                                    text = p.name + when {
                                        p.expire <= 0 -> " · 无到期时间"
                                        days == null -> " · 到期时间异常"
                                        days < 0 -> " · 已过期 ${-days} 天"
                                        else -> " · 还剩 $days 天（${formatDate(p.expire)}）"
                                    },
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            onClick = {
                                scope.launch {
                                    val soon = profiles.filter { p ->
                                        val d = daysLeft(p.expire)
                                        d != null && d in 0..3
                                    }
                                    if (soon.isEmpty()) {
                                        message = "没有 3 天内到期的订阅"
                                    } else {
                                        var sent = 0
                                        var failed = 0
                                        withContext(Dispatchers.IO) {
                                            soon.forEach { p ->
                                                val err = CloudNotifyStore.send(
                                                    context,
                                                    CloudNotifyStore.Kind.SUBSCRIPTION,
                                                    "订阅将到期",
                                                    "${p.name} 还剩 ${daysLeft(p.expire)} 天",
                                                )
                                                if (err == null) sent++ else failed++
                                            }
                                        }
                                        message = "已推送 $sent 条，失败 $failed 条"
                                    }
                                }
                            },
                        , colors = ButtonDefaults.buttonColorsPrimary()) {
                            Text(text = "检查并推送将到期订阅", color = MiuixTheme.colorScheme.onPrimary)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) {
        Text(text = label, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** expire 可能是秒或毫秒，统一算剩余天数；无到期时间返回 null。 */
private fun daysLeft(expire: Long): Long? {
    if (expire <= 0) return null
    val expireMs = if (expire < 1_000_000_000_000L) expire * 1000L else expire
    return (expireMs - System.currentTimeMillis()) / 86_400_000L
}

private fun formatDate(expire: Long): String {
    val expireMs = if (expire < 1_000_000_000_000L) expire * 1000L else expire
    return SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(expireMs))
}
