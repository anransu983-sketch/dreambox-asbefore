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

import android.content.Context
import android.content.Intent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.navigation.LocalNavigator
import com.suanran.dreambox.presentation.editor.LanguageScope
import com.suanran.dreambox.presentation.navigation.Route
import com.suanran.dreambox.presentation.state.OverrideEditorStore
import com.suanran.dreambox.presentation.util.toast
import kotlinx.coroutines.launch

@Composable
internal fun ProfileShareDialog(
    profile: Profile?,
    show: Boolean,
    onDismiss: () -> Unit,
    onDismissFinished: () -> Unit,
) {
    val profileToShare = profile ?: return
    val context = LocalContext.current

    ShareOptionsDialog(
        show = show,
        profile = profileToShare,
        onDismiss = onDismiss,
        onDismissFinished = onDismissFinished,
        // PM-25：分享成功才关弹窗；失败（文件缺失/无链接/拉起失败）保留弹窗供重试。
        onShareFile = {
            if (shareProfileFile(context, profileToShare)) {
                onDismiss()
            }
        },
        onShareLink = {
            if (shareProfileLink(context, profileToShare)) {
                onDismiss()
            }
        },
    )
}

@Composable
internal fun ProfileEditOptionsDialogHost(
    profile: Profile?,
    show: Boolean,
    onDismiss: () -> Unit,
    onDismissFinished: () -> Unit,
    onSettingsRequested: (Profile) -> Unit,
) {
    val context = LocalContext.current
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    // PM-9：状态与协程作用域必须活在 profile==null 的 early return 之外——
    // dismiss 完成后父级会把 editOptionsTarget 置 null，若在此之前 return，
    // 读文件协程会被取消、导航标志也随组合消失，慢读时跳转必然丢失。
    // 导航条件改为「预览已就绪 && dismiss 已完成」双边触发：谁后到谁导航。
    var previewReady by remember { mutableStateOf(false) }
    var dismissFinished by remember { mutableStateOf(false) }
    var previewToken by remember { mutableIntStateOf(0) }

    val navigateIfReady = {
        if (previewReady && dismissFinished) {
            previewReady = false
            navigator.push(Route.OverrideConfigPreview)
        }
    }

    val profileToEdit = profile ?: return

    ProfileEditOptionsDialog(
        show = show,
        onOpenConfig = {
            val token = ++previewToken
            previewReady = false
            dismissFinished = false
            onDismiss()
            val configFile = importedConfigFile(context, profileToEdit)
            scope.launch {
                openProfileConfigPreview(
                    targetFile = configFile,
                    // PM-25 同类：toast 只报配置名，不暴露内部绝对路径。
                    missingMessage =
                        FlyTxt.ProfilesPage.SettingsDialog.ConfigMissing.format(profileToEdit.name),
                    editable = true,
                    onReadFailed = { message ->
                        if (token == previewToken) {
                            context.toast(message)
                        }
                    },
                ) { content, callback ->
                    // 期间用户已改走其他路径（token 变化）则放弃本次预览，不串话导航。
                    if (token == previewToken) {
                        OverrideEditorStore.setupConfigPreview(
                            title = profileToEdit.name,
                            content = content,
                            language = LanguageScope.Yaml,
                            callback = callback,
                        )
                        previewReady = true
                        navigateIfReady()
                    }
                }
            }
        },
        onEditSettings = {
            previewToken++
            previewReady = false
            onDismiss()
            onSettingsRequested(profileToEdit)
        },
        onDismiss = {
            previewToken++
            previewReady = false
            onDismiss()
        },
        onDismissFinished = {
            dismissFinished = true
            onDismissFinished()
            navigateIfReady()
        },
    )
}

private fun shareProfileFile(context: Context, profile: Profile): Boolean {
    val file = importedConfigFile(context, profile)
    if (!file.exists()) {
        // PM-25：只报配置名，不把内部绝对路径打到屏幕上。
        context.toast(FlyTxt.ProfilesPage.ShareDialog.ImportedConfigMissing.format(profile.name))
        return false
    }

    return runCatching {
            val uri =
                FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    file,
                )
            val shareIntent =
                Intent(Intent.ACTION_SEND).apply {
                    type = "application/x-yaml"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            context.startActivity(
                Intent.createChooser(shareIntent, FlyTxt.ProfilesPage.ShareDialog.ShareFile)
                    .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            )
        }
        .onFailure { error -> context.toast(error.message ?: "Share failed") }
        .isSuccess
}

private fun shareProfileLink(context: Context, profile: Profile): Boolean {
    val url = profile.source.takeIf { profile.type == Profile.Type.Url }
    if (url == null) {
        context.toast(FlyTxt.ProfilesPage.ShareDialog.NoLink)
        return false
    }

    return runCatching {
            val shareIntent =
                Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, url)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            context.startActivity(
                Intent.createChooser(shareIntent, FlyTxt.ProfilesPage.ShareDialog.ShareLink)
                    .apply { addFlags(Intent.FLAG_ACTIVITY_NEW_TASK) }
            )
        }
        .onFailure { error -> context.toast(error.message ?: "Share failed") }
        .isSuccess
}
