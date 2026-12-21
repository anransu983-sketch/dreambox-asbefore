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

package com.suanran.dreambox.feature.proxy.presentation.screen.node

import androidx.compose.foundation.background
import androidx.compose.foundation.Image
import androidx.compose.foundation.combinedClickable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.suanran.dreambox.presentation.component.dialog.AppDialog
import androidx.compose.ui.graphics.luminance
import com.suanran.dreambox.presentation.component.misc.CustomIcons
import com.suanran.dreambox.presentation.component.misc.rememberCustomIconBitmap
import com.suanran.dreambox.feature.proxy.presentation.util.nodeFlagEmoji
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suanran.dreambox.core.model.proxy.Proxy
import com.suanran.dreambox.core.model.proxy.ProxyDisplayMode
import com.suanran.dreambox.core.model.proxy.ProxyGroupInfo
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.misc.EmojiAwareText
import com.suanran.dreambox.presentation.component.state.LoadingDotsWave
import com.suanran.dreambox.presentation.icon.FlyCat
import com.suanran.dreambox.presentation.icon.flycat.Speed
import com.suanran.dreambox.presentation.icon.flycat.chevron
import com.suanran.dreambox.presentation.theme.AppTheme
import com.suanran.dreambox.presentation.theme.RowRevealAll
import com.suanran.dreambox.presentation.theme.UiDp
import com.suanran.dreambox.presentation.theme.rememberRowShown
import com.suanran.dreambox.presentation.theme.rowReveal
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.SinkFeedback
import top.yukonga.miuix.kmp.utils.pressable

// 波奇酱风配色
private val BocchiPink = Color(0xFFFFB7C5)
private val BocchiBlue = Color(0xFFA8D8F0)
private val BocchiPinkBg = Color(0xFFFFE9EE)
private val BocchiBlueBg = Color(0xFFE4F3FE)
private val BocchiStar = Color(0xFFFF8FAB)

internal fun LazyListScope.nodeGroupItems(
    groups: List<ProxyGroupInfo>,
    displayMode: ProxyDisplayMode,
    onGroupClick: (ProxyGroupInfo) -> Unit,
    testingGroupNames: Set<String> = emptySet(),
    onGroupDelayTestClick: ((ProxyGroupInfo) -> Unit)? = null,
    onGroupBoundsChanged: ((String, Rect) -> Unit)? = null,
    onGroupIconPick: ((ProxyGroupInfo) -> Unit)? = null,
    onGroupIconReset: ((ProxyGroupInfo) -> Unit)? = null,
    itemVerticalPadding: Dp = UiDp.dp6,
    revealCount: State<Int> = RowRevealAll,
    /** 面板模式：竖排全宽行 + 右侧当前节点延迟 pill，其余交互与普通卡片一致。 */
    panelStyle: Boolean = false,
) {
    // 策略组统一纵向列表样式，不再分单/双栏。
    // HP-25：同名组（多 provider 合并）key 加出现序号防重复 key 崩溃，
    // 唯一名时身份不变、重排动画不受影响。
    val seenGroupKeys = mutableMapOf<Pair<String, String>, Int>()
    val groupItemKeys = groups.map { group ->
        val base = group.type to group.name
        val occurrence = seenGroupKeys.getOrDefault(base, 0)
        seenGroupKeys[base] = occurrence + 1
        Triple(group.type, group.name, occurrence)
    }
    itemsIndexed(
        items = groups,
        key = { index, _ -> groupItemKeys[index] },
        contentType = { _, _ -> "NodeGroupCard" },
    ) { index, group ->
        NodeGroupCard(
            group = group,
            isDelayTesting = testingGroupNames.contains(group.name),
            onClick = { onGroupClick(group) },
            onTestClick = onGroupDelayTestClick,
            onIconPick = onGroupIconPick?.let { cb -> { cb(group) } },
            onIconReset = onGroupIconReset?.let { cb -> { cb(group) } },
            modifier = Modifier.rowReveal(rememberRowShown(index, revealCount)).fillMaxWidth().padding(vertical = itemVerticalPadding),
            panelStyle = panelStyle,
        )
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun NodeGroupCard(
    group: ProxyGroupInfo,
    isDelayTesting: Boolean,
    onClick: (ProxyGroupInfo) -> Unit,
    onTestClick: ((ProxyGroupInfo) -> Unit)? = null,
    onIconPick: (() -> Unit)? = null,
    onIconReset: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    panelStyle: Boolean = false,
) {
    val groupIconKey = remember(group.name) { CustomIcons.keyFor("group", group.name) }
    val customGroupIcon = rememberCustomIconBitmap(groupIconKey)
    var iconMenuOpen by remember { mutableStateOf(false) }
    val cardShape = RoundedCornerShape(AppTheme.radii.radius12)
    val interactionSource = remember { MutableInteractionSource() }
    val testInteractionSource = remember { MutableInteractionSource() }

    val proxiesByName = remember(group.proxies) { group.proxies.associateBy(Proxy::name) }
    val currentProxy = remember(group.now, proxiesByName) { proxiesByName[group.now] }
    // HP-21：now 为空（URLTest 未测出节点）显示「未选择」，不再假报 DIRECT。
    val currentNodeName = remember(currentProxy?.name, group.now) {
        (currentProxy?.name ?: group.now).trim().ifBlank { "未选择" }
    }
    // HP-27：remember 提升到无条件位置，不再藏在图标/国旗的条件分支里。
    val tileColor = remember(group.name) { groupTileColor(group.name) }
    val tileGlyph = remember(group.name) { groupTileGlyph(group.name) }
    val flagEmoji = remember(currentNodeName) { nodeFlagEmoji(currentNodeName) }
    // 贴纸徽章配色：Selector 粉 / URLTest·Fallback 蓝
    val isSelector = Proxy.Type.canonicalGroupType(group.type) == Proxy.Type.Selector
    val badgeFg = if (isSelector) BocchiStar else Color(0xFF4A90D9)
    // 深色跟随主题：卡面换深色面、徽章换半透明色底（旧版恒白卡配主题浅字，深色下组名看不清，1.77 改）
    // HP-32：深色判定与首页 DashboardHomeScreen 统一看 background（此前代理页看
    // surface，自定义主题下两页可能一深一浅）；卡面本身仍用 surfaceContainer/白。
    val dark = MiuixTheme.colorScheme.background.luminance() < 0.5f
    val badgeBg = if (dark) badgeFg.copy(alpha = 0.18f) else if (isSelector) BocchiPinkBg else BocchiBlueBg

    Row(
        modifier = modifier
            .clip(cardShape)
            .background(if (dark) MiuixTheme.colorScheme.surfaceContainer else Color.White)
            .border(
                width = 1.dp,
                color = if (isSelector) BocchiPink.copy(alpha = 0.5f) else BocchiBlue.copy(alpha = 0.5f),
                shape = cardShape,
            )
            .pressable(interactionSource = interactionSource, indication = SinkFeedback())
            .combinedClickable(
                interactionSource = interactionSource,
                indication = null,
                onClick = { onClick(group) },
                onLongClick = if (onIconPick != null) {
                    { iconMenuOpen = true }
                } else {
                    null
                },
            )
            .padding(horizontal = UiDp.dp12, vertical = if (panelStyle) UiDp.dp12 else UiDp.dp8)
            .heightIn(min = UiDp.dp48),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (customGroupIcon != null) {
            Image(
                bitmap = customGroupIcon,
                contentDescription = null,
                modifier = Modifier
                    .padding(end = UiDp.dp10)
                    .size(UiDp.dp36)
                    .clip(RoundedCornerShape(10.dp)),
            )
        } else {
            // Surge 式彩色图标方块：按组名定色，块内放组名首字（emoji 组名直接显示 emoji）。
            Box(
                modifier = Modifier
                    .padding(end = UiDp.dp10)
                    .size(UiDp.dp36)
                    .clip(RoundedCornerShape(10.dp))
                    .background(tileColor),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = tileGlyph,
                    style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.Bold, fontSize = 15.sp),
                    color = Color.White,
                    maxLines = 1,
                )
            }
        }
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                EmojiAwareText(
                    text = group.name,
                    style = MiuixTheme.textStyles.body1.copy(fontWeight = FontWeight.SemiBold, fontSize = 14.sp),
                    color = MiuixTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Text(
                    text = group.type,
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 10.sp),
                    color = badgeFg,
                    modifier = Modifier
                        .padding(start = UiDp.dp6)
                        .clip(RoundedCornerShape(50))
                        .background(badgeBg)
                        .padding(horizontal = UiDp.dp8, vertical = UiDp.dp2),
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = UiDp.dp2),
            ) {
                if (flagEmoji != null) {
                    Text(
                        text = flagEmoji,
                        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.sp),
                        modifier = Modifier.padding(end = UiDp.dp4),
                    )
                }
                EmojiAwareText(
                    text = currentNodeName,
                    style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp),
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                // 经典模式不在组卡重复当前节点延迟（状态条已有）；面板模式右侧 pill 显示。

            }
        }
        // HP-20：panelStyle 真正接线——仅面板模式右侧显示当前节点延迟 pill
        // （无有效延迟显示「--」），经典模式不显示。此前 pill 恒显示、panelStyle 未用。
        // nodeLatencyLabel 是 @Composable，不能放进 remember 的计算块里，直接调。
        if (panelStyle) run {
            val currentDelayLabel = nodeLatencyLabel(currentProxy?.delay, withUnit = true)
            val pillBg = currentDelayLabel?.second?.copy(alpha = 0.18f)
                ?: MiuixTheme.colorScheme.onSurface.copy(alpha = 0.10f)
            val pillFg = currentDelayLabel?.second
                ?: MiuixTheme.colorScheme.onSurfaceVariantSummary
            Text(
                text = currentDelayLabel?.first ?: "--",
                style = MiuixTheme.textStyles.footnote1.copy(fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
                color = pillFg,
                maxLines = 1,
                modifier = Modifier
                    .padding(start = UiDp.dp8)
                    .clip(RoundedCornerShape(50))
                    .background(pillBg)
                    .padding(horizontal = UiDp.dp10, vertical = UiDp.dp4),
            )
        }
        if (onTestClick != null) {
            // HP-17：视觉圆钮仍 28dp，外层热区扩到 48dp，避免想测速却进组。
            // HP-30：补 Role.Button + contentDescription，TalkBack 能读出测速钮。
            Box(
                modifier = Modifier
                    .padding(start = UiDp.dp4)
                    .size(UiDp.dp48)
                    .semantics(mergeDescendants = true) {
                        contentDescription =
                            if (isDelayTesting) {
                                FlyTxt.Proxy.Testing.InProgress
                            } else {
                                "${FlyTxt.Proxy.Action.Test} ${group.name}"
                            }
                    }
                    .clickable(
                        interactionSource = testInteractionSource,
                        indication = null,
                        enabled = !isDelayTesting,
                        role = Role.Button,
                        onClick = { onTestClick(group) },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(UiDp.dp28)
                        .clip(CircleShape)
                        .background(badgeBg),
                    contentAlignment = Alignment.Center,
                ) {
                    if (isDelayTesting) {
                        LoadingDotsWave(
                            color = badgeFg,
                            modifier = Modifier.size(UiDp.dp14),
                        )
                    } else {
                        Icon(
                            FlyCat.Speed,
                            contentDescription = null,
                            modifier = Modifier.size(UiDp.dp14),
                            tint = badgeFg,
                        )
                    }
                }
            }
        }
        Icon(
            FlyCat.chevron,
            contentDescription = null,
            modifier = Modifier.size(UiDp.dp18).padding(start = UiDp.dp4),
            tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
    if (onIconPick != null) {
        AppDialog(
            show = iconMenuOpen,
            title = group.name,
            onDismissRequest = { iconMenuOpen = false },
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "换一张图标",
                    style = MiuixTheme.textStyles.body1,
                    color = MiuixTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            iconMenuOpen = false
                            onIconPick()
                        }
                        .padding(vertical = UiDp.dp10),
                )
                if (customGroupIcon != null && onIconReset != null) {
                    Text(
                        text = "恢复默认（去掉自定义图）",
                        style = MiuixTheme.textStyles.body1,
                        color = MiuixTheme.colorScheme.onSurface,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                iconMenuOpen = false
                                onIconReset()
                            }
                            .padding(vertical = UiDp.dp10),
                    )
                }
                Text(
                    text = "自定义图会显示在组名左侧；所有配置里的同名组共用这张图。",
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    modifier = Modifier.padding(top = UiDp.dp6),
                )
            }
        }
    }
}

private val GroupTilePalette = listOf(
    Color(0xFF5E5CE6), Color(0xFFFF453A), Color(0xFF0A84FF), Color(0xFF30D158),
    Color(0xFFFF9F0A), Color(0xFFBF5AF2), Color(0xFF64D2FF), Color(0xFFFF375F),
    Color(0xFF66D4CF), Color(0xFFFF6482),
)

private fun groupTileColor(name: String): Color {
    val lower = name.lowercase()
    return when {
        "proxy" in lower -> Color(0xFF5E5CE6)
        "auto" in lower -> Color(0xFFFF453A)
        "steam" in lower -> Color(0xFF1B2838)
        "emby" in lower -> Color(0xFF52B54B)
        "youtube" in lower -> Color(0xFFFF0000)
        "telegram" in lower -> Color(0xFF229ED9)
        // HP-21：ai 按词边界匹配，Taiwan/Main/Daily 不再被子串误染；OpenAI 显式命中。
        "openai" in lower || AI_WORD_REGEX.containsMatchIn(lower) -> Color(0xFF10A37F)
        "漏网" in name -> Color(0xFF0A84FF)
        "链式" in name -> Color(0xFFFF9F0A)
        else -> GroupTilePalette[(name.hashCode() and Int.MAX_VALUE) % GroupTilePalette.size]
    }
}

private val AI_WORD_REGEX = Regex("(?<![a-z])ai(?![a-z])")

/**
 * HP-21：取首个完整 code point/字素。emoji 组名（🚀/🇭🇰 等）直接显示 emoji 本身，
 * 不再取到孤高代理字符显示豆腐；国旗取区域指示符对，ZWJ/变体选择符/肤色修饰一并带上。
 * 前导标点跳过（与旧行为一致），但 emoji 不跳过。
 */
private fun groupTileGlyph(name: String): String {
    val trimmed = name.trim()
    var index = 0
    while (index < trimmed.length) {
        val codePoint = Character.codePointAt(trimmed, index)
        val isEmoji = codePoint >= 0x1F000 || codePoint in 0x2600..0x2BFF
        if (isEmoji || Character.isLetterOrDigit(codePoint) || codePoint >= 0x2E80) {
            val end = graphemeEnd(trimmed, index, codePoint)
            val glyph = trimmed.substring(index, end)
            return if (glyph.length == 1 && glyph[0] in 'a'..'z') glyph.uppercase() else glyph
        }
        index += Character.charCount(codePoint)
    }
    return "P"
}

/** 返回从 [start] 处首个 code point 开始的一个字素簇的结束下标（近似实现，够图标块用）。 */
private fun graphemeEnd(text: String, start: Int, firstCodePoint: Int): Int {
    var end = start + Character.charCount(firstCodePoint)
    // 国旗：区域指示符必须成对
    if (firstCodePoint in 0x1F1E6..0x1F1FF && end < text.length) {
        val next = Character.codePointAt(text, end)
        if (next in 0x1F1E6..0x1F1FF) end += Character.charCount(next)
    }
    while (end < text.length) {
        val next = Character.codePointAt(text, end)
        when {
            // 变体选择符 / 肤色修饰符 / 组合记号跟随前一字符
            next == 0xFE0F || next in 0x1F3FB..0x1F3FF || next in 0x0300..0x036F ->
                end += Character.charCount(next)
            // ZWJ 连接的下一个 emoji 同属一个字素
            next == 0x200D && end + Character.charCount(next) < text.length -> {
                end += Character.charCount(next)
                end += Character.charCount(Character.codePointAt(text, end))
            }
            else -> return end
        }
    }
    return end
}
