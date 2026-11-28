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
 * Copyright (c) YumeYucca 2025 - Present
 * Based on YumeBox by YumeYucca
 *
 */

package com.suanran.dreambox.core.util

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

/**
 * One app-to-node isolation binding: traffic from [packageName] is pinned to the outbound node
 * named [nodeName] and fails closed (no fallback to another node or DIRECT) when that node is
 * unreachable or absent from the active profile. See AppBindingOverride in the runtime service
 * for how the pin is compiled into PROCESS-NAME rules.
 *
 * Bindings are global, not per-profile, on purpose: the point of the feature is that the bound
 * app only ever leaves through its designated node. If the user switches to a profile that does
 * not contain [nodeName], the binding compiles to REJECT instead of silently following the new
 * profile's routing.
 */
data class AppBinding(
    val packageName: String,
    val appLabel: String,
    val nodeName: String,
    val enabled: Boolean = true,
    /**
     * Environment baseline captured when the binding was created: the bound node's endpoint
     * fingerprint (`host|port|type`, host/type lowercased), the IP that host resolved to, and
     * that IP's ASN. Any later drift in these is an environment change and trips the guard.
     * Empty fields mean "not captured" and disable the corresponding check.
     */
    val baselineEndpoint: String = "",
    val baselineIp: String = "",
    val baselineAsn: String = "",
    /** 真实出口基线（经绑定节点探针测得）；为空时由监视器首次成功探针时采纳。 */
    val baselineExitIp: String = "",
    val baselineExitAsn: String = "",
    /** True once the environment drifted from the baseline; the binding compiles to REJECT until the user confirms the new environment. */
    val guardTripped: Boolean = false,
    val observedIp: String = "",
    val observedAsn: String = "",
)

/**
 * Global store for [AppBinding]s, kept as `app-bindings.json` in the app files directory so both
 * the UI process (proxy page) and the runtime service process (config compilation) read the same
 * file, mirroring how [NodeVisibilityStore] shares state through the profile directory.
 */
object AppBindingStore {
    const val FILE_NAME = "app-bindings.json"

    private val PACKAGE_NAME_REGEX = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")

    @Serializable
    private data class Payload(
        val bindings: List<Entry> = emptyList(),
    )

    @Serializable
    private data class Entry(
        val packageName: String = "",
        val appLabel: String = "",
        val nodeName: String = "",
        val enabled: Boolean = true,
        val baselineEndpoint: String = "",
        val baselineIp: String = "",
        val baselineAsn: String = "",
        val baselineExitIp: String = "",
        val baselineExitAsn: String = "",
        val guardTripped: Boolean = false,
        val observedIp: String = "",
        val observedAsn: String = "",
    )

    private val json = Json { ignoreUnknownKeys = true }

    fun isValidPackageName(packageName: String): Boolean =
        PACKAGE_NAME_REGEX.matches(packageName.trim())

    fun load(filesDir: File): List<AppBinding> {
        val file = filesDir.resolve(FILE_NAME)
        if (!file.isFile) return emptyList()
        return runCatching {
                val payload = json.decodeFromString(Payload.serializer(), file.readText())
                sanitize(
                    payload.bindings.map {
                        AppBinding(
                            packageName = it.packageName.trim(),
                            appLabel = it.appLabel.trim(),
                            nodeName = it.nodeName.trim(),
                            enabled = it.enabled,
                            baselineEndpoint = it.baselineEndpoint.trim(),
                            baselineIp = it.baselineIp.trim(),
                            baselineAsn = it.baselineAsn.trim(),
                            baselineExitIp = it.baselineExitIp.trim(),
                            baselineExitAsn = it.baselineExitAsn.trim(),
                            guardTripped = it.guardTripped,
                            observedIp = it.observedIp.trim(),
                            observedAsn = it.observedAsn.trim(),
                        )
                    },
                )
            }
            .getOrDefault(emptyList())
    }

    fun save(filesDir: File, bindings: List<AppBinding>) {
        filesDir.mkdirs()
        val payload =
            Payload(
                bindings =
                    sanitize(bindings).map {
                        Entry(
                            packageName = it.packageName,
                            appLabel = it.appLabel,
                            nodeName = it.nodeName,
                            enabled = it.enabled,
                            baselineEndpoint = it.baselineEndpoint,
                            baselineIp = it.baselineIp,
                            baselineAsn = it.baselineAsn,
                            baselineExitIp = it.baselineExitIp,
                            baselineExitAsn = it.baselineExitAsn,
                            guardTripped = it.guardTripped,
                            observedIp = it.observedIp,
                            observedAsn = it.observedAsn,
                        )
                    },
            )
        val text = json.encodeToString(Payload.serializer(), payload)
        val target = filesDir.resolve(FILE_NAME)
        val tmp = filesDir.resolve("$FILE_NAME.tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(target)) {
            target.writeText(text)
            tmp.delete()
        }
    }

    /**
     * Drops malformed entries and keeps at most one binding per package (the last one wins, so a
     * rebind replaces the old pin). Package names end up inside PROCESS-NAME rule strings, so
     * anything outside the package-name charset is rejected here rather than at rule compile time.
     */
    private fun sanitize(bindings: List<AppBinding>): List<AppBinding> =
        bindings
            .filter { isValidPackageName(it.packageName) && it.nodeName.isNotBlank() }
            .associateBy { it.packageName }
            .values
            .sortedBy { it.packageName }
}
