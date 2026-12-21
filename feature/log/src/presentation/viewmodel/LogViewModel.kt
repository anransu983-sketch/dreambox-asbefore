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

package com.suanran.dreambox.feature.log.presentation.viewmodel

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suanran.dreambox.core.contract.LogStoreReader
import com.suanran.dreambox.core.model.LogEntry
import com.suanran.dreambox.core.model.LogFileInfo
import com.suanran.dreambox.feature.log.domain.IncrementalLogReader
import com.suanran.dreambox.feature.log.domain.LogSanitizer
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class LogViewModel(
    private val repository: LogStoreReader,
    private val incrementalReader: IncrementalLogReader,
) : ViewModel() {
    companion object {
        private const val LOG_SCREEN_OWNER = "log_screen"
        private const val LOG_DETAIL_OWNER_PREFIX = "log_detail:"
    }

    val logDir: File get() = repository.logDir
    val isRecording: StateFlow<Boolean> = repository.isRecordingState

    private val _logFiles = MutableStateFlow<List<LogFileInfo>>(emptyList())
    val logFiles: StateFlow<List<LogFileInfo>> = _logFiles.asStateFlow()

    init {
        refreshLogFiles()
        viewModelScope.launch {
            repository.isRecordingState
                .drop(1)
                .collectLatest {
                    delay(300)
                    refreshLogFiles()
                }
        }
    }

    fun startRecording() {
        repository.startRecording()
    }

    fun stopRecording() {
        repository.stopRecording()
    }

    fun refreshLogFiles() {
        viewModelScope.launch(Dispatchers.IO) {
            _logFiles.value = repository.listLogFiles()
        }
    }

    fun isCurrentFileRecording(fileName: String): Boolean {
        return repository.isCurrentRecordingFile(fileName)
    }

    /**
     * HOME-43：首读走增量读取器尾读并原子播种 offset（上限 2000 条，
     * 与增量视图一致），不再全量读完后让增量从 0 重来。
     * 返回时间正序，调用方按需倒序展示。
     */
    suspend fun readLogContent(fileName: String): List<LogEntry> = withContext(Dispatchers.IO) {
        incrementalReader.readInitial(fileName)
    }

    suspend fun readLogContentIncremental(fileName: String): List<LogEntry> = withContext(Dispatchers.IO) {
        incrementalReader.readIncremental(fileName)
    }

    suspend fun exportMergedLog(fileName: String): String? = withContext(Dispatchers.IO) {
        repository.exportMergedLog(fileName)
    }

    /**
     * HOME-44：删除结果必须回传界面（旧实现失败静默、界面立刻返回）。
     * 删的是正在录制的文件时，data 层会先停录；删完恢复录制，
     * 避免“删个日志把录制也关了且无提示”。
     */
    fun deleteLogFile(fileName: String, onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val wasRecordingCurrent = repository.isCurrentRecordingFile(fileName)
            val deleted = withContext(Dispatchers.IO) {
                runCatching { repository.deleteLogFile(fileName) }.getOrDefault(false)
            }
            if (deleted) {
                incrementalReader.resetFile(fileName)
                if (wasRecordingCurrent) restartRecordingQuietly()
                refreshLogFiles()
            }
            onResult(deleted)
        }
    }

    /**
     * HOME-44：清空前若在录制，清空后恢复录制（旧实现停录不恢复）。
     * data 层 deleteAllLogs 无返回值，以清空后列表是否为空判定成败。
     */
    fun deleteAllLogs(onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            val wasRecording = repository.isRecording()
            if (wasRecording) {
                runCatching { repository.stopRecording() }
                delay(300)
            }
            val cleared = withContext(Dispatchers.IO) {
                runCatching { repository.deleteAllLogs() }.isSuccess &&
                    repository.listLogFiles().isEmpty()
            }
            incrementalReader.resetAll()
            if (wasRecording) restartRecordingQuietly()
            refreshLogFiles()
            onResult(cleared)
        }
    }

    private fun restartRecordingQuietly() {
        // 恢复失败时 isRecordingState 会如实显示未录制，界面开关状态可见，
        // 不再假装还在录。
        runCatching { repository.startRecording() }
    }

    /**
     * HOME-41：单文件导出逐行脱敏后写出，不再把原文件直接交给系统保存。
     * 旧实现还吞掉了 data 层的失败返回值（一律报成功），一并修正。
     */
    suspend fun exportLogToUri(context: Context, fileName: String, targetUri: Uri): Boolean =
        withContext(Dispatchers.IO) {
            try {
                if (fileName.isBlank() || fileName.contains('/') ||
                    fileName.contains('\\') || fileName.contains("..")
                ) {
                    return@withContext false
                }
                val source = File(repository.logDir, fileName)
                if (!source.isFile) return@withContext false
                val output = context.contentResolver.openOutputStream(targetUri)
                    ?: return@withContext false
                output.bufferedWriter().use { writer ->
                    source.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            writer.appendLine(LogSanitizer.sanitize(line))
                        }
                    }
                }
                true
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                false
            }
        }

    /**
     * HOME-41：近期日志（App/崩溃/mihomo 缓冲）由 data 层拼装，
     * 本模块先落到 cache 临时文件、逐行脱敏再写目标，绝不原样外发；
     * 任一步失败都返回 false，不回退到未脱敏导出。
     */
    suspend fun exportRecentLogsToUri(context: Context, targetUri: Uri): Boolean =
        withContext(Dispatchers.IO) {
            val tempFile = File(context.cacheDir, "recent_logs_export.tmp")
            try {
                if (!repository.exportRecentLogsToUri(Uri.fromFile(tempFile))) {
                    return@withContext false
                }
                val output = context.contentResolver.openOutputStream(targetUri)
                    ?: return@withContext false
                output.bufferedWriter().use { writer ->
                    tempFile.bufferedReader().useLines { lines ->
                        lines.forEach { line ->
                            writer.appendLine(LogSanitizer.sanitize(line))
                        }
                    }
                }
                true
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                false
            } finally {
                runCatching { tempFile.delete() }
            }
        }

    fun setLogScreenVisible(visible: Boolean) {
        repository.setLogPreviewVisible(LOG_SCREEN_OWNER, visible)
    }

    fun setLogDetailVisible(fileName: String, visible: Boolean) {
        repository.setLogPreviewVisible("$LOG_DETAIL_OWNER_PREFIX$fileName", visible)
    }
}
