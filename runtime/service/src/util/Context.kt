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

@file:Suppress("DEPRECATION")

package com.suanran.dreambox.runtime.service.util

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.os.Build
import android.os.Handler

/**
 * D-43: defaults to RECEIVER_NOT_EXPORTED. Previously a null [permission]
 * meant RECEIVER_EXPORTED, so any app could inject forged broadcasts into
 * internal channels. Callers that genuinely need cross-app delivery (system
 * broadcasts are exempt and still arrive when not exported) must pass
 * [exported] = true explicitly, ideally together with a signature
 * [permission]. On pre-33 there is no export flag for dynamic receivers;
 * [permission] is the only gate available there.
 */
@SuppressLint("UnspecifiedRegisterReceiverFlag")
fun Context.registerReceiverCompat(
    receiver: BroadcastReceiver,
    filter: IntentFilter,
    permission: String? = null,
    handler: Handler? = null,
    exported: Boolean = false,
) =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        registerReceiver(
            receiver,
            filter,
            permission,
            handler,
            if (exported) Context.RECEIVER_EXPORTED else Context.RECEIVER_NOT_EXPORTED,
        )
    } else {
        registerReceiver(receiver, filter, permission, handler)
    }
