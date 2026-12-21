package com.suanran.dreambox.feature.about

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.suanran.dreambox.core.model.UpdateSource
import com.suanran.dreambox.locale.FlyTxt
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 更新通道已固定为 Smart：直接按构建 ID（APK 文件名中的时间戳）比较，
 * 不再让用户选择版本通道，也不再读取旧的通道设置。
 */
private val FixedUpdateSource = UpdateSource.Smart

data class GitHubUpdateUiState(
    val isChecking: Boolean = false,
    val candidate: UpdateCandidate? = null,
    val message: String? = null,
)

class GitHubUpdateViewModel(
    private val updateManager: GitHubUpdateManager,
) : ViewModel() {
    private val _uiState = MutableStateFlow(GitHubUpdateUiState())
    val uiState: StateFlow<GitHubUpdateUiState> = _uiState.asStateFlow()
    val downloadProgress: StateFlow<UpdateDownloadProgress> = updateManager.downloadProgress
    private var downloadJob: Job? = null

    init {
        // HOME-49：自动检查挂起的候选在这里消费展示；用户关闭弹窗前
        // 不 markPrompted，提示机会不会被后台检查烧掉。
        viewModelScope.launch {
            updateManager.pendingCandidate.collect { candidate ->
                if (candidate != null && _uiState.value.candidate == null &&
                    !_uiState.value.isChecking
                ) {
                    _uiState.value = _uiState.value.copy(candidate = candidate)
                }
            }
        }
    }
    fun checkForUpdate() {
        if (_uiState.value.isChecking) return
        val source = FixedUpdateSource
        Timber.i("Manual update check requested: source=%s", source.key)
        Timber.i("Manual update check bypass cache: source=%s", source.key)
        _uiState.value = _uiState.value.copy(isChecking = true, message = null)
        viewModelScope.launch {
            updateManager.checkForUpdate(source = source, isManualCheck = true)
                .onSuccess { candidate ->
                    Timber.i(
                        "Manual update check finished: source=%s hasCandidate=%s tag=%s version=%s",
                        source.key,
                        candidate != null,
                        candidate?.tag.orEmpty(),
                        candidate?.versionName.orEmpty(),
                    )
                    _uiState.value = GitHubUpdateUiState(
                        isChecking = false,
                        candidate = candidate,
                        message = if (candidate == null) FlyTxt.Component.Update.Message.NoUpdate else null,
                    )
                }
                .onFailure { throwable ->
                    Timber.w(throwable, "Manual update check failed: source=%s", source.key)
                    _uiState.value = GitHubUpdateUiState(
                        isChecking = false,
                        message = FlyTxt.Component.Update.Message.CheckFailed.format(
                            throwable.message ?: FlyTxt.Util.Error.UnknownError,
                        ),
                    )
                }
        }
    }
    fun downloadAndInstall(candidate: UpdateCandidate, selectedPackage: UpdateManifestPackage? = null) {
        if (downloadJob?.isActive == true) return
        downloadJob = viewModelScope.launch {
            updateManager.downloadAndInstall(candidate, selectedPackage)
                .onSuccess {
                    updateManager.acknowledgeCandidate(candidate)
                    _uiState.value = _uiState.value.copy(
                        candidate = null,
                        message = FlyTxt.Component.Update.Message.InstallPromptOpened,
                    )
                }
                .onFailure { throwable ->
                    val message = if (throwable.isUpdateDownloadCancelled()) {
                        FlyTxt.Component.Button.Cancel
                    } else {
                        FlyTxt.Component.Update.Message.InstallFailed.format(
                            throwable.message ?: FlyTxt.Util.Error.UnknownError,
                        )
                    }
                    // HOME-53：失败/取消保留候选，弹窗不关、可直接重试；
                    // 旧实现弹窗关闭后候选不重弹，只能重新检查。
                    _uiState.value = _uiState.value.copy(
                        candidate = candidate,
                        message = message,
                    )
                }
        }
    }
    fun cancelDownload() {
        updateManager.cancelDownload()
    }
    fun dismissCandidate() {
        // 用户真正看到并关闭后才记录已提示（HOME-49）。
        _uiState.value.candidate?.let { updateManager.acknowledgeCandidate(it) }
        _uiState.value = _uiState.value.copy(candidate = null)
    }
    fun consumeMessage() {
        _uiState.value = _uiState.value.copy(message = null)
    }
}
