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

package com.suanran.dreambox.feature.settings.presentation.backup

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suanran.dreambox.core.contract.BackupRestoreInspection
import com.suanran.dreambox.core.contract.StoreSynchronizer
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.card.Card
import com.suanran.dreambox.presentation.component.dialog.AppDialog
import com.suanran.dreambox.presentation.component.misc.BocchiSectionTitle
import com.suanran.dreambox.presentation.theme.UiDp
import com.suanran.dreambox.presentation.util.toast
import java.text.DateFormat
import java.util.Date
import kotlin.system.exitProcess
import org.koin.androidx.compose.koinViewModel
import org.koin.compose.koinInject
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextField
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun BackupRestoreSection(bare: Boolean = false) {
    val viewModel = koinViewModel<BackupRestoreViewModel>()
    val storeSynchronizer = koinInject<StoreSynchronizer>()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current

    var showRestartDialog by remember { mutableStateOf(false) }

    val exportLauncher =
        rememberLauncherForActivityResult(
            contract = ActivityResultContracts.CreateDocument("application/zip")
        ) { uri ->
            if (uri != null) {
                viewModel.exportBackup(uri)
            } else {
                // 取消选文件：清掉暂存口令。
                viewModel.cancelExport()
            }
        }

    val restoreLauncher =
        rememberLauncherForActivityResult(contract = ActivityResultContracts.OpenDocument()) { uri ->
            // 选完先 inspect 拿敏感清单，确认框由 uiState.pendingInspection 驱动。
            uri?.let(viewModel::startRestore)
        }

    LaunchedEffect(viewModel) {
        viewModel.events.collect { event ->
            when (event) {
                is BackupRestoreEvent.Message -> context.toast(event.text)
                is BackupRestoreEvent.RestoreSuccess -> showRestartDialog = true
            }
        }
    }

    // bare=true：只出两行本体（给应用设置「一张大卡」内嵌用，不自带标题和卡）。
    if (bare) {
        BackupRestoreRows(uiState.isBusy, viewModel, restoreLauncher, context)
    } else {
        BocchiSectionTitle(FlyTxt.MetaFeature.Section.BackupRestore)
        Card {
            BackupRestoreRows(uiState.isBusy, viewModel, restoreLauncher, context)
        }
    }

    // 导出：默认口令加密；明文须显式勾选并看过风险提示。
    if (uiState.exportPromptVisible) {
        ExportPasswordDialog(
            onDismiss = viewModel::dismissExportPrompt,
            onConfirm = { password ->
                viewModel.prepareExport(password)
                runCatching { exportLauncher.launch(viewModel.defaultBackupFileName()) }
                    .onFailure {
                        viewModel.cancelExport()
                        context.toast(FlyTxt.MetaFeature.Backup.BackupFailed.format(""))
                    }
            },
        )
    }

    // 恢复加密包：口令框，错口令留在框内报错可重试。
    if (uiState.restorePasswordPromptVisible) {
        RestorePasswordDialog(
            error = uiState.restorePasswordError,
            isBusy = uiState.isBusy,
            onDismiss = viewModel::cancelRestore,
            onConfirm = viewModel::submitRestorePassword,
        )
    }

    // 恢复确认：敏感清单 + 明文警告，确认后才真正恢复。
    uiState.pendingInspection?.let { inspection ->
        RestoreInspectionDialog(
            inspection = inspection,
            isBusy = uiState.isBusy,
            onDismiss = viewModel::cancelRestore,
            onConfirm = viewModel::confirmRestore,
        )
    }

    BackupConfirmDialog(
        show = showRestartDialog,
        title = FlyTxt.MetaFeature.Backup.RestoreSuccessTitle,
        message = FlyTxt.MetaFeature.Backup.RestoreSuccess,
        confirmText = FlyTxt.MetaFeature.Backup.RestartNow,
        onDismiss = { showRestartDialog = false },
        onConfirm = {
            showRestartDialog = false
            restartApplication(context, storeSynchronizer)
        },
    )
}

/** 口令输入框：遮罩 + 密码键盘；口令不回显、不进剪贴板。 */
@Composable
private fun BackupPasswordField(
    value: String,
    label: String,
    onValueChange: (String) -> Unit,
) {
    TextField(
        value = value,
        onValueChange = onValueChange,
        label = label,
        singleLine = true,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ExportPasswordDialog(
    onDismiss: () -> Unit,
    onConfirm: (CharArray?) -> Unit,
) {
    var password by remember { mutableStateOf("") }
    var confirmPassword by remember { mutableStateOf("") }
    var plaintext by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    AppDialog(
        show = true,
        title = FlyTxt.MetaFeature.Backup.ExportPasswordTitle,
        summary = FlyTxt.MetaFeature.Backup.ExportPasswordSummary,
        onDismissRequest = onDismiss,
    ) {
        Column {
            if (!plaintext) {
                BackupPasswordField(
                    value = password,
                    label = FlyTxt.MetaFeature.Backup.PasswordLabel,
                    onValueChange = {
                        password = it
                        error = null
                    },
                )
                Spacer(modifier = Modifier.height(UiDp.dp12))
                BackupPasswordField(
                    value = confirmPassword,
                    label = FlyTxt.MetaFeature.Backup.PasswordConfirmLabel,
                    onValueChange = {
                        confirmPassword = it
                        error = null
                    },
                )
                Spacer(modifier = Modifier.height(UiDp.dp12))
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    text = FlyTxt.MetaFeature.Backup.PlaintextExportTitle,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = plaintext,
                    onCheckedChange = {
                        plaintext = it
                        error = null
                    },
                )
            }
            if (plaintext) {
                Spacer(modifier = Modifier.height(UiDp.dp12))
                Text(
                    text = FlyTxt.MetaFeature.Backup.PlaintextExportWarning,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.error,
                )
            }
            error?.let {
                Spacer(modifier = Modifier.height(UiDp.dp12))
                Text(
                    text = it,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.error,
                )
            }
            Spacer(modifier = Modifier.height(UiDp.dp12))
            Row(horizontalArrangement = Arrangement.spacedBy(UiDp.dp12)) {
                Button(modifier = Modifier.weight(1f), onClick = onDismiss) {
                    Text(FlyTxt.Component.Button.Cancel)
                }
                Button(
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                    onClick = {
                        if (plaintext) {
                            password = ""
                            confirmPassword = ""
                            onConfirm(null)
                            return@Button
                        }
                        when {
                            password.length < MIN_BACKUP_PASSWORD_LENGTH ->
                                error = FlyTxt.MetaFeature.Backup.PasswordTooShort
                            password != confirmPassword ->
                                error = FlyTxt.MetaFeature.Backup.PasswordMismatch
                            else -> {
                                val chars = password.toCharArray()
                                password = ""
                                confirmPassword = ""
                                onConfirm(chars)
                            }
                        }
                    },
                ) {
                    Text(
                        text = FlyTxt.MetaFeature.Backup.BackupTitle,
                        color = MiuixTheme.colorScheme.onPrimary,
                    )
                }
            }
        }
    }
}

@Composable
private fun RestorePasswordDialog(
    error: String?,
    isBusy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (CharArray) -> Unit,
) {
    var password by remember { mutableStateOf("") }

    AppDialog(
        show = true,
        title = FlyTxt.MetaFeature.Backup.RestorePasswordTitle,
        summary = FlyTxt.MetaFeature.Backup.RestorePasswordSummary,
        onDismissRequest = onDismiss,
    ) {
        Column {
            BackupPasswordField(
                value = password,
                label = FlyTxt.MetaFeature.Backup.PasswordLabel,
                onValueChange = { password = it },
            )
            error?.let {
                Spacer(modifier = Modifier.height(UiDp.dp12))
                Text(
                    text = it,
                    style = MiuixTheme.textStyles.body2,
                    color = MiuixTheme.colorScheme.error,
                )
            }
            Spacer(modifier = Modifier.height(UiDp.dp12))
            Row(horizontalArrangement = Arrangement.spacedBy(UiDp.dp12)) {
                Button(modifier = Modifier.weight(1f), onClick = onDismiss) {
                    Text(FlyTxt.Component.Button.Cancel)
                }
                Button(
                    modifier = Modifier.weight(1f),
                    enabled = !isBusy && password.isNotEmpty(),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                    onClick = {
                        val chars = password.toCharArray()
                        password = ""
                        onConfirm(chars)
                    },
                ) {
                    Text(
                        text = FlyTxt.Component.Button.Confirm,
                        color = MiuixTheme.colorScheme.onPrimary,
                    )
                }
            }
        }
    }
}

@Composable
private fun RestoreInspectionDialog(
    inspection: BackupRestoreInspection,
    isBusy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val createdAtText = remember(inspection.createdAt) {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            .format(Date(inspection.createdAt))
    }
    AppDialog(
        show = true,
        title = FlyTxt.MetaFeature.Backup.RestoreConfirmTitle,
        onDismissRequest = onDismiss,
    ) {
        Column {
            Column(
                modifier = Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                Text(
                    text = FlyTxt.MetaFeature.Backup.RestoreConfirmMessage,
                    style = MiuixTheme.textStyles.body2,
                )
                Spacer(modifier = Modifier.height(UiDp.dp12))
                Text(
                    text = if (inspection.encrypted) {
                        FlyTxt.MetaFeature.Backup.RestoreInspectionEncrypted.format(
                            inspection.appVersion,
                            createdAtText,
                        )
                    } else {
                        FlyTxt.MetaFeature.Backup.RestoreInspectionPlaintext.format(
                            inspection.appVersion,
                            createdAtText,
                        )
                    },
                    style = MiuixTheme.textStyles.body2,
                    color = if (inspection.encrypted) {
                        MiuixTheme.colorScheme.onSurfaceVariantSummary
                    } else {
                        MiuixTheme.colorScheme.error
                    },
                )
                Spacer(modifier = Modifier.height(UiDp.dp12))
                Text(
                    text = FlyTxt.MetaFeature.Backup.RestoreSensitiveItemsTitle,
                    style = MiuixTheme.textStyles.body1,
                )
                if (inspection.sensitiveItems.isEmpty()) {
                    Text(
                        text = FlyTxt.MetaFeature.Backup.RestoreNoSensitiveItems,
                        style = MiuixTheme.textStyles.body2,
                    )
                } else {
                    // 清单文案由数据层生成（不含密钥原文），原样逐项展示。
                    inspection.sensitiveItems.forEach { item ->
                        Text(text = "• $item", style = MiuixTheme.textStyles.body2)
                    }
                }
                if (inspection.warnings.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(UiDp.dp12))
                    Text(
                        text = FlyTxt.MetaFeature.Backup.RestoreWarningsTitle,
                        style = MiuixTheme.textStyles.body1,
                    )
                    inspection.warnings.forEach { warning ->
                        Text(
                            text = "• $warning",
                            style = MiuixTheme.textStyles.body2,
                            color = MiuixTheme.colorScheme.error,
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(UiDp.dp12))
            Row(horizontalArrangement = Arrangement.spacedBy(UiDp.dp12)) {
                Button(modifier = Modifier.weight(1f), onClick = onDismiss) {
                    Text(FlyTxt.Component.Button.Cancel)
                }
                Button(
                    modifier = Modifier.weight(1f),
                    enabled = !isBusy,
                    colors = ButtonDefaults.buttonColorsPrimary(),
                    onClick = onConfirm,
                ) {
                    Text(
                        text = FlyTxt.MetaFeature.Backup.RestoreTitle,
                        color = MiuixTheme.colorScheme.onPrimary,
                    )
                }
            }
        }
    }
}

@Composable
private fun BackupConfirmDialog(
    show: Boolean,
    title: String,
    message: String,
    confirmText: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AppDialog(show = show, title = title, summary = message, onDismissRequest = onDismiss) {
        Row(horizontalArrangement = Arrangement.spacedBy(UiDp.dp12)) {
            Button(modifier = Modifier.weight(1f), onClick = onDismiss) {
                Text(FlyTxt.Component.Button.Cancel)
            }
            Button(
                modifier = Modifier.weight(1f),
                onClick = onConfirm,
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Text(text = confirmText, color = MiuixTheme.colorScheme.onPrimary)
            }
        }
    }
}

private fun restartApplication(context: android.content.Context, storeSynchronizer: StoreSynchronizer) {
    val launchIntent = context.packageManager
        .getLaunchIntentForPackage(context.packageName)
        ?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
        }
    if (launchIntent == null) {
        context.toast(FlyTxt.MetaFeature.Backup.RestartLaunchNotFound)
        return
    }
    context.startActivity(launchIntent)
    (context as? Activity)?.finishAffinity()
    storeSynchronizer.syncAll()
    exitProcess(0)
}

@Composable
private fun BackupRestoreRows(
    isBusy: Boolean,
    viewModel: BackupRestoreViewModel,
    restoreLauncher: androidx.activity.result.ActivityResultLauncher<Array<String>>,
    context: android.content.Context,
) {
    ArrowPreference(
        title = FlyTxt.MetaFeature.Backup.BackupTitle,
        summary = FlyTxt.MetaFeature.Backup.BackupSummary,
        enabled = !isBusy,
        onClick = viewModel::requestExport,
    )
    ArrowPreference(
        title = FlyTxt.MetaFeature.Backup.RestoreTitle,
        summary = FlyTxt.MetaFeature.Backup.RestoreSummary,
        enabled = !isBusy,
        onClick = {
            runCatching {
                    restoreLauncher.launch(
                        arrayOf("application/zip", "application/octet-stream", "*/*")
                    )
                }
                .onFailure { context.toast(FlyTxt.MetaFeature.Backup.RestoreFailed.format("")) }
        },
    )
}

/** 与数据层 BackupArchiveSecurity.MIN_PASSWORD_LENGTH 对齐（feature 不依赖 data，故本地常量）。 */
private const val MIN_BACKUP_PASSWORD_LENGTH = 8
