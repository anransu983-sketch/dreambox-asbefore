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

package com.suanran.dreambox.runtime.service.root

import android.content.ContentProvider
import android.content.Context
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import com.suanran.dreambox.service.root.IRootTunService

/**
 * Receives the RootTun binder pushed by the root process.
 *
 * The provider is exported=false, so other apps cannot reach it; the root process
 * (uid 0) bypasses that gate. Delivery is additionally restricted to uid 0 callers.
 */
class RootTunBinderProvider : ContentProvider() {
    companion object {
        const val AUTHORITY_SUFFIX = ".roottun"
        const val METHOD_DELIVER = "deliverBinder"
        const val KEY_BINDER = "binder"

        // D-25：authority 从包名推导，不写死 applicationId。注意 manifest 里
        // android:authorities 仍是字面量（越界文件），applicationId 变更时须同步
        // 改为 ${applicationId}.roottun，否则 provider 推送路径失效（ServiceManager
        // 回退路径不受影响）。
        fun authority(packageName: String): String = packageName + AUTHORITY_SUFFIX

        fun authority(context: Context): String = authority(context.packageName)
    }

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        if (method != METHOD_DELIVER) return null
        if (Binder.getCallingUid() != 0) return null
        val raw = extras?.getBinder(KEY_BINDER) ?: return null
        val service = IRootTunService.Stub.asInterface(raw)
        RootTunBinding.onBinderDelivered(service)
        return Bundle()
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0
}
