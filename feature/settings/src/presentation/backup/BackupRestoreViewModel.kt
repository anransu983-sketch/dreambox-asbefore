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

import android.app.Application
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suanran.dreambox.core.contract.BackupDataSource
import com.suanran.dreambox.core.contract.BackupPasswordException
import com.suanran.dreambox.core.contract.BackupPasswordRequiredException
import com.suanran.dreambox.core.contract.BackupRestoreInspection
import com.suanran.dreambox.locale.FlyTxt
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class BackupRestoreUiState(
    val isBusy: Boolean = false,
    /** 导出前口令框（默认加密；明文为显式可选）。 */
    val exportPromptVisible: Boolean = false,
    /** 恢复加密包的口令框。 */
    val restorePasswordPromptVisible: Boolean = false,
    /** 口令框内错误文案（错口令可重试，不关框）。 */
    val restorePasswordError: String? = null,
    /** inspectBackup 结果，展示敏感清单/明文警告待用户确认。 */
    val pendingInspection: BackupRestoreInspection? = null,
)

sealed interface BackupRestoreEvent {
    data class Message(val text: String) : BackupRestoreEvent
    data object RestoreSuccess : BackupRestoreEvent
}

/**
 * 备份导出/恢复接线（B-03/B-04 UI 侧）：
 * - 导出默认口令加密（至少 8 位、两次确认在 UI 校验），明文导出须显式勾选并看过风险提示；
 * - 恢复先 inspectBackup 拿敏感清单 → 用户确认 → 重开输入流带确认标志恢复；
 *   加密包先弹口令，错口令留在框内报错可重试。
 * 口令只以 CharArray 短暂持有、用后清零，不进日志/toast/剪贴板。
 */
class BackupRestoreViewModel(
    private val application: Application,
    private val repository: BackupDataSource,
) : ViewModel() {
    private val _uiState = MutableStateFlow(BackupRestoreUiState())
    val uiState: StateFlow<BackupRestoreUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<BackupRestoreEvent>()
    val events: SharedFlow<BackupRestoreEvent> = _events.asSharedFlow()

    /** 待导出参数：password=null 表示用户显式选择明文导出。 */
    private var pendingExportPassword: CharArray? = null
    private var pendingExportPlaintext: Boolean = false

    private sealed interface RestoreSource {
        data class FromUri(val uri: Uri) : RestoreSource
        data class FromFile(val file: File) : RestoreSource
    }

    private var pendingRestoreSource: RestoreSource? = null
    private var pendingRestorePassword: CharArray? = null

    fun defaultBackupFileName(): String = repository.defaultBackupFileName()

    // -- 导出 ----------------------------------------------------------------

    fun requestExport() {
        if (_uiState.value.isBusy) return
        _uiState.update { it.copy(exportPromptVisible = true) }
    }

    fun dismissExportPrompt() {
        _uiState.update { it.copy(exportPromptVisible = false) }
    }

    /**
     * 口令框确认后调用：暂存口令（接管所有权，用后清零），UI 随即拉起
     * CreateDocument；用户取消选文件时调 [cancelExport] 清零。
     * [password] 为 null 表示显式明文导出。
     */
    fun prepareExport(password: CharArray?) {
        clearPendingExport()
        pendingExportPassword = password
        pendingExportPlaintext = password == null
        _uiState.update { it.copy(exportPromptVisible = false) }
    }

    fun cancelExport() {
        clearPendingExport()
    }

    fun exportBackup(uri: Uri) {
        val password = pendingExportPassword
        val plaintext = pendingExportPlaintext
        pendingExportPassword = null
        pendingExportPlaintext = false
        if (password == null && !plaintext) return
        if (_uiState.value.isBusy) {
            password?.fill('\u0000')
            return
        }
        launchBusy(failureFormat = FlyTxt.MetaFeature.Backup.BackupFailed) {
            try {
                application.contentResolver.openOutputStream(uri)?.use { output ->
                    if (password != null) {
                        repository.exportEncryptedBackup(output, password)
                    } else {
                        repository.exportBackup(output)
                    }
                } ?: error("Failed to open output stream")
                emitMessage(FlyTxt.MetaFeature.Backup.BackupSuccess)
            } finally {
                password?.fill('\u0000')
            }
        }
    }

    /** 文件直写导出（无 UI 调用方时保留给内部入口）；password=null 为明文，调用方须已向用户明示风险。 */
    fun exportBackupToFile(file: File, password: CharArray?) {
        if (_uiState.value.isBusy) {
            password?.fill('\u0000')
            return
        }
        launchBusy(failureFormat = FlyTxt.MetaFeature.Backup.BackupFailed) {
            try {
                file.outputStream().use { output ->
                    if (password != null) {
                        repository.exportEncryptedBackup(output, password)
                    } else {
                        repository.exportBackup(output)
                    }
                }
                emitMessage(FlyTxt.MetaFeature.Backup.BackupSuccess)
            } finally {
                password?.fill('\u0000')
            }
        }
    }

    // -- 恢复 ----------------------------------------------------------------

    fun startRestore(uri: Uri) = startRestore(RestoreSource.FromUri(uri))

    fun startRestoreFromFile(file: File) = startRestore(RestoreSource.FromFile(file))

    private fun startRestore(source: RestoreSource) {
        if (_uiState.value.isBusy) return
        clearPendingRestore()
        pendingRestoreSource = source
        inspectPending(password = null)
    }

    /** 口令框确认：带口令重新 inspect；错口令留在框内报错可重试。接管 [password] 所有权。 */
    fun submitRestorePassword(password: CharArray) {
        if (_uiState.value.isBusy) {
            password.fill('\u0000')
            return
        }
        _uiState.update { it.copy(restorePasswordError = null) }
        inspectPending(password = password)
    }

    fun cancelRestore() {
        clearPendingRestore()
        _uiState.update {
            it.copy(
                restorePasswordPromptVisible = false,
                restorePasswordError = null,
                pendingInspection = null,
            )
        }
    }

    /** 敏感清单/明文警告确认后：重开输入流，带确认标志真正恢复。 */
    fun confirmRestore() {
        val source = pendingRestoreSource ?: return
        val inspection = _uiState.value.pendingInspection ?: return
        val password = pendingRestorePassword
        pendingRestoreSource = null
        pendingRestorePassword = null
        _uiState.update { it.copy(pendingInspection = null) }
        launchBusy(failureFormat = FlyTxt.MetaFeature.Backup.RestoreFailed) {
            try {
                openRestoreInput(source).use { input ->
                    repository.restoreBackup(
                        input = input,
                        password = password,
                        confirmSensitiveItems = true,
                        acknowledgePlaintextBackup = !inspection.encrypted,
                    )
                }
                _events.emit(BackupRestoreEvent.RestoreSuccess)
            } catch (error: BackupPasswordException) {
                // inspect 与 restore 之间文件被换/损坏：明确报口令问题，不误报通用失败。
                emitMessage(
                    FlyTxt.MetaFeature.Backup.RestoreFailed.format(
                        FlyTxt.MetaFeature.Backup.RestorePasswordWrong
                    )
                )
            } finally {
                password?.fill('\u0000')
            }
        }
    }

    private fun inspectPending(password: CharArray?) {
        val source = pendingRestoreSource
        if (source == null) {
            password?.fill('\u0000')
            return
        }
        launchBusy(
            failureFormat = FlyTxt.MetaFeature.Backup.RestoreFailed,
            onFailure = { error ->
                when (error) {
                    is BackupPasswordRequiredException -> {
                        // 加密包：弹口令框，等 submitRestorePassword 带口令重试。
                        _uiState.update {
                            it.copy(
                                restorePasswordPromptVisible = true,
                                restorePasswordError = null,
                            )
                        }
                        true
                    }
                    is BackupPasswordException -> {
                        password?.fill('\u0000')
                        _uiState.update {
                            it.copy(
                                restorePasswordPromptVisible = true,
                                restorePasswordError =
                                    FlyTxt.MetaFeature.Backup.RestorePasswordWrong,
                            )
                        }
                        true
                    }
                    else -> {
                        password?.fill('\u0000')
                        clearPendingRestore()
                        _uiState.update {
                            it.copy(
                                restorePasswordPromptVisible = false,
                                restorePasswordError = null,
                            )
                        }
                        false
                    }
                }
            },
        ) {
            val inspection = openRestoreInput(source).use { input ->
                repository.inspectBackup(input, password)
            }
            // inspect 通过：口令留待确认后恢复时复用，恢复/取消时清零。
            pendingRestorePassword?.fill('\u0000')
            pendingRestorePassword = password
            _uiState.update {
                it.copy(
                    restorePasswordPromptVisible = false,
                    restorePasswordError = null,
                    pendingInspection = inspection,
                )
            }
        }
    }

    private fun openRestoreInput(source: RestoreSource): InputStream =
        when (source) {
            is RestoreSource.FromUri ->
                application.contentResolver.openInputStream(source.uri)
                    ?: error("Failed to open input stream")
            is RestoreSource.FromFile -> source.file.inputStream()
        }

    private fun clearPendingExport() {
        pendingExportPassword?.fill('\u0000')
        pendingExportPassword = null
        pendingExportPlaintext = false
    }

    private fun clearPendingRestore() {
        pendingRestorePassword?.fill('\u0000')
        pendingRestorePassword = null
        pendingRestoreSource = null
    }

    override fun onCleared() {
        clearPendingExport()
        clearPendingRestore()
        super.onCleared()
    }

    /**
     * [onFailure] 返回 true 表示已自行处理（如弹口令框），不再发通用失败 toast。
     */
    private fun launchBusy(
        failureFormat: String,
        onFailure: (Throwable) -> Boolean = { false },
        block: suspend () -> Unit,
    ) {
        if (_uiState.value.isBusy) return
        viewModelScope.launch {
            _uiState.update { it.copy(isBusy = true) }
            try {
                withContext(Dispatchers.IO) { block() }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (!onFailure(error)) {
                    emitMessage(
                        failureFormat.format(
                            error.message ?: FlyTxt.Util.Error.UnknownError
                        )
                    )
                }
            } finally {
                _uiState.update { it.copy(isBusy = false) }
            }
        }
    }

    private suspend fun emitMessage(message: String) {
        _events.emit(BackupRestoreEvent.Message(message))
    }
}
