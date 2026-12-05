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

package com.suanran.dreambox.runtime.service.shizuku

import android.content.Context
import com.suanran.dreambox.core.contract.PrivilegedAccessReader
import com.suanran.dreambox.runtime.service.notification.HyperIsland
import com.suanran.dreambox.runtime.service.root.RootPackageShell

/** 通过核心契约将 Shizuku / Super Island 状态暴露给设置界面。 */
object ShizukuAccess : PrivilegedAccessReader {
    override val isSuperIslandSupported: Boolean
        get() = HyperIsland.isSupported()
    override fun hasRootAccess(): Boolean = RootPackageShell.hasRootAccess()
    override fun isShizukuRunning(): Boolean = ShizukuManager.isRunning()
    override fun hasShizukuPermission(): Boolean = ShizukuManager.hasPermission()
    override fun requestShizukuPermission(callback: (Boolean) -> Unit) = ShizukuManager.requestPermission(callback)
    override fun openShizuku(context: Context): Boolean = ShizukuManager.openShizuku(context)
    override fun readIsolationChain(
        uids: List<Int>
    ): com.suanran.dreambox.core.contract.IsolationChainSnapshot? =
        com.suanran.dreambox.runtime.service.root.RootPrivilegedActions.readIsolationChain()
}
