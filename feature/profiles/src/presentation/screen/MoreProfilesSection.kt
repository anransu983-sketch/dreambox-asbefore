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

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import com.suanran.dreambox.feature.profiles.presentation.viewmodel.ProfilesViewModel
import kotlinx.coroutines.launch
import org.koin.androidx.compose.koinViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle

/**
 * "更多"页第一节：配置概览，接线逻辑照搬 ProfilesPager，只是把渲染换成不带自己
 * Scaffold/懒加载列表的 ProfilesSummarySection，外加增删改的对话框 host 照旧挂着。
 */
@Composable
fun MoreProfilesSection() {
    val profilesViewModel = koinViewModel<ProfilesViewModel>()
    val profiles by profilesViewModel.profiles.collectAsStateWithLifecycle()
    val isRunning by profilesViewModel.isRunning.collectAsStateWithLifecycle()
    val userConfigs by profilesViewModel.userConfigs.collectAsStateWithLifecycle()
    val builtInConfigs by profilesViewModel.builtInConfigs.collectAsStateWithLifecycle()

    val dialogs = rememberProfilesDialogState()
    val scope = rememberCoroutineScope()

    ProfilesSummarySection(
        profiles = profiles,
        isDownloading = dialogs.isDownloading,
        onUpdateAll = {
            if (!dialogs.isDownloading) {
                dialogs.isDownloading = true
                scope.launch {
                    profilesViewModel.updateAllUrlProfiles()
                    dialogs.isDownloading = false
                }
            }
        },
        onAddProfile = {
            dialogs.profileToEdit = null
            dialogs.showAdd.value = true
        },
        onReorderProfiles = { from, to -> profilesViewModel.reorderProfiles(from, to) },
        onShareProfile = { profile ->
            if (!dialogs.isDownloading) {
                dialogs.shareTarget = profile
                dialogs.showShare.value = true
            }
        },
        onUpdateProfile = { profile ->
            if (!dialogs.isDownloading) {
                dialogs.isDownloading = true
                scope.launch {
                    profilesViewModel.updateProfile(profile.uuid)
                    dialogs.isDownloading = false
                }
            }
        },
        onDeleteProfile = { profile ->
            if (!dialogs.isDownloading) {
                dialogs.deleteTarget = profile
                dialogs.showDelete = true
            }
        },
        onEditProfile = { profile ->
            if (!dialogs.isDownloading) {
                dialogs.editOptionsTarget = profile
                dialogs.showEditOptions = true
            }
        },
        onToggleProfile = { profile ->
            if (!dialogs.isDownloading) {
                scope.launch {
                    if (profile.active && isRunning) {
                        profilesViewModel.stopProxy()
                    }
                    profilesViewModel.toggleProfileEnabled(profile.uuid)
                }
            }
        },
    )

    ProfilesDialogHost(
        state = dialogs,
        profilesViewModel = profilesViewModel,
        builtInConfigs = builtInConfigs,
        userConfigs = userConfigs,
        isRunning = isRunning,
    )
}
