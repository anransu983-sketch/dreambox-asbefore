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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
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

    // TB-E7：读盘移后台；TB-A13：加载中/失败与真空分开，不装 0 个配置。
    var configLoaded by remember { mutableStateOf(false) }
    var mode by remember { mutableStateOf(CloudNotifyStore.Mode.OFF) }
    var botToken by remember { mutableStateOf("") }
    var chatId by remember { mutableStateOf("") }
    var webhookUrl by remember { mutableStateOf("") }
    var notifyNode by remember { mutableStateOf(true) }
    var notifyIsolation by remember { mutableStateOf(true) }
    var notifySubscription by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var profiles by remember { mutableStateOf<List<Profile>>(emptyList()) }
    var profilesLoaded by remember { mutableStateOf(false) }
    var profilesError by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        val saved = withContext(Dispatchers.IO) { CloudNotifyStore.load(context.filesDir) }
        mode = saved.mode
        botToken = saved.botToken
        chatId = saved.chatId
        webhookUrl = saved.webhookUrl
        notifyNode = saved.notifyNode
        notifyIsolation = saved.notifyIsolation
        notifySubscription = saved.notifySubscription
        configLoaded = true
        val result = withContext(Dispatchers.IO) {
            runCatching { profilesRepo.queryAllProfiles() }
        }
        profiles = result.getOrDefault(emptyList())
        profilesError = result.isFailure
        profilesLoaded = true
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

    /**
     * TB-C9/TB-D7：webhook 只许 https；core 的 save() 失败抛错，UI 接住提示并回读
     * 核对一致才报“已保存”，不一致明说失败。返回是否保存成功。
     */
    suspend fun saveConfig(): Boolean {
        if (!configLoaded) {
            message = "配置还没加载完，稍等再保存"
            return false
        }
        val cfg = currentConfig()
        if (cfg.mode == CloudNotifyStore.Mode.WEBHOOK && cfg.webhookUrl.isNotBlank() &&
            !cfg.webhookUrl.startsWith("https://", ignoreCase = true)
        ) {
            message = "Webhook 只允许 https:// 地址（http 会明文发送通知与 URL 内凭据），未保存"
            return false
        }
        // save 写盘失败抛错（core TB-D7）：接住提示，不崩、不假报已保存。
        // 异常 message 可能带路径/凭据片段，只给通用提示不回显。
        val result = withContext(Dispatchers.IO) {
            runCatching {
                CloudNotifyStore.save(context.filesDir, cfg)
                CloudNotifyStore.load(context.filesDir) == cfg
            }
        }
        val ok = result.getOrDefault(false)
        message = when {
            ok -> "已保存"
            result.isFailure -> "保存失败：写盘失败，配置未保存，请重试"
            else -> "保存失败：回读核对不一致，配置可能没写进去"
        }
        return ok
    }

    fun save() {
        scope.launch { saveConfig() }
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
                            // TB-C2（UI 部分）：凭据遮罩，不回显明文。落盘仍明文（core 残留）。
                            TextField(
                                value = botToken,
                                onValueChange = { botToken = it },
                                label = "Bot token（@BotFather 处取，只存本机）",
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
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
                            // Webhook URL 常带凭据，同样遮罩；只许 https（TB-C9）。
                            TextField(
                                value = webhookUrl,
                                onValueChange = { webhookUrl = it },
                                label = "Webhook 地址（仅 https，POST {\"text\": \"...\"}）",
                                singleLine = true,
                                visualTransformation = PasswordVisualTransformation(),
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        ToggleRow("节点失败", notifyNode) { notifyNode = it }
                        ToggleRow("隔离熔断", notifyIsolation) { notifyIsolation = it }
                        ToggleRow("订阅到期/更新失败", notifySubscription) { notifySubscription = it }
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(colors = ButtonDefaults.buttonColorsPrimary(), onClick = { save() }) {
                                Text(text = "保存", color = MiuixTheme.colorScheme.onPrimary)
                            }
                            Button(
                                onClick = {
                                    if (testing) return@Button
                                    // TB-D7：先保存当前编辑再测；测试 Kind 选一个已开启的类别，
                                    // 不再固定 NODE 误报“该类通知已关闭”。
                                    val testKind = when {
                                        notifyNode -> CloudNotifyStore.Kind.NODE
                                        notifyIsolation -> CloudNotifyStore.Kind.ISOLATION
                                        notifySubscription -> CloudNotifyStore.Kind.SUBSCRIPTION
                                        else -> null
                                    }
                                    if (testKind == null) {
                                        message = "三类通知都关着，先打开一类再测试发送"
                                        return@Button
                                    }
                                    testing = true
                                    scope.launch {
                                        if (!saveConfig()) {
                                            testing = false
                                            return@launch
                                        }
                                        message = ""
                                        val err = withContext(Dispatchers.IO) {
                                            CloudNotifyStore.send(
                                                context,
                                                testKind,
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
                        Text(
                            text = when {
                                !profilesLoaded -> "订阅到期（加载中…）"
                                profilesError -> "订阅到期（配置读取失败）"
                                else -> "订阅到期（${profiles.size} 个配置）"
                            },
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        if (!profilesLoaded) {
                            Text(text = "正在读取配置…")
                        } else if (profilesError) {
                            Text(text = "配置读取失败，无法判断订阅是否到期（不是“没有配置”）。")
                        } else if (profiles.isEmpty()) {
                            Text(text = "没有读到配置。")
                        } else {
                            profiles.forEach { p ->
                                Text(text = p.name + " · " + expiryLabel(p.expire))
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(colors = ButtonDefaults.buttonColorsPrimary(), 
                            onClick = {
                                scope.launch {
                                    // TB-A13/TB-D7：读失败不许报“没有到期”；检查前先保存当前编辑。
                                    if (!profilesLoaded || profilesError) {
                                        message = "配置还没读到或读取失败，无法判断订阅是否到期"
                                        return@launch
                                    }
                                    if (!saveConfig()) return@launch
                                    val soon = profiles.filter { p ->
                                        val remain = remainingMillis(p.expire)
                                        remain != null && remain in 0..(3L * 86_400_000L)
                                    }
                                    if (soon.isEmpty()) {
                                        message = "没有 72 小时内到期的订阅"
                                    } else {
                                        var sent = 0
                                        var failed = 0
                                        withContext(Dispatchers.IO) {
                                            soon.forEach { p ->
                                                val err = CloudNotifyStore.send(
                                                    context,
                                                    CloudNotifyStore.Kind.SUBSCRIPTION,
                                                    "订阅将到期",
                                                    "${p.name} ${expiryLabel(p.expire)}",
                                                )
                                                if (err == null) sent++ else failed++
                                            }
                                        }
                                        message = "已推送 $sent 条，失败 $failed 条"
                                    }
                                }
                            },
                        ) {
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

/**
 * expire 可能是秒或毫秒；返回剩余毫秒（负数 = 已过期），无到期时间返回 null。
 * TB-A13：旧 daysLeft 向零截断——过期不到 24 小时显示“还剩 0 天”、剩 3 天
 * 23 小时也算“3 天内”。现在按毫秒判断窗口，展示向上取整/不到 1 天明说。
 */
private fun remainingMillis(expire: Long): Long? {
    if (expire <= 0) return null
    val expireMs = if (expire < 1_000_000_000_000L) expire * 1000L else expire
    return expireMs - System.currentTimeMillis()
}

private fun expiryLabel(expire: Long): String {
    if (expire <= 0) return "无到期时间"
    val remain = remainingMillis(expire) ?: return "到期时间异常"
    val dayMs = 86_400_000L
    return when {
        remain < 0 && -remain < dayMs -> "已过期不到 1 天（${formatDate(expire)}）"
        remain < 0 -> "已过期 ${(-remain + dayMs - 1) / dayMs} 天（${formatDate(expire)}）"
        remain < dayMs -> "还剩不到 1 天（${formatDate(expire)}）"
        else -> "还剩 ${(remain + dayMs - 1) / dayMs} 天（${formatDate(expire)}）"
    }
}

private fun formatDate(expire: Long): String {
    val expireMs = if (expire < 1_000_000_000_000L) expire * 1000L else expire
    return SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date(expireMs))
}
