/*
 * This file is part of YumeBox.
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

package com.suanran.dreambox.runtime.service.session.transport

import com.suanran.dreambox.core.model.OverrideSpec
import com.suanran.dreambox.core.model.tunnel.TunConfig
import com.suanran.dreambox.core.util.YamlCodec
import java.io.File

/**
 * Builds the built-in `tun:` fragment for Tun mode from the app-side `TunConfig`. The core opens
 * its OWN kernel TUN from this block (liboverride keeps it authoritative via the Rust `RunMode`
 * flag), so all geometry — interface, MTU, stack, auto-route/redirect, uid scoping — is chosen here
 * in the app.
 *
 * A partial `dns:` block flips `dns.enable` on and SUPPRESSES the compiler's full fake-ip injection
 * (`patch_static_runtime`); the compiler backfills the nameserver whenever this leaves DNS empty,
 * so Tun and VpnService resolve identically and the resolver is never left crippled.
 *
 * Delivered as an ordinary override, NOT a reserved one: "disable all overrides" empties the whole
 * chain including this (raw subscription then wins), by design. A plain `tun:` object flows through
 * liboverride's per-field merge and passes even keys outside the tun schema through untouched.
 */
object TunOverride {
    const val FILE_NAME = "__tun_override__.yaml"

    /**
     * The document itself is built by core ([TunConfig.overrideDocument], C-10): every
     * controlled tun/dns key is always emitted — empty lists as `[]`, `dns.ipv6` as an
     * explicit boolean, inapplicable fake-ip pools as `null` — so clearing a setting in
     * the app actually clears the subscription's residual value instead of leaving the
     * key absent for the per-field merge to keep. Merge semantics verified against the
     * Rust compiler (lib/native/rust patch/document.rs + schema/behavior.rs): list and
     * generic keys replace wholesale (`[]` clears), scalar keys replace (`false`/`null`
     * included); normalize does not strip nulls, so `fake-ip-range: null` reaches mihomo
     * as-is — whether mihomo accepts null there (and `include-android-user: []` as
     * "all users") still needs on-device verification.
     */
    fun buildYaml(config: TunConfig): String = YamlCodec.dumpMap(config.overrideDocument())

    /**
     * Writes the override YAML into `dir` and returns its `OverrideSpec` for the compile chain.
     *
     * Atomic via a uniquely named temp file in the same directory + rename: a concurrent compile
     * reading [FILE_NAME] (rapid reload superseding a spec build) must never observe a truncated
     * or half-written script. The temp name is unique per call so concurrent materialize calls do
     * not clobber each other's temp file; last rename wins, whole-file either way.
     */
    fun materialize(config: TunConfig, dir: File): OverrideSpec {
        dir.mkdirs()
        val file = File(dir, FILE_NAME)
        val temp =
            File(
                dir,
                "$FILE_NAME.tmp-${android.os.Process.myPid()}-${Thread.currentThread().id}-" +
                    System.nanoTime(),
            )
        try {
            temp.writeText(buildYaml(config))
            if (!temp.renameTo(file)) {
                // Rename within one directory should not fail; surface it instead of falling
                // back to a truncating writeText that reintroduces the race.
                throw java.io.IOException("Failed to atomically replace ${file.absolutePath}")
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
        return OverrideSpec(path = file.absolutePath, ext = "yaml")
    }
}
