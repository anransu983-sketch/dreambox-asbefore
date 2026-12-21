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

package com.suanran.dreambox.feature.dashboard.presentation.component

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.suanran.dreambox.core.model.ConnectionInfo
import com.suanran.dreambox.core.util.ProxyChainResolver
import com.suanran.dreambox.core.util.format.formatBytes
import com.suanran.dreambox.feature.dashboard.presentation.viewmodel.ConnectionViewModel
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.presentation.component.dialog.AppActionBottomSheet
import com.suanran.dreambox.presentation.theme.AppTheme
import com.suanran.dreambox.presentation.util.toast
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.koin.androidx.compose.koinViewModel
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.theme.MiuixTheme

private const val CONNECTION_LEADING_ICON_BITMAP_SIZE = 96

@Composable
fun ConnectionDetailSheet(
    show: Boolean,
    connectionInfo: ConnectionInfo?,
    canInterrupt: Boolean,
    onInterruptConnection: suspend (String) -> Boolean,
    onDismiss: () -> Unit,
    onDismissFinished: () -> Unit = {},
) {
    val spacing = AppTheme.spacing
    val scope = rememberCoroutineScope()
    val context = androidx.compose.ui.platform.LocalContext.current
    var isInterrupting by remember(connectionInfo?.id, show) { mutableStateOf(false) }
    // HOME-16: tick once a second while open so the duration keeps moving
    // even when byte counts (and therefore the snapshot object) don't change.
    var tick by remember(show) { mutableLongStateOf(0L) }
    LaunchedEffect(show) {
        while (show) {
            delay(1_000L)
            tick++
        }
    }
    val detailState = remember(connectionInfo, tick) { connectionInfo?.toDetailState() }

    AppActionBottomSheet(
        show = show,
        title = detailState?.displayHost.orEmpty(),
        onDismissRequest = onDismiss,
        onDismissFinished = onDismissFinished,
    ) {
        val info = connectionInfo
        val state = detailState
        if (info != null && state != null) {
            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(spacing.space16),
            ) {
                item {
                    ConnectionInfoSection(
                        state = state,
                        upload = info.upload,
                        download = info.download,
                        rule = info.rule,
                        chains = info.chains,
                    )
                }

                if (info.rule.isNotEmpty()) {
                    item { RuleInfoSection(rule = info.rule, rulePayload = info.rulePayload) }
                }

                if (canInterrupt) {
                    item {
                        InterruptConnectionButton(
                            isInterrupting = isInterrupting,
                            onInterrupt = {
                                if (isInterrupting) return@InterruptConnectionButton
                                isInterrupting = true
                                scope.launch {
                                    val closed =
                                        runCatching { onInterruptConnection(info.id) }
                                            .getOrDefault(false)
                                    isInterrupting = false
                                    if (closed) {
                                        onDismiss()
                                    } else {
                                        // HOME-15: interrupt failure is not silent.
                                        context.toast("打断连接失败，连接可能已结束或核心未运行")
                                    }
                                }
                            },
                        )
                    }
                }

                item { Spacer(modifier = Modifier.height(spacing.space16)) }
            }
        }
    }
}

@Composable
private fun ConnectionInfoSection(
    state: ConnectionDetailState,
    upload: Long,
    download: Long,
    rule: String,
    chains: List<String>,
) {
    val spacing = AppTheme.spacing
    val sizes = AppTheme.sizes
    val appColors = AppTheme.colors
    val viewModel = koinViewModel<ConnectionViewModel>()
    val appName = remember(state.metadata, viewModel) {
        viewModel.resolveIdentity(state.metadata).appName
    }
    val headerTitle = remember(appName) {
        appName.takeIf {
            it.isNotBlank() && it != ConnectionViewModel.UNKNOWN_APP_NAME
        } ?: FlyTxt.Connection.Detail.Section.Info
    }
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(spacing.space12),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(spacing.space12),
        ) {
            ConnectionLeadingIcon(
                metadata = state.metadata,
                network = state.network,
                size = sizes.connectionLeadingIconSize,
                bitmapSize = CONNECTION_LEADING_ICON_BITMAP_SIZE,
            )
            SectionTitle(headerTitle)
        }

        InfoRow(label = FlyTxt.Connection.Detail.Label.Protocol, value = state.network.uppercase())
        if (state.process.isNotEmpty()) {
            InfoRow(label = FlyTxt.Connection.Detail.Label.Process, value = state.process)
        }
        InfoRow(label = FlyTxt.Connection.Detail.Label.SourceAddress, value = state.sourceAddress)
        if (state.destinationAddress.isNotEmpty()) {
            InfoRow(
                label = FlyTxt.Connection.Detail.Label.DestinationAddress,
                value = state.destinationAddress,
            )
        }
        InfoRow(label = FlyTxt.Connection.Detail.Label.Duration, value = state.duration)

        InfoRow(
            label = FlyTxt.Connection.Detail.Label.Upload,
            value = formatBytes(upload),
            valueColor = appColors.protocol.tcp,
        )
        InfoRow(
            label = FlyTxt.Connection.Detail.Label.Download,
            value = formatBytes(download),
            valueColor = appColors.protocol.udp,
        )

        if (rule.isNotEmpty() || chains.isNotEmpty()) {
            Spacer(modifier = Modifier.height(spacing.space4))
            ProxyChainRow(rule = rule, chains = chains)
        }
    }
}

@Composable
private fun ProxyChainRow(rule: String, chains: List<String>) {
    val spacing = AppTheme.spacing
    val appColors = AppTheme.colors
    val displayChains = ProxyChainResolver.buildRuleChain(rule = rule, chain = chains)
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(spacing.space2),
        verticalArrangement = Arrangement.spacedBy(spacing.space2),
    ) {
        displayChains.forEachIndexed { index, chain ->
            val isLast = index == displayChains.lastIndex

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(spacing.space2),
            ) {
                ChainNode(name = chain, isActive = isLast)

                if (!isLast) {
                    Text(
                        text = "->",
                        style = MiuixTheme.textStyles.footnote1,
                        color = appColors.connection.chainArrow,
                        modifier = Modifier.padding(horizontal = spacing.space2),
                    )
                }
            }
        }
    }
}

@Composable
private fun InterruptConnectionButton(isInterrupting: Boolean, onInterrupt: () -> Unit) {
    Button(
        onClick = onInterrupt,
        enabled = !isInterrupting,
        modifier = Modifier.fillMaxWidth(),
        colors = ButtonDefaults.buttonColors(),
    ) {
        Text(
            text =
                if (isInterrupting) {
                    FlyTxt.Connection.Detail.Action.Interrupting
                } else {
                    FlyTxt.Connection.Detail.Action.Interrupt
                },
            color = MiuixTheme.colorScheme.error,
        )
    }
}

@Composable
private fun ChainNode(name: String, isActive: Boolean) {
    val spacing = AppTheme.spacing
    val radii = AppTheme.radii
    val opacity = AppTheme.opacity
    val sizes = AppTheme.sizes
    val appColors = AppTheme.colors
    val backgroundColor =
        if (isActive) {
            appColors.connection.chainActive.copy(alpha = opacity.subtleStrong)
        } else {
            MiuixTheme.colorScheme.surfaceVariant
        }
    val textColor =
        if (isActive) {
            appColors.connection.chainActive
        } else {
            appColors.connection.chainInactiveText
        }

    Row(
        modifier =
            Modifier.clip(RoundedCornerShape(radii.radius8))
                .background(backgroundColor)
                .padding(
                    horizontal = sizes.nodeChainNodeHorizontalPadding,
                    vertical = sizes.nodeChainNodeVerticalPadding,
                ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(spacing.space4),
    ) {
        if (isActive) {
            Box(
                modifier =
                    Modifier.size(sizes.nodeChainIndicatorSize)
                        .clip(CircleShape)
                        .background(appColors.connection.chainActive)
            )
        }

        Text(
            text = name,
            style = MiuixTheme.textStyles.footnote1.copy(fontSize = 11.sp),
            color = textColor,
            maxLines = 1,
        )
    }
}

@Composable
private fun RuleInfoSection(rule: String, rulePayload: String) {
    val spacing = AppTheme.spacing
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(spacing.space12),
    ) {
        SectionTitle(FlyTxt.Connection.Detail.Section.Rule)

        InfoRow(label = FlyTxt.Connection.Detail.Label.Type, value = rule)
        if (rulePayload.isNotEmpty()) {
            InfoRow(label = FlyTxt.Connection.Detail.Label.Content, value = rulePayload)
        }
    }
}

@Composable
private fun SectionTitle(title: String) {
    Text(
        text = title,
        style = MiuixTheme.textStyles.body2.copy(fontWeight = FontWeight.Medium),
        color = MiuixTheme.colorScheme.onSurface,
    )
}

@Composable
private fun InfoRow(
    label: String,
    value: String,
    valueColor: Color = MiuixTheme.colorScheme.onSurface,
) {
    val spacing = AppTheme.spacing
    val sizes = AppTheme.sizes
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(spacing.space16),
    ) {
        Text(
            text = label,
            style = MiuixTheme.textStyles.footnote1,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
            modifier = Modifier.width(sizes.connectionDetailLabelWidth),
        )
        Text(
            text = value,
            style = MiuixTheme.textStyles.footnote1,
            color = valueColor,
            modifier = Modifier.weight(1f),
        )
    }
}

/**
 * HOME-20: missing/unparseable/future start times are "未知", not a
 * fabricated 00:00:00 (or a negative duration).
 */
private fun calculateDuration(start: String): String {
    if (start.isEmpty()) return "未知"

    return try {
        val startTime = java.time.OffsetDateTime.parse(start).toInstant()
        val now = java.time.Instant.now()
        val duration = java.time.Duration.between(startTime, now)
        if (duration.isNegative) return "未知"

        val hours = duration.toHours()
        val minutes = duration.toMinutes() % 60
        val seconds = duration.seconds % 60

        "%02d:%02d:%02d".format(hours, minutes, seconds)
    } catch (_: java.time.DateTimeException) {
        "未知"
    }
}

/** HOME-20: render only the parts that exist; never a bare ":" or "ip:". */
private fun formatAddress(ip: String, port: String): String = when {
    ip.isNotEmpty() && port.isNotEmpty() ->
        if (ip.contains(':') && !ip.startsWith("[")) "[$ip]:$port" else "$ip:$port"
    ip.isNotEmpty() -> ip
    port.isNotEmpty() -> "未知:$port"
    else -> "未知"
}

private data class ConnectionDetailState(
    val metadata: JsonObject,
    val displayHost: String,
    val network: String,
    val process: String,
    val sourceAddress: String,
    val destinationAddress: String,
    val duration: String,
)

private fun ConnectionInfo.toDetailState(): ConnectionDetailState {
    val host = metadata.stringOrEmpty("host")
    // HOME-20: missing network type is unknown, not implicitly TCP.
    val network = metadata.stringOrEmpty("network").ifEmpty { "未知" }
    val process = metadata.stringOrEmpty("process")
    val destinationPort = metadata.stringOrEmpty("destinationPort")
    val sourceIP = metadata.stringOrEmpty("sourceIP")
    val sourcePort = metadata.stringOrEmpty("sourcePort")
    val destinationIP = metadata.stringOrEmpty("destinationIP")

    val displayHost =
        when {
            host.isNotEmpty() -> formatAddress(host, destinationPort)
            destinationIP.isNotEmpty() -> formatAddress(destinationIP, destinationPort)
            sourceIP.isNotEmpty() -> formatAddress(sourceIP, sourcePort)
            else -> "未知目标"
        }

    return ConnectionDetailState(
        metadata = metadata,
        displayHost = displayHost,
        network = network,
        process = process,
        sourceAddress = formatAddress(sourceIP, sourcePort),
        destinationAddress =
            if (destinationIP.isEmpty() && destinationPort.isEmpty()) {
                ""
            } else {
                formatAddress(destinationIP, destinationPort)
            },
        duration = calculateDuration(start),
    )
}

private fun JsonObject.stringOrEmpty(key: String): String =
    (get(key) as? JsonPrimitive)?.content.orEmpty()
