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

import com.suanran.dreambox.core.model.OverrideSpec
import com.suanran.dreambox.core.util.AppBindingStore
import com.suanran.dreambox.core.util.YamlCodec
import com.suanran.dreambox.runtime.service.config.ServiceStore
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 生成mihomo核心使用的eBPF监听器覆盖YAML。
 *
 * 当应用进入eBPF模式时，基础eBPF监听器（`模式：本地`，cgroup数据平面）**始终**被注入，这是拦截本地流量的机制。
 * 当启用 `bypassCn` 时，会附加一个可选的中国绕过规则提供者。
 *
 * 原生eBPF监听器是mihomo进程本身的一部分——无独立桥接。
 */
object EbpfOverride {
    const val FILE_NAME = "__ebpf_override__.yaml"
    private const val LISTENER_NAME = "ebpf-in"
    private const val CN_PROVIDER_NAME = "CN-IP"
    private const val CN_PROVIDER_URL =
        "https://github.com/MetaCubeX/meta-rules-dat/raw/meta/geo/geoip/cn.mrs"
    /**
     * @param bypassCn 是否要附加一个国内IP绕过规则提供者
     * @param includeUid 要专门拦截的UID列表（AcceptSelected）；留空表示未设置
     * @param excludeUid 要跳过的UID列表（RejectSelected）；留空表示未设置
     * @param bypassPrivateAddress 私网地址是否绕过eBPF拦截（D-31：原先写死
     * true，私网/LAN DNS直连）。null = materialize时按用户设置
     * bypassPrivateNetwork 与隔离状态推导（隔离激活强制false）；
     * buildYaml直接调用且为null时按false处理（fail-closed）。
     */
    data class Config(
        val bypassCn: Boolean,
        val includeUid: List<Int> = emptyList(),
        val excludeUid: List<Int> = emptyList(),
        val bypassPrivateAddress: Boolean? = null,
    )

    fun buildYaml(config: Config, providerPath: String?): String {
        // D-31: include+exclude 同时非空时原先静默丢弃exclude。核心对两者
        // 的优先级未经真机验证，不把语义押在核心上：先做集合相减得到
        // 有效include，只发有效列表。若相减后为空，意图是“谁都不拦截”，
        // 而空include-uid在mihomo里是“不限”（全拦截），与意图相反——
        // 直接失败（fail-closed）而不是生成全拦截或全放行配置。
        val effectiveIncludeUid =
            if (config.includeUid.isNotEmpty() && config.excludeUid.isNotEmpty()) {
                val subtracted = config.includeUid.distinct() - config.excludeUid.toSet()
                check(subtracted.isNotEmpty()) {
                    "eBPF includeUid ${config.includeUid} is fully excluded by " +
                        "excludeUid ${config.excludeUid}; refusing to emit an empty " +
                        "include-uid (which mihomo treats as unlimited)"
                }
                subtracted.sorted()
            } else {
                config.includeUid.distinct().sorted()
            }
        val localSection = linkedMapOf<String, Any?>(
            "data-plane" to "cgroup",
            "dns-mode" to "hijack",
            "ipv6" to true,
            "bypass-private-address" to (config.bypassPrivateAddress ?: false),
        )
        if (effectiveIncludeUid.isNotEmpty()) {
            localSection["include-uid"] = effectiveIncludeUid
        } else if (config.excludeUid.isNotEmpty()) {
            localSection["exclude-uid"] = config.excludeUid.distinct().sorted()
        }
        val listener = linkedMapOf<String, Any?>(
            "name" to LISTENER_NAME,
            "type" to "ebpf",
            "mode" to "local",
            "network" to listOf("tcp", "udp"),
            "local" to localSection,
        )
        if (config.bypassCn) {
            listener["bypass-rule-set"] = listOf(CN_PROVIDER_NAME)
        }
        val override = linkedMapOf<String, Any?>(
            "listeners+" to listOf(listener),
        )
        if (config.bypassCn && providerPath != null) {
            override["rule-providers-merge"] = linkedMapOf(
                CN_PROVIDER_NAME to linkedMapOf<String, Any?>(
                    "type" to "http",
                    "behavior" to "ipcidr",
                    "format" to "mrs",
                    "interval" to 86400,
                    "path" to providerPath,
                    "url" to CN_PROVIDER_URL,
                ),
            )
        }
        return YamlCodec.dumpMap(override)
    }

    /** 始终返回非空的 [OverrideSpec] —— 在eBPF模式下，eBPF监听器是必需的。 */
    fun materialize(config: Config, dir: File, log: ((String) -> Unit)? = null): OverrideSpec {
        check(dir.mkdirs() || dir.isDirectory) { "eBPF override dir not writable: $dir" }
        val effectiveConfig =
            if (config.bypassPrivateAddress != null) {
                config
            } else {
                config.copy(bypassPrivateAddress = resolveBypassPrivateAddress(dir, log))
            }
        if (effectiveConfig.bypassPrivateAddress == true) {
            log?.invoke(
                "eBPF: bypass-private-address=true (user bypassPrivateNetwork); " +
                    "private/LAN destinations incl. LAN DNS bypass interception",
            )
        }
        if (config.includeUid.isNotEmpty() && config.excludeUid.isNotEmpty()) {
            log?.invoke(
                "eBPF: includeUid and excludeUid both set; excludeUid subtracted " +
                    "from includeUid instead of being dropped",
            )
        }
        val file = File(dir, FILE_NAME)
        val providerPath = if (config.bypassCn) {
            val providerFile = File(dir, "rule_provider/cn-ip.mrs")
            providerFile.parentFile?.mkdirs()
            // D-31: an existing half-downloaded/empty/corrupt file used to
            // suppress re-download forever via exists(). Only a plausible
            // provider file counts as present.
            if (!isPlausibleProviderFile(providerFile)) {
                if (providerFile.exists()) {
                    log?.invoke(
                        "eBPF CN bypass: existing cn-ip.mrs implausible " +
                            "(${providerFile.length()} bytes); deleting and re-downloading",
                    )
                    // A corrupt stub left in place would be loaded (or fail
                    // loading) by mihomo; absence lets its http provider fetch.
                    if (!providerFile.delete()) {
                        log?.invoke("eBPF CN bypass: could not delete implausible cn-ip.mrs")
                    }
                }
                preDownloadCnProvider(providerFile, log)
            }
            providerFile.absolutePath
        } else {
            null
        }
        writeAtomically(file, buildYaml(effectiveConfig, providerPath))
        return OverrideSpec(path = file.absolutePath, ext = "yaml")
    }

    /**
     * D-31: bypass-private-address follows the user's bypassPrivateNetwork
     * setting, forced off while isolation is active (bound apps must not
     * reach LAN/private DNS directly) or the binding store is corrupt
     * (bound set unknown). [dir] is the profile dir
     * (filesDir/imported/<uuid>), so filesDir is two levels up; if the
     * binding file is not found there, isolation is treated as unknown and
     * bypass stays off (fail-closed) rather than assumed absent.
     */
    private fun resolveBypassPrivateAddress(dir: File, log: ((String) -> Unit)?): Boolean {
        val filesDir =
            dir.parentFile?.takeIf { it.name == "imported" }?.parentFile
        val isolationActive =
            if (filesDir == null) {
                log?.invoke("eBPF: cannot locate filesDir from $dir; bypass-private-address forced off")
                true
            } else {
                AppBindingStore.hasCorruptPayload(filesDir) ||
                    AppBindingStore.load(filesDir).any { it.enabled }
            }
        if (isolationActive) {
            log?.invoke(
                "eBPF: isolation active (or binding store corrupt); " +
                    "bypass-private-address forced off",
            )
            return false
        }
        return runCatching { ServiceStore().bypassPrivateNetwork }
            .onFailure { e ->
                log?.invoke("eBPF: reading bypassPrivateNetwork failed (${e.message}); forcing off")
            }
            .getOrDefault(false)
    }

    private fun isPlausibleProviderFile(file: File): Boolean {
        if (!file.isFile) return false
        val length = file.length()
        if (length < CN_PROVIDER_MIN_BYTES || length > CN_PROVIDER_MAX_BYTES) return false
        // An HTML error page saved by a failed download is not an .mrs.
        val head = ByteArray(1)
        val read =
            runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(-1)
        return read == 1 && head[0] != '<'.code.toByte()
    }

    /**
     * D-31: capped, validated, atomic download. Bytes land in a temp file in
     * the same directory and are renamed over the target only after the full
     * body arrived within [CN_PROVIDER_MAX_BYTES] and passed the plausibility
     * check; any failure deletes the temp and leaves a previous target (or
     * its absence, for mihomo's own http provider fetch) untouched instead of
     * leaving a half-written file that exists() then treats as done.
     */
    private fun preDownloadCnProvider(target: File, log: ((String) -> Unit)?) {
        log?.invoke("eBPF CN bypass: downloading cn-ip.mrs from $CN_PROVIDER_URL")
        val parent = target.parentFile
        if (parent == null || !(parent.mkdirs() || parent.isDirectory)) {
            log?.invoke("eBPF CN bypass: provider dir not writable: $parent")
            return
        }
        val temp =
            File(
                parent,
                target.name + ".tmp-" + android.os.Process.myPid() + "-" + System.nanoTime(),
            )
        var conn: HttpURLConnection? = null
        try {
            conn = URL(CN_PROVIDER_URL).openConnection() as HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 30_000
            conn.instanceFollowRedirects = true
            conn.connect()
            if (conn.responseCode != 200) {
                log?.invoke("eBPF CN bypass: download failed with HTTP ${conn.responseCode}")
                return
            }
            val declaredLength = conn.contentLengthLong
            if (declaredLength > CN_PROVIDER_MAX_BYTES) {
                log?.invoke(
                    "eBPF CN bypass: download rejected, declared $declaredLength bytes " +
                        "exceeds cap $CN_PROVIDER_MAX_BYTES",
                )
                return
            }
            var total = 0L
            conn.inputStream.use { input ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        check(total <= CN_PROVIDER_MAX_BYTES) {
                            "cn-ip.mrs exceeds cap $CN_PROVIDER_MAX_BYTES bytes"
                        }
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                    output.fd.sync()
                }
            }
            check(total >= CN_PROVIDER_MIN_BYTES) {
                "cn-ip.mrs too small: $total bytes (min $CN_PROVIDER_MIN_BYTES)"
            }
            if (declaredLength >= 0) {
                check(total == declaredLength) {
                    "cn-ip.mrs truncated: got $total of $declaredLength bytes"
                }
            }
            check(isPlausibleProviderFile(temp)) { "cn-ip.mrs failed plausibility check" }
            check(temp.renameTo(target)) { "cannot move downloaded cn-ip.mrs into place" }
            log?.invoke("eBPF CN bypass: cn-ip.mrs downloaded ($total bytes)")
        } catch (e: Exception) {
            log?.invoke(
                "eBPF CN bypass: download failed — ${e.message}. " +
                    "No partial file kept; mihomo will retry at runtime.",
            )
        } finally {
            conn?.disconnect()
            if (temp.exists()) temp.delete()
        }
    }

    /** Temp file in the same directory + rename, so a concurrent compile never reads a torn YAML. */
    private fun writeAtomically(file: File, content: String) {
        val parent = file.parentFile
        check(parent != null && (parent.mkdirs() || parent.isDirectory)) {
            "eBPF override dir not writable: $parent"
        }
        val temp =
            File(
                parent,
                file.name + ".tmp-" + android.os.Process.myPid() + "-" +
                    Thread.currentThread().id + "-" + System.nanoTime(),
            )
        try {
            FileOutputStream(temp).use { output ->
                output.write(content.toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
            check(temp.renameTo(file)) { "cannot move eBPF override into place: $file" }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    // cn.mrs is a compact binary prefix set (order of 100 KiB); the cap is a
    // generous ceiling against a runaway/HTML/error body, the floor rejects
    // empty/truncated stubs. Neither is a format check: mihomo validates the
    // .mrs structure itself on load.
    private const val CN_PROVIDER_MIN_BYTES = 1024L
    private const val CN_PROVIDER_MAX_BYTES = 16L * 1024 * 1024
}

//** 用于升级迁移的遗留网桥状态清理。 */
object EbpfBridgeMigration {
    private const val STORE_ID = "ebpf_bridge_state"
    //** 移除由启动独立 eBPF 桥接的版本写入的状态 */
    fun clearLegacyBridgeState() {
        runCatching {
            val store = com.tencent.mmkv.MMKV.mmkvWithID(STORE_ID, com.tencent.mmkv.MMKV.MULTI_PROCESS_MODE)
            store.removeValueForKey("bridge_pid")
            store.removeValueForKey("bridge_start_time_ticks")
            store.removeValueForKey("bridge_cgroup_path")
        }
    }
}
