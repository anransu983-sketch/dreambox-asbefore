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

package com.suanran.dreambox.feature.profiles.presentation.screen

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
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
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suanran.dreambox.core.util.PendingImportFileHolder
import com.suanran.dreambox.core.util.PendingImportUrlHolder
import com.suanran.dreambox.feature.profiles.presentation.viewmodel.ProfilesViewModel
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.theme.UiDp
import com.suanran.dreambox.presentation.util.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.androidx.compose.koinViewModel
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * "更多"页第一节：配置概览，接线逻辑照搬 ProfilesPager，只是把渲染换成不带自己
 * Scaffold/懒加载列表的 ProfilesSummarySection，外加增删改的对话框 host 照旧挂着。
 */
@Composable
fun MoreProfilesSection() {
    val context = LocalContext.current
    val profilesViewModel = koinViewModel<ProfilesViewModel>()
    val profiles by profilesViewModel.profiles.collectAsStateWithLifecycle()
    val isRunning by profilesViewModel.isRunning.collectAsStateWithLifecycle()
    val userConfigs by profilesViewModel.userConfigs.collectAsStateWithLifecycle()
    val builtInConfigs by profilesViewModel.builtInConfigs.collectAsStateWithLifecycle()
    val uiState by profilesViewModel.uiState.collectAsStateWithLifecycle()

    val dialogs = rememberProfilesDialogState()
    val scope = rememberCoroutineScope()
    // PM-11：行切换进行态，toggle 完成（列表 active 翻转）前连点一律忽略。
    var switching by remember { mutableStateOf(false) }

    // PM-1：外部导入链接/文件的唯一活消费者。照搬 ProfilesPager 的接线；
    // 更新进行中先不消费（不 clear Holder），等守卫释放后再打开/导入，避免与更新并发。
    val pendingImportUrl by PendingImportUrlHolder.pendingImportUrl.collectAsStateWithLifecycle()
    LaunchedEffect(pendingImportUrl, dialogs.isDownloading) {
        if (pendingImportUrl != null && !dialogs.isDownloading) {
            dialogs.importUrl = pendingImportUrl
            dialogs.profileToEdit = null
            dialogs.showAdd.value = true
            PendingImportUrlHolder.clear()
        }
    }

    val pendingImportFile by PendingImportFileHolder.pendingImportFile.collectAsStateWithLifecycle()
    LaunchedEffect(pendingImportFile, dialogs.isDownloading) {
        val pending = pendingImportFile
        if (pending != null && !dialogs.isDownloading) {
            PendingImportFileHolder.clear()
            profilesViewModel.importProfileFromFile(Uri.parse(pending.uri), pending.name)
        }
    }

    // PM-10：被更新守卫拦下的操作给明确提示，不再静默吞掉。
    val notifyBusy = { context.toast(FlyTxt.ProfilesPage.Progress.Downloading) }

    // ViewModel 的 update* 是 viewModelScope.launch 的 fire-and-forget、非 suspend，
    // 原写法 scope.launch { update(); isDownloading = false } 几乎立刻复位，守卫形同虚设。
    // 这里等 uiState.isLoading 真正走完一轮（先见到 true、再回到 false）才在 finally 复位；
    // 若 5 秒内 loading 从未置起（更新没能启动），也复位，避免守卫永久卡死。
    val startUpdate: (() -> Unit) -> Unit = { start ->
        dialogs.isDownloading = true
        dialogs.updateInFlight = true
        start()
        scope.launch {
            try {
                withTimeoutOrNull(5_000) {
                    profilesViewModel.uiState.first { it.isLoading }
                }
                profilesViewModel.uiState.first { !it.isLoading }
            } finally {
                dialogs.updateInFlight = false
                dialogs.isDownloading = false
            }
        }
    }

    if (uiState.isLoading && profiles.isEmpty()) {
        // PM-22：冷启动首刷未完成时渲染加载占位，不先闪「暂无配置」假空态；
        // ProfilesSummarySection 无 loading 参数，故在此替代渲染（不双份）。
        val isDark = MiuixTheme.colorScheme.background.luminance() < 0.5f
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(if (isDark) MiuixTheme.colorScheme.surface else Color.White)
                .padding(vertical = 24.dp),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(modifier = Modifier.padding(UiDp.dp4))
        }
    } else {
        ProfilesSummarySection(
            profiles = profiles,
            isDownloading = dialogs.isDownloading,
            onUpdateAll = {
                if (dialogs.isDownloading) {
                    notifyBusy()
                } else {
                    startUpdate { profilesViewModel.updateAllUrlProfiles() }
                }
            },
            onAddProfile = {
                // PM-10：更新中不打开添加页（其完成回调曾清掉更新守卫）。
                if (dialogs.isDownloading) {
                    notifyBusy()
                } else {
                    // PM-1：手动添加不预填上次外部导入的旧 URL。
                    dialogs.importUrl = null
                    dialogs.scannedUrl = null
                    dialogs.profileToEdit = null
                    dialogs.showAdd.value = true
                }
            },
            onReorderProfiles = { from, to ->
                if (dialogs.isDownloading) {
                    notifyBusy()
                } else {
                    profilesViewModel.reorderProfiles(from, to)
                }
            },
            onShareProfile = { profile ->
                if (dialogs.isDownloading) {
                    notifyBusy()
                } else {
                    dialogs.shareTarget = profile
                    dialogs.showShare.value = true
                }
            },
            onUpdateProfile = { profile ->
                if (dialogs.isDownloading) {
                    notifyBusy()
                } else {
                    startUpdate { profilesViewModel.updateProfile(profile.uuid) }
                }
            },
            onDeleteProfile = { profile ->
                if (dialogs.isDownloading) {
                    notifyBusy()
                } else {
                    dialogs.deleteTarget = profile
                    dialogs.showDelete = true
                }
            },
            onEditProfile = { profile ->
                if (dialogs.isDownloading) {
                    notifyBusy()
                } else {
                    dialogs.editOptionsTarget = profile
                    dialogs.showEditOptions = true
                }
            },
            onToggleProfile = { profile ->
                when {
                    dialogs.isDownloading -> notifyBusy()
                    switching -> Unit // PM-11：切换进行中连点忽略
                    else -> {
                        switching = true
                        scope.launch {
                            try {
                                // PM-11：isRunning 是 WhileSubscribed 初值 false 的 stateIn，
                                // 冷启动刚进页可能假阴性；点当前 active 配置时无条件尝试停代理
                                // （未运行时 stopProxy 仅做清理），不以 isRunning 为门闩。
                                if (profile.active) {
                                    profilesViewModel.stopProxy()
                                }
                                profilesViewModel.toggleProfileEnabled(profile.uuid)
                                // toggle 也是 fire-and-forget：等列表 active 真正翻转（或超时）才释放防抖。
                                withTimeoutOrNull(5_000) {
                                    profilesViewModel.profiles.first { list ->
                                        val current = list.find { it.uuid == profile.uuid }
                                        current == null || current.active != profile.active
                                    }
                                }
                            } catch (error: CancellationException) {
                                throw error
                            } catch (error: Exception) {
                                context.toast(error.message ?: FlyTxt.ProfilesPage.Progress.Downloading)
                            } finally {
                                switching = false
                            }
                        }
                    }
                }
            },
        )
    }

    ProfilesDialogHost(
        state = dialogs,
        profilesViewModel = profilesViewModel,
        builtInConfigs = builtInConfigs,
        userConfigs = userConfigs,
        isRunning = isRunning,
    )
}
