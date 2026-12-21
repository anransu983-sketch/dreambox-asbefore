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

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.window.Dialog
import com.suanran.dreambox.presentation.util.expireAt
import com.suanran.dreambox.presentation.util.shouldShowUpdateButton
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.feature.profiles.presentation.viewmodel.ProfilesViewModel
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.card.ProfileCard
import com.suanran.dreambox.presentation.component.layout.ScreenLazyColumn
import com.suanran.dreambox.presentation.component.layout.combinePaddingValues
import com.suanran.dreambox.presentation.component.misc.CenteredText
import com.suanran.dreambox.presentation.component.navigation.LocalNavigator
import com.suanran.dreambox.presentation.component.navigation.TopBar
import com.suanran.dreambox.presentation.icon.FlyCat
import com.suanran.dreambox.presentation.icon.flycat.Check
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Spacer
import androidx.compose.ui.draw.clip
import com.suanran.dreambox.presentation.icon.flycat.BadgePlus
import com.suanran.dreambox.presentation.icon.flycat.CircleFadingArrowUp
import com.suanran.dreambox.presentation.icon.flycat.chevron
import com.suanran.dreambox.presentation.navigation.Route
import com.suanran.dreambox.presentation.theme.UiDp
import kotlinx.coroutines.launch
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.layout
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suanran.dreambox.core.util.format.ByteFormatter
import com.suanran.dreambox.presentation.util.enabled
import com.suanran.dreambox.presentation.component.misc.bocchiDark
import com.suanran.dreambox.presentation.util.getDisplayProvider
import com.suanran.dreambox.presentation.util.toast
import com.suanran.dreambox.presentation.util.totalBytes
import com.suanran.dreambox.presentation.util.usedBytes
import com.suanran.dreambox.presentation.component.navigation.BottomBarDestination
import com.suanran.dreambox.presentation.component.navigation.LocalHandlePageChange
import com.suanran.dreambox.presentation.component.navigation.LocalMainPagerState
import com.suanran.dreambox.presentation.component.sky.SkyBackdropFull
import com.suanran.dreambox.presentation.component.sky.SkyBadgeGold
import com.suanran.dreambox.presentation.component.sky.SkyDeepBase
import com.suanran.dreambox.presentation.component.sky.SkyLabelCore
import com.suanran.dreambox.presentation.component.sky.SkyLabelEntry
import com.suanran.dreambox.presentation.component.sky.SkyNightBase
import com.suanran.dreambox.presentation.component.sky.SkyShotMap
import com.suanran.dreambox.presentation.component.sky.SkyStatusBarIcons
import com.suanran.dreambox.presentation.component.sky.rememberSkyCaption
import com.suanran.dreambox.presentation.component.sky.rememberSkyClock
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.roundToInt
import kotlin.math.sin
import java.util.UUID

@Composable
internal fun ProfilesPageHost(
    mainInnerPadding: PaddingValues,
    profiles: List<Profile>,
    state: ProfilesDialogState,
    profilesViewModel: ProfilesViewModel,
    isRunning: Boolean,
    onUpdateAll: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()

    ProfilesPageContent(
        mainInnerPadding = mainInnerPadding,
        profiles = profiles,
        isDownloading = state.isDownloading,
        onUpdateAll = onUpdateAll,
        onAddProfile = {
            state.profileToEdit = null
            state.showAdd.value = true
        },
        onReorderProfiles = { from, to -> profilesViewModel.reorderProfiles(from, to) },
        onShareProfile = { profile ->
            if (!state.isDownloading) {
                state.shareTarget = profile
                state.showShare.value = true
            }
        },
        onUpdateProfile = { profile ->
            if (!state.isDownloading) {
                state.isDownloading = true
                scope.launch {
                    profilesViewModel.updateProfile(profile.uuid)
                    state.isDownloading = false
                }
            }
        },
        onDeleteProfile = { profile ->
            if (!state.isDownloading) {
                state.deleteTarget = profile
                state.showDelete = true
            }
        },
        onEditProfile = { profile ->
            if (!state.isDownloading) {
                state.editOptionsTarget = profile
                state.showEditOptions = true
            }
        },
        onToggleProfile = { profile ->
            if (!state.isDownloading) {
                scope.launch {
                    if (profile.active && isRunning) {
                        profilesViewModel.stopProxy()
                    }
                    profilesViewModel.toggleProfileEnabled(profile.uuid)
                }
            }
        },
    )
}

@Composable
internal fun ProfilesPageContent(
    mainInnerPadding: PaddingValues,
    profiles: List<Profile>,
    isDownloading: Boolean,
    onUpdateAll: (() -> Unit)? = null,
    onAddProfile: () -> Unit,
    onReorderProfiles: (Int, Int) -> Unit,
    onShareProfile: (Profile) -> Unit,
    onUpdateProfile: (Profile) -> Unit,
    onDeleteProfile: (Profile) -> Unit,
    onEditProfile: (Profile) -> Unit,
    onToggleProfile: (Profile) -> Unit,
) {
    // 天空版工坊（用户 2026-11-06 定稿）：卷轴架场景，旧列表保留在标志下方随时切回。
    if (SKY_PROFILES_PAGE) {
        SkyProfileScene(
            profiles = profiles,
            isDownloading = isDownloading,
            onUpdateAll = onUpdateAll,
            onAddProfile = onAddProfile,
            onEditProfile = onEditProfile,
            onToggleProfile = onToggleProfile,
        )
        return
    }

    val scrollBehavior = MiuixScrollBehavior()
    Scaffold(
        topBar = {
            TopBar(
                title = FlyTxt.ProfilesPage.Title,
                scrollBehavior = scrollBehavior,
                actions = {
                    Row(horizontalArrangement = Arrangement.spacedBy(UiDp.dp4)) {
                        if (onUpdateAll != null) {
                            IconButton(onClick = onUpdateAll) {
                                Icon(
                                    imageVector = FlyCat.CircleFadingArrowUp,
                                    contentDescription = FlyTxt.ProfilesPage.Action.UpdateAll,
                                )
                            }
                        }
                        IconButton(onClick = onAddProfile) {
                            Icon(
                                imageVector = FlyCat.BadgePlus,
                                contentDescription = FlyTxt.ProfilesPage.Action.AddProfile,
                            )
                        }
                    }
                },
            )
        },
    ) { innerPadding ->
        if (profiles.isEmpty()) {
            CenteredText(
                firstLine = FlyTxt.ProfilesPage.Empty.NoProfiles,
                secondLine = FlyTxt.ProfilesPage.Empty.Hint,
            )
        } else {
            ProfilesList(
                profiles = profiles,
                mainInnerPadding = mainInnerPadding,
                innerPadding = innerPadding,
                scrollBehavior = scrollBehavior,
                isDownloading = isDownloading,
                onReorderProfiles = onReorderProfiles,
                onShareProfile = onShareProfile,
                onUpdateProfile = onUpdateProfile,
                onDeleteProfile = onDeleteProfile,
                onEditProfile = onEditProfile,
                onToggleProfile = onToggleProfile,
            )
        }
    }
}

@Composable
private fun ProfilesList(
    profiles: List<Profile>,
    mainInnerPadding: PaddingValues,
    innerPadding: PaddingValues,
    scrollBehavior: ScrollBehavior,
    isDownloading: Boolean,
    onReorderProfiles: (Int, Int) -> Unit,
    onShareProfile: (Profile) -> Unit,
    onUpdateProfile: (Profile) -> Unit,
    onDeleteProfile: (Profile) -> Unit,
    onEditProfile: (Profile) -> Unit,
    onToggleProfile: (Profile) -> Unit,
) {
    val listState = rememberLazyListState()
    val reorderState =
        rememberReorderableLazyListState(listState) { from, to ->
            onReorderProfiles(from.index, to.index)
        }
    val importedDir = LocalContext.current.filesDir.resolve("imported")

    ScreenLazyColumn(
        lazyListState = listState,
        scrollBehavior = scrollBehavior,
        innerPadding = combinePaddingValues(innerPadding, mainInnerPadding),
        topPadding = UiDp.dp20,
    ) {
        items(items = profiles, key = { it.uuid.toString() }) { profile ->
            ReorderableItem(reorderState, key = profile.uuid.toString()) { isDragging ->
                ProfileCard(
                    profile = profile,
                    workDir = importedDir,
                    isDownloading = isDownloading,
                    modifier =
                        Modifier.longPressDraggableHandle().alpha(if (isDragging) 0.9f else 1f),
                    onExport = { onShareProfile(it) },
                    onUpdate = { onUpdateProfile(it) },
                    onDelete = { onDeleteProfile(it) },
                    onEdit = { onEditProfile(it) },
                    onToggleEnabled = { onToggleProfile(it) },
                )
            }
        }
    }
}

/**
 * 配置的"更多"内嵌版：没有自己的 Scaffold/顶栏/懒加载列表，给"更多"页第一节直接塞进它的
 * ScreenLazyColumn 当一个 item 用。配置通常只有个位数份（4 份常态），没有虚拟化滚动的必要；
 * 拖拽排序和外层列表的滑动手势会打架，所以这里换成每张卡片侧边的上移/下移箭头。
 */
@Composable
internal fun ProfilesSummarySection(
    profiles: List<Profile>,
    isDownloading: Boolean,
    onUpdateAll: (() -> Unit)? = null,
    onAddProfile: () -> Unit,
    onReorderProfiles: (Int, Int) -> Unit,
    onShareProfile: (Profile) -> Unit,
    onUpdateProfile: (Profile) -> Unit,
    onDeleteProfile: (Profile) -> Unit,
    onEditProfile: (Profile) -> Unit,
    onToggleProfile: (Profile) -> Unit,
) {
    // 与设置节统一口径：按 surface 亮度判深色（bocchiDark），颜色走 colorScheme 角色。
    val isDark = bocchiDark()
    val cardBg = MiuixTheme.colorScheme.surface
    val dividerColor = MiuixTheme.colorScheme.outline.copy(alpha = 0.35f)
    val sectionLabelColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val accentBlue = MiuixTheme.colorScheme.primary
    val cardShape = RoundedCornerShape(14.dp)
    val context = LocalContext.current
    var menuProfileUuid by remember { mutableStateOf<UUID?>(null) }

    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = FlyTxt.ProfilesPage.Title,
                fontSize = 13.sp,
                fontWeight = FontWeight.Normal,
                color = sectionLabelColor,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                if (onUpdateAll != null) {
                    Row(
                        modifier = Modifier
                            .height(48.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .semantics {
                                role = Role.Button
                                contentDescription =
                                    if (isDownloading) FlyTxt.ProfilesPage.Action.UpdateAllInProgress else FlyTxt.ProfilesPage.Action.UpdateAllShort
                            }
                            .clickable(enabled = !isDownloading, onClick = onUpdateAll)
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (isDownloading) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp))
                        }
                        Text(
                            text = if (isDownloading) FlyTxt.ProfilesPage.Action.Updating else FlyTxt.ProfilesPage.Action.UpdateAllShort,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (isDownloading) sectionLabelColor else accentBlue,
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .semantics { role = Role.Button }
                        .clickable(onClick = onAddProfile),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = FlyCat.BadgePlus,
                        contentDescription = FlyTxt.ProfilesPage.Action.AddProfile,
                        tint = accentBlue,
                        modifier = Modifier.size(19.dp),
                    )
                }
            }
        }

        if (profiles.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(cardBg)
                    .padding(vertical = 24.dp),
            ) {
                CenteredText(
                    firstLine = FlyTxt.ProfilesPage.Empty.NoProfiles,
                    secondLine = FlyTxt.ProfilesPage.Empty.Hint,
                )
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(cardShape)
                    .background(cardBg),
            ) {
                profiles.forEachIndexed { index, profile ->
                    CompactProfileRow(
                        profile = profile,
                        isDark = isDark,
                        isDownloading = isDownloading,
                        accentColor = accentBlue,
                        onSelect = { onToggleProfile(profile) },
                        onOpenMenu = { menuProfileUuid = profile.uuid },
                    )
                    if (index < profiles.lastIndex) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 46.dp)
                                .height(0.5.dp)
                                .background(dividerColor),
                        )
                    }
                }
            }
        }
    }

    // 菜单按 uuid 绑定：列表增删/重排后仍作用于同一份配置，查不到关菜单并提示。
    val menuUuid = menuProfileUuid
    val menuIndex = if (menuUuid == null) -1 else profiles.indexOfFirst { it.uuid == menuUuid }
    val menuProfile = profiles.getOrNull(menuIndex)
    LaunchedEffect(menuUuid, menuProfile) {
        if (menuUuid != null && menuProfile == null) {
            menuProfileUuid = null
            context.toast(FlyTxt.ProfilesPage.Message.ProfileGone)
        }
    }
    if (menuProfile != null && menuUuid != null) {
        fun currentMenuProfile(): Profile? {
            val current = profiles.firstOrNull { it.uuid == menuUuid }
            if (current == null) context.toast(FlyTxt.ProfilesPage.Message.ProfileGone)
            menuProfileUuid = null
            return current
        }
        CompactProfileActionsDialog(
            profile = menuProfile,
            isDark = isDark,
            isDownloading = isDownloading,
            canUpdate = menuProfile.shouldShowUpdateButton(),
            canMoveUp = menuIndex > 0,
            canMoveDown = menuIndex in 0 until profiles.lastIndex,
            onDismiss = { menuProfileUuid = null },
            onUpdate = { currentMenuProfile()?.let(onUpdateProfile) },
            onEdit = { currentMenuProfile()?.let(onEditProfile) },
            onShare = { currentMenuProfile()?.let(onShareProfile) },
            onMoveUp = {
                val from = profiles.indexOfFirst { it.uuid == menuUuid }
                menuProfileUuid = null
                if (from > 0) onReorderProfiles(from, from - 1)
                else if (from < 0) context.toast(FlyTxt.ProfilesPage.Message.ProfileGone)
            },
            onMoveDown = {
                val from = profiles.indexOfFirst { it.uuid == menuUuid }
                menuProfileUuid = null
                if (from in 0 until profiles.lastIndex) onReorderProfiles(from, from + 1)
                else if (from < 0) context.toast(FlyTxt.ProfilesPage.Message.ProfileGone)
            },
            onDelete = { currentMenuProfile()?.let(onDeleteProfile) },
        )
    }
}

@Composable
private fun CompactProfileRow(
    profile: Profile,
    isDark: Boolean,
    isDownloading: Boolean,
    accentColor: Color,
    onSelect: () -> Unit,
    onOpenMenu: () -> Unit,
) {
    val mutedColor = MiuixTheme.colorScheme.onSurfaceVariantSummary
    val ringColor = MiuixTheme.colorScheme.outline
    val trackEmpty = MiuixTheme.colorScheme.surfaceVariant

    val totalBytesValue = profile.totalBytes
    val usedBytesValue = profile.usedBytes
    val hasTotal = totalBytesValue != null && totalBytesValue > 0
    val usageFraction = if (hasTotal) {
        (usedBytesValue.toFloat() / totalBytesValue!!.toFloat()).coerceIn(0f, 1f)
    } else {
        0f
    }
    val barColor = when {
        usageFraction >= 0.85f -> MiuixTheme.colorScheme.error
        usageFraction >= 0.60f -> Color(0xFFFF9500)
        profile.enabled -> accentColor
        else -> mutedColor.copy(alpha = 0.6f)
    }

    val expireAt = profile.expireAt
    // 按真实到期时刻算剩余量，并每分钟刷新，跨午夜/临近到期不 stale。
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(expireAt) {
        if (expireAt == null) return@LaunchedEffect
        while (true) {
            nowMillis = System.currentTimeMillis()
            delay(60_000L)
        }
    }
    val remainingMillis = expireAt?.let { it - nowMillis }
    val isExpired = remainingMillis != null && remainingMillis <= 0L
    val daysLeft = remainingMillis?.takeIf { it > 0L }?.let {
        ((it + 86_399_999L) / 86_400_000L).toInt()
    }
    val expireLabel = when {
        remainingMillis == null -> null
        isExpired -> FlyTxt.ProfilesPage.Message.Expired
        remainingMillis < 86_400_000L ->
            FlyTxt.ProfilesPage.Message.ExpiresInHours.format(((remainingMillis + 3_599_999L) / 3_600_000L).coerceAtLeast(1L))
        else -> FlyTxt.ProfilesPage.Message.ExpiresInDays.format(daysLeft)
    }
    val expireUrgent = isExpired || (daysLeft != null && daysLeft <= 14)

    val isRemote = profile.shouldShowUpdateButton()
    val metaText = when {
        hasTotal -> "${ByteFormatter.format(usedBytesValue)} / ${ByteFormatter.format(totalBytesValue!!)}"
        usedBytesValue > 0 -> ByteFormatter.format(usedBytesValue)
        isRemote -> "远程订阅"
        else -> "本地配置"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (isDownloading) 0.55f else 1f)
            .semantics { selected = profile.enabled }
            .clickable(enabled = !isDownloading, role = Role.RadioButton, onClick = onSelect)
            .padding(start = 14.dp, end = 0.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Surge / Egern style circular radio checkmark (replaces 5 bulky pill switches)
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .then(
                    if (profile.enabled) {
                        Modifier.background(accentColor)
                    } else {
                        Modifier.border(1.5.dp, ringColor, CircleShape)
                    },
                ),
            contentAlignment = Alignment.Center,
        ) {
            if (profile.enabled) {
                Icon(
                    imageVector = FlyCat.Check,
                    contentDescription = null,
                    tint = MiuixTheme.colorScheme.onPrimary,
                    modifier = Modifier.size(12.dp),
                )
            }
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f).padding(end = 6.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = profile.name,
                    fontSize = 15.sp,
                    fontWeight = if (profile.enabled) FontWeight.SemiBold else FontWeight.Normal,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (expireUrgent && expireLabel != null) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(5.dp))
                            .background(MiuixTheme.colorScheme.error.copy(alpha = 0.15f))
                            .padding(horizontal = 5.dp, vertical = 1.dp),
                    ) {
                        Text(
                            text = expireLabel,
                            style = MiuixTheme.textStyles.footnote1.copy(
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Medium,
                                fontFeatureSettings = "tnum",
                            ),
                            color = MiuixTheme.colorScheme.error,
                            maxLines = 1,
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = metaText,
                    style = MiuixTheme.textStyles.footnote1.copy(
                        fontSize = 12.sp,
                        fontFeatureSettings = "tnum",
                    ),
                    color = mutedColor,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (!expireUrgent && expireLabel != null) {
                    Text(
                        text = " · $expireLabel",
                        style = MiuixTheme.textStyles.footnote1.copy(
                            fontSize = 12.sp,
                            fontFeatureSettings = "tnum",
                        ),
                        color = mutedColor,
                        maxLines = 1,
                    )
                }
            }
            if (hasTotal && usageFraction > 0f) {
                Spacer(modifier = Modifier.height(5.dp))
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(2.dp)
                        .clip(RoundedCornerShape(50))
                        .background(trackEmpty),
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(usageFraction.coerceIn(0.02f, 1f))
                            .height(2.dp)
                            .clip(RoundedCornerShape(50))
                            .background(barColor),
                    )
                }
            }
        }
        // Crisp pixel-centered 3-dot overflow button
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                .semantics {
                    role = Role.Button
                    contentDescription = FlyTxt.ProfilesPage.Message.MoreActions.format(profile.name)
                }
                .clickable(onClick = onOpenMenu),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(2.5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                repeat(3) {
                    Box(
                        modifier = Modifier
                            .size(3.dp)
                            .clip(CircleShape)
                            .background(mutedColor),
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactProfileActionsDialog(
    profile: Profile,
    isDark: Boolean,
    isDownloading: Boolean,
    canUpdate: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    onDismiss: () -> Unit,
    onUpdate: () -> Unit,
    onEdit: () -> Unit,
    onShare: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onDelete: () -> Unit,
) {
    val cardBg = MiuixTheme.colorScheme.surface
    val cardBorder = MiuixTheme.colorScheme.outline.copy(alpha = 0.35f)
    val dividerColor = MiuixTheme.colorScheme.outline.copy(alpha = 0.35f)
    // 真实副标题：自动更新间隔 / 流量 / 到期，不再显示恒为泛称的假 provider。
    val menuSubtitle = listOfNotNull(
        profile.interval.takeIf { it > 0 }?.let {
            if (it >= 60) FlyTxt.ProfilesPage.Message.AutoUpdateEveryMinutes.format(it / 60) else FlyTxt.ProfilesPage.Message.AutoUpdateEverySeconds.format(it)
        },
        profile.totalBytes?.takeIf { it > 0 }?.let {
            "${ByteFormatter.format(profile.usedBytes)} / ${ByteFormatter.format(it)}"
        },
        profile.expireAt?.let {
            val date = java.time.Instant.ofEpochMilli(it)
                .atZone(java.time.ZoneId.systemDefault()).toLocalDate()
            if (it <= System.currentTimeMillis()) FlyTxt.ProfilesPage.Message.ExpiredOn.format(date.toString()) else FlyTxt.ProfilesPage.Message.ExpiresOn.format(date.toString())
        },
    ).joinToString(" · ")
    val shape = RoundedCornerShape(20.dp)

    Dialog(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(shape)
                .background(cardBg)
                .border(1.dp, cardBorder, shape)
                .padding(vertical = 12.dp),
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                Text(
                    text = profile.name,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (menuSubtitle.isNotEmpty()) {
                    Text(
                        text = menuSubtitle,
                        fontSize = 12.sp,
                        color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp)
                    .height(0.5.dp)
                    .background(dividerColor),
            )
            if (canUpdate) {
                ProfileActionRow("更新订阅", MiuixTheme.colorScheme.onSurface, onUpdate, enabled = !isDownloading)
            }
            ProfileActionRow("编辑配置", MiuixTheme.colorScheme.onSurface, onEdit, enabled = !isDownloading)
            ProfileActionRow("分享 / 导出", MiuixTheme.colorScheme.onSurface, onShare, enabled = !isDownloading)
            if (canMoveUp) {
                ProfileActionRow("上移", MiuixTheme.colorScheme.onSurface, onMoveUp, enabled = !isDownloading)
            }
            if (canMoveDown) {
                ProfileActionRow("下移", MiuixTheme.colorScheme.onSurface, onMoveDown, enabled = !isDownloading)
            }
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 6.dp)
                    .height(0.5.dp)
                    .background(dividerColor),
            )
            ProfileActionRow("删除配置", MiuixTheme.colorScheme.error, onDelete, enabled = !isDownloading)
        }
    }
}

@Composable
private fun ProfileActionRow(
    label: String,
    color: Color,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.4f)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = label,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = color,
        )
    }
}

private const val SKY_PROFILES_PAGE = false

private const val SKY_PROFILES_URI = "file:///android_asset/sky_profiles_workshop.webp"

private val InkBrown = Color(0xFF4A3421)
private val SealRed = Color(0xFFB33A2B)

/** 四卷的位置（图比例，定稿画实测：右墙 2×2 卷轴架）。 */
private val PROFILE_SLOTS: List<Offset> =
    listOf(Offset(0.695f, 0.332f), Offset(0.877f, 0.332f), Offset(0.695f, 0.552f), Offset(0.877f, 0.552f))

/**
 * 配置页 · 天空版：齿轮工坊整屏画。配置是右墙卷轴架上的卷轴，名字用墨写在卷面上
 * （动态数据，如首页城堡上的节点名），当前配置盖红印并亮金晕；点卷轴启用/停用，
 * 长按开编辑；铃下「更新」牌=全部更新，桌边「添加」牌=添加配置；卷轴多于四卷翻页。
 * 程序只叠光与热区。画加载失败时退回光字列表，功能不丢。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SkyProfileScene(
    profiles: List<Profile>,
    isDownloading: Boolean,
    onUpdateAll: (() -> Unit)?,
    onAddProfile: () -> Unit,
    onEditProfile: (Profile) -> Unit,
    onToggleProfile: (Profile) -> Unit,
) {
    val pager = LocalMainPagerState.current
    val navigator = LocalNavigator.current
    val active = pager.selectedPage == BottomBarDestination.More.ordinal
    SkyStatusBarIcons(active)
    val handlePageChange = LocalHandlePageChange.current
    val ctx = LocalContext.current
    val reduceMotion =
        remember {
            Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
        }
    val clock = rememberSkyClock(active, reduceMotion)
    var showTick by remember { mutableIntStateOf(0) }
    val caption = rememberSkyCaption(active, showTick)
    var imgReady by remember { mutableStateOf(false) }
    var timedOut by remember { mutableStateOf(false) }
    LaunchedEffect(active) {
        if (active) {
            delay(1200)
            timedOut = true
        }
    }
    val fallback = timedOut && !imgReady
    var pressedKey by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(active) { if (!active) pressedKey = null }
    val boost = remember { Animatable(0f) }
    LaunchedEffect(pressedKey) {
        if (pressedKey != null) {
            boost.animateTo(1f, tween(120))
        } else {
            boost.animateTo(0f, tween(300))
        }
    }
    val pageCount = maxOf(1, (profiles.size + PROFILE_SLOTS.size - 1) / PROFILE_SLOTS.size)
    var page by remember { mutableIntStateOf(0) }
    LaunchedEffect(pageCount) { if (page >= pageCount) page = pageCount - 1 }
    val pageProfiles = profiles.drop(page * PROFILE_SLOTS.size).take(PROFILE_SLOTS.size)
    val activeSlot =
        pageProfiles.indexOfFirst { it.active }.takeIf { it >= 0 }?.let { PROFILE_SLOTS[it] }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val map =
            remember(w, h) {
                SkyShotMap(w.toFloat(), h.toFloat(), w.toFloat(), h.toFloat(), 1f, 0.5f, 0.5f, aspect = 1120f / 2240f)
            }
        if (!fallback) {
            Box(
                Modifier.fillMaxSize().graphicsLayer {
                    val t = clock.floatValue
                    translationX = sin(2.0 * PI * (t / 12f)).toFloat() * size.width * 0.0035f
                    translationY = sin(2.0 * PI * (t / 8f)).toFloat() * size.height * 0.0055f
                    rotationZ = sin(2.0 * PI * (t / 10f)).toFloat() * 0.3f
                    val breathe = 1.045f + 0.008f * sin(2.0 * PI * (t / 15f)).toFloat()
                    scaleX = breathe
                    scaleY = breathe
                },
            ) {
                SkyBackdropFull(
                    map = map,
                    assetUri = SKY_PROFILES_URI,
                    sat = 1f,
                    dusk = 0f,
                    onReadyChange = { imgReady = it },
                )
                SkyWorkshopAmbient(
                    map = map,
                    phase = { clock.floatValue },
                    boostKey = pressedKey,
                    boost = { boost.value },
                    activeSlot = activeSlot,
                    downloading = isDownloading,
                )
            }
        } else {
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(SkyNightBase, SkyDeepBase))))
        }
        if (imgReady || fallback) {
            Box(
                Modifier.fillMaxSize().clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { showTick++ },
            )
            if (!fallback) {
                pageProfiles.forEachIndexed { index, profile ->
                    val slot = PROFILE_SLOTS[index]
                    ScrollInkLabel(center = map.at(slot), profile = profile)
                    ProfileHotspot(
                        center = map.at(slot),
                        wDp = 118.dp,
                        hDp = 205.dp,
                        index = index,
                        contentDescription = profile.name,
                        onPressedChange = { p ->
                            pressedKey = if (p) "slot$index" else if (pressedKey == "slot$index") null else pressedKey
                        },
                        onClick = { onToggleProfile(profile) },
                        onLongClick = { onEditProfile(profile) },
                    )
                }
                if (profiles.isEmpty()) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier =
                            Modifier.offset {
                                val c = map.at(Offset(0.700f, 0.752f))
                                IntOffset((c.x - 105.dp.toPx()).roundToInt(), (c.y - 30.dp.toPx()).roundToInt())
                            }
                                .width(210.dp),
                    ) {
                        BasicText(
                            FlyTxt.ProfilesPage.Empty.NoProfiles,
                            style =
                                TextStyle(
                                    fontFamily = FontFamily.Serif,
                                    fontSize = 15.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = InkBrown,
                                    textAlign = TextAlign.Center,
                                ),
                        )
                        BasicText(
                            FlyTxt.ProfilesPage.Empty.Hint,
                            style =
                                TextStyle(
                                    fontFamily = FontFamily.Serif,
                                    fontSize = 11.5.sp,
                                    color = InkBrown.copy(alpha = 0.78f),
                                    textAlign = TextAlign.Center,
                                ),
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }
                if (pageCount > 1) {
                    if (page > 0) {
                        PageChevron(center = map.at(Offset(0.578f, 0.435f)), glyph = "‹", desc = "上一架") {
                            page--
                            showTick++
                        }
                    }
                    if (page < pageCount - 1) {
                        PageChevron(center = map.at(Offset(0.982f, 0.435f)), glyph = "›", desc = "下一架") {
                            page++
                            showTick++
                        }
                    }
                }
                if (onUpdateAll != null) {
                    ProfileHotspot(
                        center = map.at(Offset(0.562f, 0.50f)),
                        wDp = 110.dp,
                        hDp = 180.dp,
                        index = 8,
                        contentDescription = FlyTxt.ProfilesPage.Action.UpdateAll,
                        onPressedChange = { p ->
                            pressedKey = if (p) "update" else if (pressedKey == "update") null else pressedKey
                        },
                        onClick = { onUpdateAll() },
                        onLongClick = {},
                    )
                }
                ProfileHotspot(
                    center = map.at(Offset(0.795f, 0.932f)),
                    wDp = 120.dp,
                    hDp = 130.dp,
                    index = 9,
                    contentDescription = FlyTxt.ProfilesPage.Action.AddProfile,
                    onPressedChange = { p ->
                        pressedKey = if (p) "add" else if (pressedKey == "add") null else pressedKey
                    },
                    onClick = onAddProfile,
                    onLongClick = {},
                )
                // 归位（清单第 5 条）：覆写搬进工坊，针线角（针筒与线轴的小台）是它的家
                ProfileHotspot(
                    center = map.at(Offset(0.665f, 0.618f)),
                    wDp = 115.dp,
                    hDp = 125.dp,
                    index = 10,
                    contentDescription = "覆写",
                    onPressedChange = { p ->
                        pressedKey = if (p) "sewing" else if (pressedKey == "sewing") null else pressedKey
                    },
                    onClick = { navigator.push(Route.Override) },
                    onLongClick = {},
                )
            } else {
                // 画没加载出来时的兜底：中央一列光字行（点=启用/停用，长按=编辑）
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.fillMaxSize().padding(top = 110.dp),
                ) {
                    profiles.forEachIndexed { index, profile ->
                        BasicText(
                            profile.name,
                            style =
                                TextStyle(
                                    fontFamily = FontFamily.Serif,
                                    fontSize = 19.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (profile.active) SkyBadgeGold else SkyLabelCore,
                                    textAlign = TextAlign.Center,
                                ),
                            modifier =
                                Modifier.padding(vertical = 13.dp)
                                    .combinedClickable(
                                        interactionSource = remember { MutableInteractionSource() },
                                        indication = null,
                                        onClick = { onToggleProfile(profile) },
                                        onLongClick = { onEditProfile(profile) },
                                    ),
                        )
                    }
                    if (profiles.isEmpty()) {
                        BasicText(
                            FlyTxt.ProfilesPage.Empty.NoProfiles,
                            style =
                                TextStyle(
                                    fontFamily = FontFamily.Serif,
                                    fontSize = 17.sp,
                                    color = SkyLabelCore,
                                    textAlign = TextAlign.Center,
                                ),
                        )
                    }
                }
            }
            SkyLabelEntry(
                center = map.at(Offset(0.12f, 0.057f)),
                title = "‹ " + BottomBarDestination.Home.label,
                index = 12,
                baseAlpha = 0f,
                caption = { caption.value },
                phase = { clock.floatValue },
                parentSize = IntSize(w, h),
                contentDescription = BottomBarDestination.Home.label,
                active = active,
                onClick = { handlePageChange(BottomBarDestination.Home.ordinal) },
            )
        }
    }
}

/** 卷面上的墨字（竖排）：右列名字、左列来源与流量，红印盖在卷面右下。停用的卷轴墨色减半。 */
@Composable
private fun ScrollInkLabel(center: Offset, profile: Profile) {
    Box(
        Modifier.offset {
                IntOffset((center.x - 22.dp.toPx()).roundToInt(), (center.y - 75.dp.toPx()).roundToInt())
            }
            .size(44.dp, 150.dp),
        contentAlignment = Alignment.TopCenter,
    ) {
        Row(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.alpha(if (profile.enabled) 1f else 0.45f).padding(top = 8.dp),
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                VerticalInkText(profile.getDisplayProvider(), 9.5.sp, InkBrown.copy(alpha = 0.78f), 54.dp)
                val total = profile.totalBytes
                if (total != null && total > 0) {
                    VerticalInkText("${compactBytes(profile.usedBytes)}/${compactBytes(total)}", 9.sp, InkBrown.copy(alpha = 0.66f), 54.dp)
                }
            }
            VerticalInkText(profile.name, 13.sp, InkBrown, 108.dp, bold = true)
        }
        if (profile.active) {
            Box(
                Modifier.align(Alignment.BottomEnd)
                    .padding(end = 1.dp, bottom = 12.dp)
                    .rotate(-10f)
                    .background(SealRed, RoundedCornerShape(4.dp))
                    .size(19.dp),
                contentAlignment = Alignment.Center,
            ) {
                BasicText(
                    "用",
                    style =
                        TextStyle(
                            fontFamily = FontFamily.Serif,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White,
                            textAlign = TextAlign.Center,
                        ),
                )
            }
        }
    }
}

/** 竖排墨字：汉字逐字正立成列；连续的拉丁/数字作一格整体顺时针转 90°，自上而下读；纯符号格（如旗帜 emoji）正立。超高末尾收「…」。 */
@Composable
private fun VerticalInkText(text: String, fontSize: TextUnit, color: Color, maxHeight: Dp, bold: Boolean = false) {
    val cells = remember(text) { inkCells(text) }
    val cellH = (fontSize.value * 1.3f).dp
    var used = 0.dp
    val shown = mutableListOf<String>()
    for (c in cells) {
        val h = if (inkCellRotated(c)) (c.length * fontSize.value * 0.55f).dp else cellH
        if (used + h > maxHeight) {
            shown.add("…")
            break
        }
        shown.add(c)
        used += h
    }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        shown.forEach { c ->
            if (inkCellRotated(c)) {
                BasicText(
                    c,
                    style =
                        TextStyle(
                            fontFamily = FontFamily.Serif,
                            fontSize = fontSize,
                            fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
                            color = color,
                            textAlign = TextAlign.Center,
                        ),
                    maxLines = 1,
                    modifier = Modifier.verticalCell(),
                )
            } else {
                BasicText(
                    c,
                    style =
                        TextStyle(
                            fontFamily = FontFamily.Serif,
                            fontSize = fontSize,
                            fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
                            color = color,
                            textAlign = TextAlign.Center,
                        ),
                )
            }
        }
    }
}

/** 切格：单个汉字一格；其余连续字符一格。 */
private fun inkCells(text: String): List<String> =
    Regex("[\u4e00-\u9fff]|[^\u4e00-\u9fff]+").findAll(text).map { it.value }.filter { it.isNotBlank() }.toList()

/** 拉丁/数字格旋转成竖排；单字与纯符号格正立。 */
private fun inkCellRotated(cell: String): Boolean = cell.length > 1 && cell.any { it.isLetterOrDigit() }

/** 把一行横字转成竖排一格：测量宽高互换，内容顺时针转 90°。 */
private fun Modifier.verticalCell(): Modifier =
    layout { measurable, constraints ->
        val p = measurable.measure(Constraints(maxWidth = 120.dp.roundToPx()))
        layout(p.height, p.width) { p.placeWithLayer((p.height - p.width) / 2, (p.width - p.height) / 2) { rotationZ = 90f } }
    }

/** 卷面太窄，流量写短：0B/820GB。 */
private fun compactBytes(v: Long): String = ByteFormatter.format(v).replace(" ", "").replace(".00", "")

/** 翻页箭头：画架两侧的光字。 */
@Composable
private fun PageChevron(center: Offset, glyph: String, desc: String, onClick: () -> Unit) {
    Box(
        Modifier.offset {
                IntOffset((center.x - 22.dp.toPx()).roundToInt(), (center.y - 22.dp.toPx()).roundToInt())
            }
            .size(44.dp)
            .semantics {
                role = Role.Button
                contentDescription = desc
            }
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            glyph,
            style =
                TextStyle(
                    fontFamily = FontFamily.Serif,
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Bold,
                    color = SkyBadgeGold,
                    textAlign = TextAlign.Center,
                    shadow = Shadow(color = SkyBadgeGold.copy(alpha = 0.8f), blurRadius = 12f),
                ),
        )
    }
}

/** 画里物件的隐形热区（点按 + 长按）：无任何可见元素。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ProfileHotspot(
    center: Offset,
    wDp: Dp,
    hDp: Dp,
    index: Int,
    contentDescription: String,
    onPressedChange: (Boolean) -> Unit,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    LaunchedEffect(pressed) { onPressedChange(pressed) }
    Box(
        Modifier
            .offset {
                IntOffset(
                    (center.x - wDp.toPx() / 2f).roundToInt(),
                    (center.y - hDp.toPx() / 2f).roundToInt(),
                )
            }
            .size(wDp, hDp)
            .semantics {
                role = Role.Button
                this.contentDescription = contentDescription
                traversalIndex = index.toFloat()
            }
            .combinedClickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
    )
}

/** 工坊氛围层：提灯呼吸、窗外星光、铃与木牌的按压光晕、当前卷轴的金晕、页码点。 */
@Composable
private fun SkyWorkshopAmbient(
    map: SkyShotMap,
    phase: () -> Float,
    boostKey: String?,
    boost: () -> Float,
    activeSlot: Offset?,
    downloading: Boolean,
) {
    Canvas(Modifier.fillMaxSize()) {
        val t = phase()
        fun glow(c: Offset, r: Float, color: Color, a: Float) {
            if (a <= 0.003f) return
            val p = map.at(c)
            drawCircle(
                brush =
                    Brush.radialGradient(
                        colors = listOf(color.copy(alpha = a), Color.Transparent),
                        center = p,
                        radius = r,
                    ),
                radius = r,
                center = p,
            )
        }
        val flick = 0.86f + 0.14f * sin(2.0 * PI * (t / 3.7f)).toFloat()
        glow(Offset(0.660f, 0.112f), size.width * 0.16f, Color(0xFFFFC978), 0.30f * flick)
        // 针线角微光：线轴接光、慢呼吸——覆写住在这里的记号
        val sewGlint = 0.5f + 0.5f * sin(2.0 * PI * (t / 5f) + 1.3f).toFloat()
        glow(Offset(0.665f, 0.618f), size.width * 0.06f, Color(0xFFFFD98A), 0.06f + 0.10f * sewGlint)
        // 窗外星光
        val starSeeds =
            listOf(
                Offset(0.205f, 0.185f) to 0.31f,
                Offset(0.315f, 0.150f) to 0.77f,
                Offset(0.255f, 0.300f) to 0.53f,
                Offset(0.350f, 0.265f) to 0.19f,
                Offset(0.190f, 0.420f) to 0.91f,
            )
        starSeeds.forEach { (pos, seed) ->
            val tw = 0.5f + 0.5f * sin(2.0 * PI * (t / (6f + seed * 5f)) + seed * 17f).toFloat()
            val p = map.at(pos)
            drawCircle(Color(0xFFDCEBFF).copy(alpha = 0.25f + 0.45f * tw), radius = 1.6f + 1.3f * tw, center = p)
        }
        // 当前卷轴金晕
        activeSlot?.let { s ->
            val pulse = 0.85f + 0.15f * sin(2.0 * PI * (t / 5f)).toFloat()
            glow(s, size.width * 0.17f, SkyBadgeGold, 0.26f * pulse)
        }
        // 按压光晕
        val bk = boostKey
        val bv = boost()
        if (bk != null && bv > 0.01f) {
            when {
                bk == "update" -> glow(Offset(0.562f, 0.47f), size.width * 0.15f, Color(0xFFFFC978), 0.34f * bv)
                bk == "add" -> glow(Offset(0.795f, 0.932f), size.width * 0.13f, Color(0xFFFFC978), 0.34f * bv)
                bk == "sewing" -> glow(Offset(0.665f, 0.618f), size.width * 0.11f, Color(0xFFFFC978), 0.34f * bv)
                bk.startsWith("slot") ->
                    PROFILE_SLOTS.getOrNull(bk.removePrefix("slot").toIntOrNull() ?: -1)?.let {
                        glow(it, size.width * 0.16f, SkyBadgeGold, 0.30f * bv)
                    }
            }
        }
        // 更新中：铃光脉动
        if (downloading) {
            val pulse = 0.5f + 0.5f * sin(2.0 * PI * (t / 1.2f)).toFloat()
            glow(Offset(0.562f, 0.428f), size.width * 0.10f, Color(0xFFFFC978), 0.18f + 0.30f * pulse)
        }
        // 窗下雾流
        val mistX = 0.27f + 0.02f * sin(2.0 * PI * (t / 23f)).toFloat()
        glow(Offset(mistX, 0.665f), size.width * 0.20f, Color(0xFFBFD6F5), 0.10f)
    }
}
