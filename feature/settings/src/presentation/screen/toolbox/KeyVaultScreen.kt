package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.PersistableBundle
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import com.suanran.dreambox.core.util.KeyVaultStore
import com.suanran.dreambox.core.util.ToolboxPrefs
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.layout.rememberStandalonePageMainPadding
import com.suanran.dreambox.presentation.component.misc.BocchiCard
import com.suanran.dreambox.presentation.component.navigation.NavigationBackIcon
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.navigation.Navigator
import com.suanran.dreambox.presentation.theme.AppTheme
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 密钥库 + 指纹锁（工具箱第 7 项）。
 * 密钥库：订阅令牌、SSH 密钥、节点凭据集中存本机，值用 AndroidKeyStore 的
 * AES/GCM 密钥加密后才落盘；列表只显示名字和种类，点“复制”才解密一次进剪贴板。
 * 指纹锁：开关在下面；开启后下次进梦盒先过生物识别。设备无可用生物识别时
 * 锁不生效（防把自己锁在外面），本页会明说。
 */
@Composable
fun KeyVaultScreen(navigator: Navigator) {
    val scrollBehavior = MiuixScrollBehavior()
    val spacing = AppTheme.spacing
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableStateOf(0) }
    var name by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(KeyVaultStore.Kind.SUBSCRIPTION) }
    var message by remember { mutableStateOf("") }
    var lockOn by remember { mutableStateOf(ToolboxPrefs.isFingerprintLockEnabled(context)) }

    // TB-E7：列表读盘移后台；加载中与真空分开。
    var entries by remember { mutableStateOf<List<KeyVaultStore.Entry>>(emptyList()) }
    var entriesLoaded by remember { mutableStateOf(false) }
    LaunchedEffect(tick) {
        // 损坏/保存失败不崩：读失败与真空分开，损坏时明说且不覆盖原文件。
        val loaded = withContext(Dispatchers.IO) {
            runCatching {
                KeyVaultStore.listMeta(context.filesDir) to
                    KeyVaultStore.hasCorruptPayload(context.filesDir)
            }
        }
        entries = loaded.getOrNull()?.first ?: emptyList()
        if (loaded.isFailure || loaded.getOrNull()?.second == true) {
            message = "密钥库文件已损坏（原文件已备份），列表可能不完整；新增/删除会被拒绝以免覆盖丢失"
        }
        entriesLoaded = true
    }
    val bioStatus = remember {
        when (
            BiometricManager.from(context).canAuthenticate(
                BiometricManager.Authenticators.BIOMETRIC_STRONG,
            )
        ) {
            BiometricManager.BIOMETRIC_SUCCESS -> "本机生物识别可用"
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> "本机未录入指纹/面容：锁暂时不生效，先去系统设置里录入"
            BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE -> "本机无生物识别硬件：锁不生效"
            else -> "本机生物识别当前不可用：锁暂时不生效"
        }
    }

    fun refresh() { tick++ }

    /**
     * TB-C1（UI 部分）：复制/删除/关指纹锁前二次验证（复用 MainActivity 同款
     * BiometricPrompt）。密钥本身未与生物识别绑定是 core 残留；本机无可用
     * 生物识别时无法验证，只能放行并在 message 明说，不假装验过。
     */
    fun authenticate(title: String, onSuccess: () -> Unit) {
        val activity = context as? FragmentActivity
        val canAuth = BiometricManager.from(context).canAuthenticate(
            BiometricManager.Authenticators.BIOMETRIC_STRONG,
        )
        if (activity == null || canAuth != BiometricManager.BIOMETRIC_SUCCESS) {
            message = "本机无可用生物识别，本次未做二次验证"
            onSuccess()
            return
        }
        val prompt = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onSuccess()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    message = "验证未通过，已取消操作"
                }

                override fun onAuthenticationFailed() {
                    message = "未识别，再试一次"
                }
            },
        )
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder()
                .setTitle(title)
                .setSubtitle("验证指纹后继续")
                .setNegativeButtonText("取消")
                .build(),
        )
    }

    Scaffold(
        topBar = {
            TopBar(
                title = "密钥库 + 指纹锁",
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
                    text = "密钥只存本机、加密落盘，不进日志、不进备份。复制时才解密一次。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                )
            }
            item {
                BocchiCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                        Text(text = "指纹锁")
                        Spacer(modifier = Modifier.height(6.dp))
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(text = "进梦盒先验指纹", modifier = Modifier.weight(1f))
                            Switch(
                                checked = lockOn,
                                onCheckedChange = { want ->
                                    if (want) {
                                        ToolboxPrefs.setFingerprintLockEnabled(context, true)
                                        lockOn = true
                                        message = "指纹锁已开：下次进梦盒先验证"
                                    } else {
                                        // TB-C1：关锁需二次验证，防前台会话被他人关掉。
                                        authenticate("关闭指纹锁") {
                                            ToolboxPrefs.setFingerprintLockEnabled(context, false)
                                            lockOn = false
                                            message = "指纹锁已关"
                                        }
                                    }
                                },
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(text = bioStatus)
                    }
                }
            }
            item {
                BocchiCard {
                    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                        Text(text = "新增密钥")
                        Spacer(modifier = Modifier.height(8.dp))
                        TextField(
                            value = name,
                            onValueChange = { name = it },
                            label = "名字，如 香港9929订阅令牌",
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        // TB-C4：密钥输入遮罩，不在屏幕上留明文。
                        TextField(
                            value = secret,
                            onValueChange = { secret = it },
                            label = "密钥内容（保存后即加密，不再明文显示）",
                            singleLine = false,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            KeyVaultStore.Kind.entries.forEach { k ->
                                ToolboxChip(
                                    label = k.label,
                                    selected = kind == k,
                                    onClick = { kind = k },
                                )
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(colors = ButtonDefaults.buttonColorsPrimary(), 
                            onClick = {
                                if (name.isBlank() || secret.isBlank()) {
                                    message = "名字和密钥内容都要填"
                                    return@Button
                                }
                                scope.launch {
                                    // add 在文件损坏/写盘失败时抛错：接住提示，
                                    // 保留输入不清空，不假报已保存、不崩。
                                    val result = withContext(Dispatchers.IO) {
                                        runCatching {
                                            KeyVaultStore.add(context.filesDir, name.trim(), kind, secret)
                                        }
                                    }
                                    if (result.isFailure) {
                                        message = "保存失败：密钥库文件可能已损坏或写盘失败，未保存（输入已保留）"
                                        refresh()
                                        return@launch
                                    }
                                    name = ""
                                    secret = ""
                                    message = "已加密保存"
                                    refresh()
                                }
                            },
                        ) {
                            Text(text = "加密保存", color = MiuixTheme.colorScheme.onPrimary)
                        }
                        if (message.isNotBlank()) {
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(text = message)
                        }
                    }
                }
            }
            if (entries.isEmpty()) {
                item {
                    BocchiCard {
                        Text(
                            text = if (entriesLoaded) "密钥库是空的。" else "正在读取密钥库…",
                            modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14),
                        )
                    }
                }
            }
            entries.forEach { entry ->
                item {
                    BocchiCard {
                        Column(modifier = Modifier.fillMaxWidth().padding(horizontal = spacing.space16, vertical = spacing.space14)) {
                            Text(text = "${entry.name} · ${entry.kind.label}")
                            Text(
                                text = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                                    .format(Date(entry.createdAtMillis)),
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(
                                    onClick = {
                                        authenticate("复制密钥") {
                                            scope.launch {
                                                val plain = withContext(Dispatchers.IO) {
                                                    KeyVaultStore.reveal(context.filesDir, entry.id)
                                                }
                                                if (plain == null) {
                                                    message = "解不开了：密钥可能已丢（清数据/换机后失效）"
                                                } else {
                                                    copySensitive(context, plain)
                                                    message = "已复制 ${entry.name}，60 秒后自动清除剪贴板（若未被覆盖）"
                                                    // TB-C4：到时若剪贴板仍是这份密钥就清掉。
                                                    scope.launch {
                                                        delay(60_000L)
                                                        clearClipboardIfMatches(context, plain)
                                                    }
                                                }
                                            }
                                        }
                                    },
                                ) {
                                    Text(text = "复制", color = MiuixTheme.colorScheme.onSurface)
                                }
                                Button(
                                    onClick = {
                                        authenticate("删除密钥") {
                                            scope.launch {
                                                val result = withContext(Dispatchers.IO) {
                                                    runCatching {
                                                        KeyVaultStore.remove(context.filesDir, entry.id)
                                                    }
                                                }
                                                message = if (result.isSuccess) {
                                                    "已删除 ${entry.name}"
                                                } else {
                                                    "删除失败：密钥库文件可能已损坏或写盘失败，未删除"
                                                }
                                                refresh()
                                            }
                                        }
                                    },
                                ) {
                                    Text(text = "删除", color = MiuixTheme.colorScheme.onSurface)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** TB-C4：敏感剪贴板标记（Android 13+ 不在剪贴板预览里露出内容）。 */
private fun copySensitive(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val clip = ClipData.newPlainText("dreambox-secret", text)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescriptionExtraIsSensitive, true)
        }
    }
    clipboard.setPrimaryClip(clip)
}

private const val ClipDescriptionExtraIsSensitive = "android.content.extra.IS_SENSITIVE"

private fun clearClipboardIfMatches(context: Context, expected: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    val current = clipboard.primaryClip
        ?.takeIf { it.itemCount > 0 }
        ?.getItemAt(0)?.coerceToText(context)?.toString()
    if (current == expected) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            clipboard.clearPrimaryClip()
        } else {
            clipboard.setPrimaryClip(ClipData.newPlainText("", ""))
        }
    }
}
