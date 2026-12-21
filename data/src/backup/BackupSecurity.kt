package com.suanran.dreambox.data.backup

import com.suanran.dreambox.core.contract.BackupPasswordException
import com.suanran.dreambox.core.contract.BackupPasswordRequiredException
import com.suanran.dreambox.core.contract.BackupRestoreInspection
import com.suanran.dreambox.core.model.backup.BACKUP_FORMAT_VERSION
import com.suanran.dreambox.core.util.backup.BackupArchiveManager
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.UUID
import java.util.zip.ZipInputStream
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.CipherOutputStream
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json

/**
 * B-03/B-04/B-05：备份加密、恢复前检查与解压限额（数据层）。
 *
 * 加密格式 v1（口令派生密钥，旧明文 zip 仍可读）：
 *   magic "DBXBKP01" | version u8=1 | kdf u8=1(PBKDF2-HMAC-SHA256)
 *   | iterations u32be | saltLen u8 | salt | ivLen u8 | iv
 *   | AES-256-GCM 密文（AAD = 以上全部头字节，篡改头即解密失败）
 * 明文内容仍是原 zip（manifest.plaintext=false），因此解密后与旧格式同路。
 */

internal object BackupArchiveSecurity {
    private val MAGIC = "DBXBKP01".toByteArray(Charsets.US_ASCII)
    private const val FORMAT_VERSION = 1
    private const val KDF_PBKDF2_SHA256 = 1
    private const val PBKDF2_ITERATIONS = 310_000
    private const val MIN_ACCEPTED_ITERATIONS = 100_000
    private const val MAX_ACCEPTED_ITERATIONS = 2_000_000
    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val GCM_TAG_BITS = 128
    const val MIN_PASSWORD_LENGTH = 8

    // B-05 zip bomb 限额：绝对上限 + 可用空间检查，超限在写盘过程中即中止并清理。
    private const val MAX_ENTRIES = 50_000
    private const val MAX_TOTAL_UNCOMPRESSED = 2L * 1024 * 1024 * 1024
    private const val MAX_ENTRY_UNCOMPRESSED = 512L * 1024 * 1024
    private const val MAX_METADATA_BYTES = 16L * 1024 * 1024
    private const val MAX_ARCHIVE_BYTES = 2L * 1024 * 1024 * 1024 + 64L * 1024 * 1024
    private const val SPACE_RESERVE_BYTES = 64L * 1024 * 1024

    private val json = Json { ignoreUnknownKeys = true }

    fun requireStrongEnoughPassword(password: CharArray) {
        require(password.size >= MIN_PASSWORD_LENGTH) {
            "备份口令至少 $MIN_PASSWORD_LENGTH 位"
        }
    }

    /** 把明文 zip 文件加密写入 [output]。不关闭 [output]（调用方负责）。 */
    fun encryptArchive(zipFile: File, output: OutputStream, password: CharArray) {
        requireStrongEnoughPassword(password)
        val random = SecureRandom()
        val salt = ByteArray(SALT_BYTES).also(random::nextBytes)
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        val header = ByteBuffer.allocate(MAGIC.size + 1 + 1 + 4 + 1 + salt.size + 1 + iv.size)
            .put(MAGIC)
            .put(FORMAT_VERSION.toByte())
            .put(KDF_PBKDF2_SHA256.toByte())
            .putInt(PBKDF2_ITERATIONS)
            .put(salt.size.toByte()).put(salt)
            .put(iv.size.toByte()).put(iv)
            .array()
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(
                Cipher.ENCRYPT_MODE,
                deriveKey(password, salt, PBKDF2_ITERATIONS),
                GCMParameterSpec(GCM_TAG_BITS, iv),
            )
            updateAAD(header)
        }
        output.write(header)
        CipherOutputStream(output, cipher).use { encrypted ->
            zipFile.inputStream().use { it.copyTo(encrypted) }
        }
        output.flush()
    }

    /**
     * 把输入（加密包或旧明文 zip）落成明文 zip 临时文件。
     * 加密包在此完整解密并校验 GCM 标签，校验不过不进入解压/恢复。
     * @return true=输入为加密包
     */
    fun preparePlainZip(input: InputStream, password: CharArray?, targetZip: File): Boolean {
        val buffered = input.buffered()
        buffered.mark(MAGIC.size)
        val head = ByteArray(MAGIC.size)
        var read = 0
        while (read < head.size) {
            val n = buffered.read(head, read, head.size - read)
            if (n < 0) break
            read += n
        }
        val encrypted = read == MAGIC.size && head.contentEquals(MAGIC)
        targetZip.parentFile?.mkdirs()
        if (!encrypted) {
            buffered.reset()
            targetZip.outputStream().use { copyCapped(buffered, it, MAX_ARCHIVE_BYTES) }
            return false
        }
        if (password == null || password.isEmpty()) throw BackupPasswordRequiredException()
        // 头部剩余字段；AAD 需覆盖完整头，逐段读入并拼接。
        val rest = readHeaderRest(buffered)
        val header = head + rest.bytes
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(
                Cipher.DECRYPT_MODE,
                deriveKey(password, rest.salt, rest.iterations),
                GCMParameterSpec(GCM_TAG_BITS, rest.iv),
            )
            updateAAD(header)
        }
        try {
            CipherInputStream(buffered, cipher).use { decrypted ->
                targetZip.outputStream().use { copyCapped(decrypted, it, MAX_ARCHIVE_BYTES) }
            }
        } catch (error: Exception) {
            targetZip.delete()
            // AEADBadTagException 在 CipherInputStream 里常被包装成 IOException。
            if (error.causeChainHasBadTag()) throw BackupPasswordException()
            throw error
        }
        return true
    }

    private class HeaderRest(val bytes: ByteArray, val iterations: Int, val salt: ByteArray, val iv: ByteArray)

    private fun readHeaderRest(input: InputStream): HeaderRest {
        val sink = java.io.ByteArrayOutputStream()
        fun take(count: Int): ByteArray {
            val bytes = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val n = input.read(bytes, offset, count - offset)
                require(n >= 0) { "加密备份头不完整" }
                offset += n
            }
            sink.write(bytes)
            return bytes
        }
        val version = take(1)[0].toInt()
        require(version == FORMAT_VERSION) { "不支持的加密备份格式版本：$version" }
        val kdf = take(1)[0].toInt()
        require(kdf == KDF_PBKDF2_SHA256) { "不支持的备份密钥派生方式：$kdf" }
        val iterations = ByteBuffer.wrap(take(4)).int
        require(iterations in MIN_ACCEPTED_ITERATIONS..MAX_ACCEPTED_ITERATIONS) {
            "加密备份参数异常"
        }
        val saltLength = take(1)[0].toInt() and 0xFF
        require(saltLength in 16..64) { "加密备份参数异常" }
        val salt = take(saltLength)
        val ivLength = take(1)[0].toInt() and 0xFF
        require(ivLength in 12..16) { "加密备份参数异常" }
        val iv = take(ivLength)
        return HeaderRest(sink.toByteArray(), iterations, salt, iv)
    }

    private fun deriveKey(password: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val copy = password.copyOf()
        val spec = PBEKeySpec(copy, salt, iterations, 256)
        try {
            val encoded = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
                .generateSecret(spec).encoded
            return SecretKeySpec(encoded, "AES")
        } finally {
            spec.clearPassword()
            copy.fill('\u0000')
        }
    }

    private fun Throwable.causeChainHasBadTag(): Boolean {
        var current: Throwable? = this
        while (current != null) {
            if (current is javax.crypto.BadPaddingException) return true
            current = current.cause
        }
        return false
    }

    private fun copyCapped(input: InputStream, output: OutputStream, cap: Long) {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            total += n
            require(total <= cap) { "备份文件过大，已拒绝" }
            output.write(buffer, 0, n)
        }
    }

    /**
     * B-05：带限额解压（替代 core BackupArchiveManager.readArchive 的无限额实现；
     * core 不在本组可改区，故在数据层实现同结构解压）。
     * 只允许 manifest.json / payload.json / files/ 下条目，未知顶层条目直接拒绝，
     * 避免恢复时落入未预期的文件。zip-slip 沿用 canonical 前缀校验。
     */
    fun extractLimited(zipFile: File, targetDir: File): BackupArchiveManager.ExtractedBackup {
        targetDir.deleteRecursively()
        targetDir.mkdirs()
        val canonicalRoot = targetDir.canonicalFile
        val seen = HashSet<String>()
        var entries = 0
        var totalBytes = 0L
        try {
            ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    entries++
                    require(entries <= MAX_ENTRIES) { "备份条目过多，已拒绝" }
                    val name = entry.name.replace('\\', '/')
                    require(seen.add(name)) { "备份含重复条目，已拒绝" }
                    require(
                        name == "manifest.json" || name == "payload.json" ||
                            name.startsWith("files/")
                    ) { "备份含未知条目，已拒绝" }
                    val target = canonicalRoot.resolve(name).canonicalFile
                    require(
                        target.path == canonicalRoot.path ||
                            target.path.startsWith(canonicalRoot.path + File.separator)
                    ) { "备份含不安全路径，已拒绝" }
                    if (entry.isDirectory) {
                        target.mkdirs()
                    } else {
                        target.parentFile?.mkdirs()
                        val entryCap = if (name == "manifest.json" || name == "payload.json") {
                            MAX_METADATA_BYTES
                        } else {
                            MAX_ENTRY_UNCOMPRESSED
                        }
                        var entryBytes = 0L
                        target.outputStream().use { output ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val n = zip.read(buffer)
                                if (n < 0) break
                                entryBytes += n
                                totalBytes += n
                                require(entryBytes <= entryCap) { "备份单文件过大，已拒绝" }
                                require(totalBytes <= MAX_TOTAL_UNCOMPRESSED) {
                                    "备份解压总量过大，已拒绝"
                                }
                                // usableSpace 随写入递减；剩余空间逼近保留量即中止，
                                // 避免解压填满存储后连回滚包都写不进去（B-05）。
                                val usable = targetDir.usableSpace
                                require(usable <= 0 || usable > SPACE_RESERVE_BYTES) {
                                    "存储空间不足，已拒绝恢复"
                                }
                                output.write(buffer, 0, n)
                            }
                        }
                    }
                    zip.closeEntry()
                }
            }
        } catch (error: Exception) {
            targetDir.deleteRecursively()
            throw error
        }
        val manifestFile = targetDir.resolve("manifest.json")
        val payloadFile = targetDir.resolve("payload.json")
        require(manifestFile.isFile) { "备份缺少 manifest" }
        require(payloadFile.isFile) { "备份缺少 payload" }
        val manifest = json.decodeFromString(
            com.suanran.dreambox.core.model.backup.BackupManifest.serializer(),
            manifestFile.readText(),
        )
        val payload = json.decodeFromString(
            com.suanran.dreambox.core.model.backup.BackupPayload.serializer(),
            payloadFile.readText(),
        )
        return BackupArchiveManager.ExtractedBackup(targetDir, manifest, payload)
    }

    /**
     * B-04：恢复前校验 + 敏感项清单。校验失败抛 IllegalArgumentException（消息不含密钥/链接原文）。
     * appId 为空不再放行；UUID/端口等在停运行时之前先验，避免半恢复才抛错。
     */
    fun inspect(
        extracted: BackupArchiveManager.ExtractedBackup,
        encrypted: Boolean,
        expectedAppId: String,
    ): BackupRestoreInspection {
        val manifest = extracted.manifest
        val payload = extracted.payload
        require(manifest.appId.isNotBlank() && manifest.appId == expectedAppId) {
            "该备份不属于本应用，已拒绝恢复"
        }
        require(manifest.formatVersion in 1..BACKUP_FORMAT_VERSION) {
            "备份格式版本 ${manifest.formatVersion} 不受支持"
        }
        payload.profiles.imported.forEach { profile ->
            require(runCatching { UUID.fromString(profile.uuid) }.isSuccess) {
                "备份含非法配置标识，已拒绝恢复"
            }
        }
        payload.profiles.profileOrder.forEach { id ->
            require(runCatching { UUID.fromString(id) }.isSuccess) {
                "备份含非法配置顺序标识，已拒绝恢复"
            }
        }
        payload.service.activeProfile?.let { id ->
            require(runCatching { UUID.fromString(id) }.isSuccess) {
                "备份含非法活动配置标识，已拒绝恢复"
            }
        }
        require(payload.featureSettings.backendPort in 1..65535) { "备份含非法后端端口" }
        require(payload.featureSettings.frontendPort in 1..65535) { "备份含非法前端端口" }
        payload.remoteController.backends.forEach { backend ->
            require(backend.port in 1..65535 && backend.host.isNotBlank()) {
                "备份含非法远程控制器后端"
            }
        }

        val sensitive = mutableListOf<String>()
        fun dirItem(dir: File, label: String) {
            if (!dir.isDirectory) return
            val count = dir.walkTopDown().count { it.isFile }
            if (count > 0) sensitive += "$label（$count 个文件）"
        }
        dirItem(extracted.packsDir, "功能包代码与数据")
        dirItem(extracted.overridesDir, "覆写与脚本")
        dirItem(extracted.sshttyDataDir, "SSH 终端数据（含服务器凭据）")
        dirItem(extracted.webdavDataDir, "WebDAV 功能包数据")
        dirItem(extracted.subStoreDataDir, "Sub-Store 数据")
        dirItem(extracted.importedDir, "配置文件（含节点凭据）")
        if (payload.profiles.imported.any { it.source.isNotBlank() }) {
            sensitive += "订阅链接（可能含凭据）"
        }
        if (payload.profiles.imported.any { it.ageSecretKey.isNotBlank() }) {
            sensitive += "Age 私钥"
        }
        if (payload.webDav.password.isNotBlank() || payload.webDav.account.isNotBlank()) {
            sensitive += "WebDAV 账号与密码"
        }
        if (payload.remoteController.backends.isNotEmpty()) {
            sensitive += "远程控制器后端（含密钥）" +
                if (payload.remoteController.controllerEnabled) "，且恢复后启用" else ""
        }
        if (payload.featureSettings.allowLanAccess) {
            sensitive += "局域网访问开关（恢复后开启）"
        }

        val warnings = mutableListOf<String>()
        if (!encrypted) {
            warnings += "旧明文备份：无加密、无完整性校验，请确认来源可信"
            if (!manifest.plaintext) warnings += "manifest 标记与实际明文内容不一致"
        } else if (manifest.plaintext) {
            warnings += "manifest 标记为明文但外层已加密，按加密包处理"
        }
        if (payload.webDav.url.isNotBlank() &&
            !payload.webDav.url.trim().startsWith("https://", ignoreCase = true)
        ) {
            warnings += "备份中的 WebDAV 地址不是 HTTPS，恢复后将被拒绝使用，请改用 https 地址"
        }
        val unknownIncludes = manifest.includes.filterNot { it in KNOWN_INCLUDES }
        if (unknownIncludes.isNotEmpty()) {
            warnings += "备份含本版本未知的组成部分，将被忽略：${unknownIncludes.joinToString("、")}"
        }
        return BackupRestoreInspection(
            encrypted = encrypted,
            appId = manifest.appId,
            appVersion = manifest.appVersion,
            createdAt = manifest.createdAt,
            sensitiveItems = sensitive,
            warnings = warnings,
        )
    }

    private val KNOWN_INCLUDES = setOf(
        "settings", "network_settings", "feature_settings", "proxy_display",
        "remote_controller", "profiles", "active_profile", "overrides",
        "substore_data", "moe_wallpaper", "packs", "sshtty_data",
        "webdav_data", "sect_state",
    )
}
