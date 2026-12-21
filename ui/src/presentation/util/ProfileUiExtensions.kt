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

package com.suanran.dreambox.presentation.util

import com.suanran.dreambox.core.model.profile.Profile
import com.suanran.dreambox.core.util.format.ByteFormatter
import com.suanran.dreambox.locale.FlyTxt
import java.io.File

val Profile.enabled: Boolean
    get() = active

val Profile.provider: String?
    get() = null

val Profile.usedBytes: Long
    get() = upload + download

val Profile.totalBytes: Long?
    get() = if (total > 0) total else null

val Profile.expireAt: Long?
    get() = if (expire > 0) expire else null

val Profile.lastUpdatedAt: Long?
    get() = if (updatedAt > 0) updatedAt else null

fun Profile.getDisplayProvider(): String =
    when (type) {
        Profile.Type.Url -> provider ?: FlyTxt.Component.ProfileCard.RemoteSubscription
        Profile.Type.File -> FlyTxt.Component.ProfileCard.LocalFile
        Profile.Type.External -> FlyTxt.Component.ProfileCard.LocalConfig
    }

fun Profile.getInfoText(): String =
    when (type) {
        Profile.Type.Url -> {
            buildString {
                val totalBytesValue = totalBytes
                if (totalBytesValue != null && totalBytesValue > 0) {
                    // A-15: float ratio clamped before converting, so a
                    // malformed tiny total cannot overflow toInt() into a
                    // negative/zero percent. Ceil so 99.x% never reads 99
                    // and any usage reads at least 1 (PM-21).
                    val usedFraction = ((upload.toDouble() + download.toDouble()) /
                        totalBytesValue.toDouble()).coerceIn(0.0, 1.0)
                    val usedPercent = kotlin.math.ceil(usedFraction * 100.0)
                        .toInt().coerceIn(0, 100)
                    append(
                        FlyTxt.Component.ProfileCard.Traffic.format(
                            ByteFormatter.format(usedBytes),
                            ByteFormatter.format(totalBytesValue),
                            usedPercent,
                        )
                    )
                } else if (usedBytes > 0) {
                    append(
                        FlyTxt.Component.ProfileCard.UsedTraffic.format(
                            ByteFormatter.format(usedBytes)
                        )
                    )
                } else {
                    append(FlyTxt.Component.ProfileCard.ClickToUpdate)
                }

                expireAt?.let { expireTime ->
                    val expireDate =
                        java.time.Instant.ofEpochMilli(expireTime)
                            .atZone(java.time.ZoneId.systemDefault())
                            .toLocalDate()
                    // A-14: ceil of the remaining duration, matching the
                    // profile list / expiry push, not calendar-day diff
                    // (which disagreed by a day near midnight).
                    val remainingMs = expireTime - System.currentTimeMillis()
                    val daysLeft = if (remainingMs > 0L) {
                        (remainingMs + 86_399_999L) / 86_400_000L
                    } else {
                        0L
                    }

                    if (isNotEmpty()) append("\n")

                    if (remainingMs > 0L) {
                        append(
                            FlyTxt.Component.ProfileCard.ExpireAt.format(
                                expireDate,
                                daysLeft.toInt(),
                            )
                        )
                    } else {
                        append(FlyTxt.Component.ProfileCard.Expired.format(expireDate))
                    }
                }

                lastUpdatedAt?.let { updated ->
                    if (isNotEmpty()) append(" | ")
                    append(getRelativeTimeString(updated))
                }
            }
        }

        Profile.Type.File -> FlyTxt.Component.ProfileCard.LocalConfig
        Profile.Type.External -> FlyTxt.Component.ProfileCard.LocalConfig
    }

fun Profile.shouldShowUpdateButton(): Boolean = type == Profile.Type.Url

fun Profile.isConfigSaved(workDir: File): Boolean = File(workDir, "$uuid/config.yaml").exists()

private fun getRelativeTimeString(timestamp: Long): String {
    val now = System.currentTimeMillis()
    val diff = now - timestamp
    val minutes = diff / (1000 * 60)
    val hours = diff / (1000 * 60 * 60)

    return when {
        diff < 60 * 1000 -> FlyTxt.Component.ProfileCard.JustNow
        minutes < 60 -> FlyTxt.Component.ProfileCard.MinutesAgo.format(minutes.toInt())
        hours < 24 -> FlyTxt.Component.ProfileCard.HoursAgo.format(hours.toInt())
        else -> {
            val days = diff / (1000 * 60 * 60 * 24)
            FlyTxt.Component.ProfileCard.DaysAgo.format(days.toInt())
        }
    }
}
