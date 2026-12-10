package com.suanran.dreambox.feature.settings.presentation.screen.toolbox

import androidx.biometric.BiometricManager
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Button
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
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableStateOf(0) }
    var name by remember { mutableStateOf("") }
    var secret by remember { mutableStateOf("") }
    var kind by remember { mutableStateOf(KeyVaultStore.Kind.SUBSCRIPTION) }
    var message by remember { mutableStateOf("") }
    var lockOn by remember { mutableStateOf(ToolboxPrefs.isFingerprintLockEnabled(context)) }

    val entries = remember(tick) { KeyVaultStore.listMeta(context.filesDir) }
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
                                    ToolboxPrefs.setFingerprintLockEnabled(context, want)
                                    lockOn = want
                                    message = if (want) "指纹锁已开：下次进梦盒先验证" else "指纹锁已关"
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
                        TextField(
                            value = secret,
                            onValueChange = { secret = it },
                            label = "密钥内容（保存后即加密，不再明文显示）",
                            singleLine = false,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            KeyVaultStore.Kind.entries.forEach { k ->
                                Button(onClick = { kind = k }) {
                                    Text(
                                        text = (if (kind == k) "● " else "") + k.label,
                                        color = MiuixTheme.colorScheme.onPrimary,
                                    )
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Button(
                            onClick = {
                                if (name.isBlank() || secret.isBlank()) {
                                    message = "名字和密钥内容都要填"
                                    return@Button
                                }
                                scope.launch {
                                    withContext(Dispatchers.IO) {
                                        KeyVaultStore.add(context.filesDir, name.trim(), kind, secret)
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
                            text = "密钥库是空的。",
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
                                        scope.launch {
                                            val plain = withContext(Dispatchers.IO) {
                                                KeyVaultStore.reveal(context.filesDir, entry.id)
                                            }
                                            if (plain == null) {
                                                message = "解不开了：密钥可能已丢（清数据/换机后失效）"
                                            } else {
                                                clipboard.setText(AnnotatedString(plain))
                                                message = "已复制 ${entry.name}"
                                            }
                                        }
                                    },
                                ) {
                                    Text(text = "复制", color = MiuixTheme.colorScheme.onPrimary)
                                }
                                Button(
                                    onClick = {
                                        scope.launch {
                                            withContext(Dispatchers.IO) {
                                                KeyVaultStore.remove(context.filesDir, entry.id)
                                            }
                                            message = "已删除 ${entry.name}"
                                            refresh()
                                        }
                                    },
                                ) {
                                    Text(text = "删除", color = MiuixTheme.colorScheme.onPrimary)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
