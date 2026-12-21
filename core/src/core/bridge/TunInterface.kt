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

package com.suanran.dreambox.core.bridge

import androidx.annotation.Keep

@Keep
interface TunInterface {
    /**
     * Protects [fd] from being routed back into the TUN (VpnService.protect).
     *
     * The return type must stay [Unit]: the Rust JNI layer resolves this exact
     * signature (`markSocket(I)V` in lib/native/rust/src/jni/mod.rs), the C
     * bridge callback is `void (*)(void *, int)`, and the Go side is
     * `func(fd int)` — changing it to Boolean on the Kotlin side alone would
     * make the JNI lookup fail and protect() would never be called at all.
     * Until the native chain is changed end-to-end to propagate a boolean
     * (Rust signature `(I)Z`, C `int` return, Go `func(fd int) bool` with the
     * dialer aborting/closing the socket on false), failures are surfaced by
     * the implementation via log + [com.suanran.dreambox.core.Clash.markSocketFailureCount].
     */
    fun markSocket(fd: Int)

    fun querySocketOwner(protocol: Int, source: String, target: String): String
}
