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

package com.suanran.dreambox.runtime.service.receiver

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.suanran.dreambox.locale.FlyTxt
import com.suanran.dreambox.runtime.api.constants.Components
import com.suanran.dreambox.runtime.service.R
import timber.log.Timber

class DialerReceiver : BroadcastReceiver() {
    companion object {
        // D-45: was 1102, colliding with WifiAutomationService's foreground
        // notification (they overwrote each other). 1103 is unused elsewhere
        // (1001/1002/1003 runtime, 1101 auto-restart, 1102 wifi, 2001 log).
        private const val NOTIFICATION_ID = 1103
        private const val CHANNEL_ID = "secret_code"
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "android.provider.Telephony.SECRET_CODE") {
            // 自Android 10起，后台活动的启动已被阻止，因此该暗码会弹出一条通知，点击后即可打开应用，而不是直接启动。
            postOpenNotification(context)
        }
    }

    private fun postOpenNotification(context: Context) {
        runCatching {
                val manager = NotificationManagerCompat.from(context)
                if (!manager.areNotificationsEnabled()) return

                manager.createNotificationChannel(
                    NotificationChannelCompat.Builder(
                            CHANNEL_ID,
                            NotificationManagerCompat.IMPORTANCE_HIGH,
                        )
                        .setName(FlyTxt.Service.Tile.ClickToOpen)
                        .build()
                )

                val launchIntent =
                    Intent(Intent.ACTION_MAIN).apply {
                        component = Components.MAIN_ACTIVITY
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    }
                val pendingIntent =
                    PendingIntent.getActivity(
                        context,
                        0,
                        launchIntent,
                        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    )

                val notification =
                    NotificationCompat.Builder(context, CHANNEL_ID)
                        .setSmallIcon(R.drawable.ic_logo_service)
                        .setContentTitle(FlyTxt.Service.Tile.ClickToOpen)
                        .setContentIntent(pendingIntent)
                        .setAutoCancel(true)
                        .setPriority(NotificationCompat.PRIORITY_HIGH)
                        .build()
                manager.notify(NOTIFICATION_ID, notification)
            }
            .onFailure { error -> Timber.e(error, "Secret code notification failed") }
    }
}
