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

import androidx.compose.animation.animateColor
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.suanran.dreambox.core.model.proxy.Proxy
import com.suanran.dreambox.feature.proxy.presentation.util.extractNodeTags
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.misc.CountryFlagCircle
import com.suanran.dreambox.presentation.component.misc.EmojiAwareText
import com.suanran.dreambox.presentation.component.state.LoadingDotsWave
import com.suanran.dreambox.presentation.icon.FlyCat
import com.suanran.dreambox.presentation.icon.flycat.BadgeDollarSign
import com.suanran.dreambox.presentation.icon.flycat.Check
import com.suanran.dreambox.presentation.icon.flycat.Cloud
import com.suanran.dreambox.presentation.icon.flycat.Tags
import com.suanran.dreambox.presentation.theme.AppTheme
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.SinkFeedback
import top.yukonga.miuix.kmp.utils.pressable

internal object NodeCardDefaults {
    val CornerRadius = 12.dp
    val GroupCornerRadius = 12.dp
    val PaddingHorizontal = 12.dp
    val PaddingVertical = 16.dp
}

@Composable
internal fun nodeLatencyLabel(delay: Int?, withUnit: Boolean = false): Pair<String, Color>? {
    if (delay == null || delay == 0) return null
    // 1.254：测速超时不再只写灰字“超时”，直接标“失效”（Surge 里 DIRECT 失效的
    // 做法：失败节点一眼能认出来，不用点进去才知道）。
    val text = if (delay < 0) {
        "失效"
    } else if (withUnit) {
        FlyTxt.Home.NodeInfo.DelayValue.format(delay)
    } else {
        delay.toString()
    }
    val color = when {
        delay < 0 -> AppTheme.colors.status.destructive
        delay in 1..500 -> AppTheme.colors.latency.fast
        delay in 501..1000 -> AppTheme.colors.latency.moderate
        delay in 1001..3000 -> AppTheme.colors.latency.slow
        delay in 3001..5000 -> AppTheme.colors.latency.terrible
        else -> return null
    }
    return text to color
}

internal fun displayName(type: String): String =
    when (type) {
        Proxy.Type.Shadowsocks -> "SS"
        Proxy.Type.ShadowsocksR -> "SSR"
        Proxy.Type.Socks5 -> "SOCKS5"
        Proxy.Type.Http -> "HTTP"
        Proxy.Type.Vmess -> "VMess"
        Proxy.Type.Vless -> "VLESS"
        Proxy.Type.Tuic -> "TUIC"
        Proxy.Type.Dns -> "DNS"
        Proxy.Type.Ssh -> "SSH"
        else -> type
    }

internal fun iconLabel(type: String): String =
    when (type) {
        Proxy.Type.Direct -> "DI"
        Proxy.Type.Reject -> "RJ"
        Proxy.Type.RejectDrop -> "RD"
        Proxy.Type.Compatible -> "CP"
        Proxy.Type.Pass -> "PS"
        Proxy.Type.PassRule -> "PR"
        Proxy.Type.Relay -> "RL"
        Proxy.Type.Selector -> "SE"
        Proxy.Type.Fallback -> "FB"
        Proxy.Type.URLTest -> "UT"
        Proxy.Type.LoadBalance -> "LB"
        Proxy.Type.Smart -> "SM"
        Proxy.Type.Unknown -> "UN"
        Proxy.Type.Shadowsocks -> "SS"
        Proxy.Type.ShadowsocksR -> "SR"
        Proxy.Type.Snell -> "SN"
        Proxy.Type.Socks5 -> "S5"
        Proxy.Type.Http -> "HT"
        Proxy.Type.Vmess -> "VM"
        Proxy.Type.Vless -> "VL"
        Proxy.Type.Trojan -> "TR"
        Proxy.Type.Hysteria -> "HY"
        Proxy.Type.Hysteria2 -> "H2"
        Proxy.Type.Tuic -> "TU"
        Proxy.Type.WireGuard -> "WG"
        Proxy.Type.Dns -> "DN"
        Proxy.Type.Ssh -> "SH"
        Proxy.Type.Mieru -> "MI"
        Proxy.Type.AnyTLS -> "AT"
        Proxy.Type.Sudoku -> "SU"
        Proxy.Type.Masque -> "MQ"
        Proxy.Type.TrustTunnel -> "TT"
        Proxy.Type.OpenVPN -> "OP"
        Proxy.Type.Tailscale -> "Tl"
        Proxy.Type.GostRelay -> "GR"
        Proxy.Type.Tsubasa -> "TS"
        else -> type.take(2).uppercase()
    }

@Composable
internal fun NodeSelectableCard(
    isSelected: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    paddingVertical: Dp,
    content: @Composable BoxScope.() -> Unit,
) {
    val radii = AppTheme.radii
    val sizes = AppTheme.sizes
    val opacity = AppTheme.opacity
    val interactionSource = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(radii.radius12)
    val primary = MiuixTheme.colorScheme.primary
    val backgroundColor = if (isSelected) {
        MiuixTheme.colorScheme.primary.copy(alpha = 0.12f)
    } else {
        MiuixTheme.colorScheme.background
    }
    val transition = updateTransition(targetState = isSelected, label = "node_card_selection")
    val borderColor by
        transition.animateColor(
            transitionSpec = { tween(durationMillis = 220, easing = FastOutSlowInEasing) },
            label = "node_card_border_color",
        ) { selected ->
            if (selected) primary.copy(alpha = opacity.disabled) else Color.Transparent
        }

    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .let {
                    if (onClick != null) {
                        it.pressable(
                            interactionSource = interactionSource,
                            indication = SinkFeedback(),
                        )
                    } else {
                        it
                    }
                }
                .clip(shape)
                .background(backgroundColor)
                .border(sizes.nodeCardBorderWidth, borderColor, shape)
                .let {
                    if (onClick != null) {
                        it.clickable(
                            interactionSource = interactionSource,
                            indication = null,
                            onClick = onClick,
                        )
                    } else {
                        it
                    }
                }
                .padding(horizontal = sizes.nodeCardPaddingHorizontal, vertical = paddingVertical),
        content = content,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun NodeCard(
    proxy: Proxy,
    isSelected: Boolean,
    isPinned: Boolean = false,
    onClick: ((String) -> Unit)?,
    modifier: Modifier = Modifier,
    isDelayTesting: Boolean = false,
    isThisProxyTesting: Boolean = false,
    onSingleNodeTestClick: ((String) -> Unit)? = null,
    isSingleColumn: Boolean = true,
    showCountryFlag: Boolean = true,
    resolvedChildNodeName: String? = null,
) {
    val sizes = AppTheme.sizes
    val onCardClick =
        remember(proxy.name, onClick) { onClick?.let { click -> { click(proxy.name) } } }
    val onNodeTestClick =
        remember(proxy.name, onSingleNodeTestClick) {
            onSingleNodeTestClick?.let { click -> { click(proxy.name) } }
        }

    NodeSelectableCard(
        isSelected = isSelected,
        onClick = onCardClick,
        modifier = modifier,
        paddingVertical = sizes.nodeCardPaddingVertical,
    ) {
        val tags = remember(proxy.name) { extractNodeTags(proxy.name) }
        val delayLabel = nodeLatencyLabel(proxy.delay, withUnit = isSingleColumn)
        val childNodeName = remember(resolvedChildNodeName, proxy.name) {
            val raw = resolvedChildNodeName?.trim().orEmpty()
            raw.takeIf { it.isNotEmpty() && it != proxy.name.trim() }
        }
        val textColor = if (isSelected) MiuixTheme.colorScheme.primary else MiuixTheme.colorScheme.onSurface
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // CenterStart：短文本在整行内靠左，避免 weight/marquee 造成居中。
                // HP-26：跑马灯只给选中节点，其余省略——整列同时滚动难读难瞄准。
                Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    EmojiAwareText(
                        text = proxy.name,
                        style = MiuixTheme.textStyles.body2,
                        color = textColor,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = if (isSelected) Modifier.basicMarquee() else Modifier,
                    )
                }
                // HP-26：选中不只靠颜色，加勾选标记（色弱/深色下也能分辨）。
                if (isSelected) {
                    Icon(
                        imageVector = FlyCat.Check,
                        contentDescription = "已选中",
                        tint = MiuixTheme.colorScheme.primary,
                        modifier = Modifier.padding(start = 6.dp).size(18.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.height(6.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    NodeTagChip(label = displayName(proxy.type))
                    // HP-18：关键词 chip 限枚数（双列更少），多出的折叠为 +N，
                    // 避免 chip 行溢出把右侧延迟挤出卡片。
                    val maxKeywords = if (isSingleColumn) 3 else 2
                    tags.keywords.take(maxKeywords).forEach { keyword -> NodeTagChip(label = keyword) }
                    val hiddenKeywordCount = tags.keywords.size - maxKeywords
                    if (hiddenKeywordCount > 0) NodeTagChip(label = "+$hiddenKeywordCount")
                    tags.multiplier?.let { multiplier ->
                        if (multiplier > 0f) NodeMultiplierChip(multiplier = multiplier)
                    }
                    if (childNodeName != null) {
                        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                            EmojiAwareText(
                                text = childNodeName,
                                style = MiuixTheme.textStyles.footnote1,
                                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                                maxLines = 1,
                                softWrap = false,
                                overflow = TextOverflow.Ellipsis,
                                modifier = if (isSelected) Modifier.basicMarquee() else Modifier,
                            )
                        }
                    }
                }
                ProxyDelayIndicator(
                    delayLabel = delayLabel,
                    isDelayTesting = isDelayTesting || isThisProxyTesting,
                    onDelayTestClick = onNodeTestClick,
                    proxyType = proxy.type,
                )
            }
        }
        if (isPinned) {
            Icon(
                imageVector = FlyCat.Tags,
                contentDescription = null,
                tint = MiuixTheme.colorScheme.primary,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = 12.dp, y = (-8).dp)
                    .size(18.dp),
            )
        }
    }
}

@Composable
internal fun ProxyDelayIndicator(
    delayLabel: Pair<String, Color>?,
    isDelayTesting: Boolean,
    onDelayTestClick: (() -> Unit)?,
    // 1.254：伪节点（DIRECT/REJECT）测不出延迟，以前只剩一个灰云图标，看着像
    // “没测过”。有类型时直接写“直连/拒绝”，不再拿云图标充数。
    proxyType: String? = null,
) {
    // HP-27：interactionSource 无条件 remember，不再藏在 let/if 分支里。
    val testInteractionSource = remember { MutableInteractionSource() }
    // HP-17：延迟测速热区 ≥48dp（视觉文字/图标不变，外层 Box 扩热区），
    // 避免嵌在整卡点击里想测速却选中节点。本模块无 material3 依赖，
    // 不能用 minimumInteractiveComponentSize，故显式 sizeIn。
    val testHitModifier = Modifier
        .padding(start = 6.dp)
        .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
    when {
        isDelayTesting -> {
            Box(modifier = testHitModifier, contentAlignment = Alignment.CenterEnd) {
                LoadingDotsWave(
                    color = MiuixTheme.colorScheme.primary,
                    modifier = Modifier.size(13.dp),
                )
            }
        }
        delayLabel != null -> {
            val (delayText, delayColor) = delayLabel
            Box(
                modifier = if (onDelayTestClick != null) {
                    testHitModifier
                        .semantics(mergeDescendants = true) {
                            contentDescription = "${FlyTxt.Proxy.Action.Test} $delayText"
                        }
                        .clickable(
                            interactionSource = testInteractionSource,
                            indication = null,
                            role = Role.Button,
                            onClick = onDelayTestClick,
                        )
                } else {
                    Modifier.padding(start = 6.dp)
                },
                contentAlignment = Alignment.CenterEnd,
            ) {
                Text(
                    text = delayText,
                    style = MiuixTheme.textStyles.footnote1,
                    color = delayColor,
                    maxLines = 1,
                )
            }
        }
        else -> {
            val pseudoLabel = when (proxyType) {
                Proxy.Type.Direct -> "直连"
                Proxy.Type.Reject, Proxy.Type.RejectDrop -> "拒绝"
                else -> null
            }
            if (pseudoLabel != null) {
                Text(
                    text = pseudoLabel,
                    style = MiuixTheme.textStyles.footnote1,
                    color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    maxLines = 1,
                    modifier = Modifier.padding(start = 6.dp),
                )
            } else {
                // HP-26：未测速云图标改主题次级色（旧 0xFFC7C7CC 浅底几乎看不见），
                // 补 contentDescription 说明可点测速。
                Box(
                    modifier = if (onDelayTestClick != null) {
                        testHitModifier
                            .semantics(mergeDescendants = true) {
                                role = Role.Button
                                contentDescription = "未测速，${FlyTxt.Proxy.Action.Test}"
                            }
                            .clickable(
                                interactionSource = testInteractionSource,
                                indication = null,
                                role = Role.Button,
                                onClick = onDelayTestClick,
                            )
                    } else {
                        Modifier.padding(start = 6.dp)
                    },
                    contentAlignment = Alignment.CenterEnd,
                ) {
                    Icon(
                        imageVector = FlyCat.Cloud,
                        contentDescription = if (onDelayTestClick != null) null else "未测速",
                        modifier = Modifier.size(20.dp),
                        tint = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                    )
                }
            }
        }
    }
}

@Composable
internal fun NodeLargeIcon(modifier: Modifier = Modifier, countryCode: String?, showCountryFlag: Boolean, typeName: String) {
    val opacity = AppTheme.opacity
    val sizes = AppTheme.sizes
    val neutral = MiuixTheme.colorScheme.onSurface
    Box(
        modifier =
            modifier
                .size(sizes.nodeLargeIconSize)
                .clip(RoundedCornerShape(sizes.nodeLargeIconCornerRadius))
                .background(neutral.copy(alpha = opacity.ambientLight + opacity.ambientShadow)),
        contentAlignment = Alignment.Center,
    ) {
        if (showCountryFlag) {
            CountryFlagCircle(countryCode = countryCode, size = sizes.nodeLargeIconFlagSize)
        } else {
            Text(
                text = typeName.take(2),
                style = MiuixTheme.textStyles.footnote1,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            )
        }
    }
}

@Composable
private fun NodeTagChip(label: String) {
    val spacing = AppTheme.spacing
    val radii = AppTheme.radii
    val opacity = AppTheme.opacity
    val primary = MiuixTheme.colorScheme.primary
    Text(
        text = label,
        style = MiuixTheme.textStyles.footnote1.copy(fontSize = 10.sp),
        color = primary,
        // HP-18：chip 单行省略 + 最大宽度，长标签不再撑爆 chip 行。
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier =
            Modifier.widthIn(max = 72.dp)
                .clip(RoundedCornerShape(radii.full))
                .background(primary.copy(alpha = opacity.subtle))
                .padding(horizontal = spacing.space4, vertical = spacing.space2),
    )
}

@Composable
private fun NodeMultiplierChip(multiplier: Float) {
    val spacing = AppTheme.spacing
    val radii = AppTheme.radii
    val opacity = AppTheme.opacity
    val appColors = AppTheme.colors
    val sizes = AppTheme.sizes
    val isHigh = multiplier >= 2.0f
    val primary = MiuixTheme.colorScheme.primary
    val chipBg =
        if (isHigh) appColors.status.destructiveContainer else primary.copy(alpha = opacity.subtle)
    val chipColor = if (isHigh) appColors.status.destructive else primary
    val label =
        if (multiplier == multiplier.toLong().toFloat()) {
            "x${multiplier.toLong()}"
        } else {
            "x$multiplier"
        }

    Row(
        modifier =
            Modifier.clip(RoundedCornerShape(radii.full))
                .background(chipBg)
                .padding(horizontal = spacing.space4, vertical = spacing.space2),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing.space2),
    ) {
        Icon(
            imageVector = FlyCat.BadgeDollarSign,
            contentDescription = null,
            tint = chipColor,
            modifier = Modifier.size(sizes.nodeTagIconSize),
        )
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 10.sp),
            color = chipColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
