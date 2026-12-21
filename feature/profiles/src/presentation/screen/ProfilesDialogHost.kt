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

import android.widget.Toast
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.suanran.dreambox.core.contract.CustomRoutingInitializer
import com.suanran.dreambox.core.contract.OverrideApplyExecutor
import com.suanran.dreambox.core.contract.ProfileBindingReader
import com.suanran.dreambox.core.model.override.OverrideConfig
import com.suanran.dreambox.core.model.override.OverrideInternalConstants
import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.core.model.profile.ProfileBinding
import com.suanran.dreambox.feature.profiles.presentation.viewmodel.ProfilesViewModel
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.util.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import timber.log.Timber

@Composable
internal fun ProfilesDialogHost(
    state: ProfilesDialogState,
    profilesViewModel: ProfilesViewModel,
    builtInConfigs: List<OverrideConfig>,
    userConfigs: List<OverrideConfig>,
    isRunning: Boolean,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val bindingProvider: ProfileBindingReader = koinInject()
    val OverrideApplyExecutor: OverrideApplyExecutor = koinInject()
    val routingBootstrapper: CustomRoutingInitializer = koinInject()
    val uiState by profilesViewModel.uiState.collectAsStateWithLifecycle()

    // PM-4 宿主半边：添加页未打开时，uiState 的 message/error 由宿主统一 toast 并清除；
    // 添加页打开时由 AddProfileSheet 自己消费，宿主不抢。sheet 关闭瞬间若消息未被消费，
    // showAdd 变 false 会重触发本 effect 兜底 toast，不丢反馈。
    LaunchedEffect(uiState.message, state.showAdd.value) {
        val message = uiState.message
        if (message != null && !state.showAdd.value) {
            context.toast(message)
            profilesViewModel.clearMessage()
        }
    }
    LaunchedEffect(uiState.error, state.showAdd.value) {
        val error = uiState.error
        if (error != null && !state.showAdd.value) {
            context.toast(error, Toast.LENGTH_LONG)
            profilesViewModel.clearError()
        }
    }

    // PM-1：importUrl 只供本次打开预填。AddSheet 以 importUrl 为 DisposableEffect 键，
    // 打开期间清它会触发重组把预填抹掉，故等添加页关闭后才清，下次手动添加不再预填旧 URL。
    LaunchedEffect(state.showAdd.value) {
        if (!state.showAdd.value) {
            state.importUrl = null
            state.scannedUrl = null
        }
    }

    AddProfileSheet(
        show = state.showAdd,
        profileToEdit = state.profileToEdit,
        importUrl = state.importUrl ?: state.scannedUrl,
        onAddProfile = { name, source, type, interval, fileUri, ageSecretKey ->
            profilesViewModel.createProfile(type, name, source, interval, fileUri, ageSecretKey)
        },
        onUpdateProfile = { uuid, name, source, interval, ageSecretKey ->
            profilesViewModel.patchProfile(uuid, name, source, interval, ageSecretKey)
        },
        onDownloadComplete = {
            // PM-10：添加完成只清添加自己的状态，不得清掉更新持有的守卫。
            if (!state.updateInFlight) {
                state.isDownloading = false
            }
            state.showAdd.value = false
            profilesViewModel.clearDownloadProgress()
        },
        profilesViewModel = profilesViewModel,
    )

    ProfileDeleteDialog(state, profilesViewModel)
    ProfileSettingsDialogHost(
        state = state,
        profilesViewModel = profilesViewModel,
        builtInConfigs = builtInConfigs,
        userConfigs = userConfigs,
        bindingProvider = bindingProvider,
        OverrideApplyExecutor = OverrideApplyExecutor,
        routingBootstrapper = routingBootstrapper,
        isRunning = isRunning,
    )
    ProfileShareDialog(
        profile = state.shareTarget,
        show = state.showShare.value,
        onDismiss = { state.showShare.value = false },
        onDismissFinished = { state.shareTarget = null },
    )
    ProfileEditOptionsDialogHost(
        profile = state.editOptionsTarget,
        show = state.showEditOptions,
        onDismiss = { state.showEditOptions = false },
        onDismissFinished = { state.editOptionsTarget = null },
        onSettingsRequested = { profile ->
            // PM-3 宿主侧：打开前先清旧 binding 并记录目标 uuid；异步结果回来时
            // 校验仍是当前目标才写入，快速切换配置时旧结果不会串话。
            val targetId = profile.uuid.toString()
            state.profileToEdit = profile
            state.binding = null
            state.bindingProfileId = targetId
            state.showSettings.value = true
            scope.launch {
                try {
                    val loaded = bindingProvider.getBinding(targetId)
                    if (state.bindingProfileId == targetId) {
                        // 无绑定配置 getBinding 返回 null：下发 profileId=目标 uuid 的空绑定，
                        // 否则弹窗侧「binding 非 null 且 profileId 一致」的保存门闩永远打不开。
                        // 同时把 profileId 归一化为目标 uuid，保证 binding.profileId 可靠。
                        state.binding =
                            loaded?.copy(profileId = targetId)
                                ?: ProfileBinding.disabled(targetId)
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    Timber.e(error, "Failed to load binding for profile %s", targetId)
                    if (state.bindingProfileId == targetId) {
                        // 异常时同样下发空绑定不让弹窗卡死，并明确反馈读取失败。
                        state.binding = ProfileBinding.disabled(targetId)
                        context.toast(
                            error.message
                                ?: FlyTxt.ProfilesPage.SettingsDialog.SaveFailed,
                            Toast.LENGTH_LONG,
                        )
                    }
                }
            }
        },
    )
}

@Composable
private fun ProfileDeleteDialog(
    state: ProfilesDialogState,
    profilesViewModel: ProfilesViewModel,
) {
    val profile = state.deleteTarget ?: return
    DeleteConfirmDialog(
        show = state.showDelete,
        profileName = profile.name,
        onConfirm = {
            state.showDelete = false
            profilesViewModel.deleteProfile(profile.uuid)
        },
        onDismiss = { state.showDelete = false },
        onDismissFinished = { state.deleteTarget = null },
    )
}

@Composable
private fun ProfileSettingsDialogHost(
    state: ProfilesDialogState,
    profilesViewModel: ProfilesViewModel,
    builtInConfigs: List<OverrideConfig>,
    userConfigs: List<OverrideConfig>,
    bindingProvider: ProfileBindingReader,
    OverrideApplyExecutor: OverrideApplyExecutor,
    routingBootstrapper: CustomRoutingInitializer,
    isRunning: Boolean,
) {
    val profile = state.profileToEdit ?: return
    val context = LocalContext.current
    val currentProfile by profilesViewModel.currentProfile.collectAsStateWithLifecycle()

    ProfileSettingsDialog(
        show = state.showSettings.value,
        profile = profile,
        builtInConfigs = builtInConfigs,
        userConfigs = userConfigs,
        binding = state.binding,
        onDismiss = { state.showSettings.value = false },
        onDismissFinished = {
            state.profileToEdit = null
            state.binding = null
            state.bindingProfileId = null
        },
        onSaveProfileMeta = { update ->
            if (update.name.isNotBlank() && update.source.isNotBlank()) {
                profilesViewModel.patchProfile(
                    uuid = profile.uuid,
                    name = update.name,
                    source = update.source,
                    interval = update.interval,
                    // PM-2 宿主半边：仅当弹窗标记密钥被编辑过才下发新密钥，
                    // 未编辑传 null 表示不改动已有密钥，不忽略 updateAgeSecretKey。
                    ageSecretKey =
                        if (update.updateAgeSecretKey) update.ageSecretKey else null,
                )
            }
        },
        onSaveOverrideSettings = { ids ->
            // PM-12：suspend 回调真正等待落盘完成，异常上抛给弹窗处理（不关窗、可重试），
            // 不再 scope.launch 后立即返回。保存前再校验目标身份，防串话写到别的配置。
            check(state.bindingProfileId == profile.uuid.toString()) {
                FlyTxt.ProfilesPage.SettingsDialog.SaveFailed
            }
            state.binding =
                saveProfileOverrides(
                    profile = profile,
                    selectedIds = ids,
                    binding = state.binding,
                    bindingProvider = bindingProvider,
                    routingBootstrapper = routingBootstrapper,
                    OverrideApplyExecutor = OverrideApplyExecutor,
                    currentProfileUuid = currentProfile?.uuid,
                    isRunning = isRunning,
                    context = context,
                )
        },
    )
}

private suspend fun saveProfileOverrides(
    profile: Profile,
    selectedIds: List<String>,
    binding: ProfileBinding?,
    bindingProvider: ProfileBindingReader,
    routingBootstrapper: CustomRoutingInitializer,
    OverrideApplyExecutor: OverrideApplyExecutor,
    currentProfileUuid: java.util.UUID?,
    isRunning: Boolean,
    context: android.content.Context,
): ProfileBinding? {
    val profileId = profile.uuid.toString()
    val overrideIds = selectedIds.distinct()
    // profileId 一律归一化为目标配置，旧 binding 即使串话也不会把覆写写到别的配置头上。
    val updatedBinding =
        binding?.copy(profileId = profileId, overrideIds = overrideIds)
            ?: ProfileBinding(profileId = profileId, overrideIds = overrideIds)

    bindingProvider.setBinding(updatedBinding)
    val refreshedBinding = bindingProvider.getBinding(profileId)

    if (OverrideInternalConstants.CUSTOM_ROUTING_OVERRIDE_ID in overrideIds) {
        runCatching { routingBootstrapper.ensureDefaultContent() }
            .onFailure { error ->
                Timber.e(error, "Failed to generate custom routing content for profile %s", profileId)
                context.toast(error.message ?: FlyTxt.ProfilesPage.SettingsDialog.CustomRouting)
            }
    }

    if (isRunning && currentProfileUuid == profile.uuid) {
        OverrideApplyExecutor.applyOverride(profileId)
    }
    return refreshedBinding
}
