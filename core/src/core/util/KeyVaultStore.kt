package com.suanran.dreambox.core.util

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.io.File
import java.io.FileOutputStream
import timber.log.Timber
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import org.json.JSONArray
import org.json.JSONObject

/**
 * 密钥库（工具箱第 7 项的一半）。
 *
 * 条目存在 filesDir/toolbox/keyvault.json；每条的 secret 用 AndroidKeyStore
 * 里的 AES/GCM 密钥加密（Base64 存 iv + 密文），明文只在内存里出现，
 * 不写日志、不进事件、不随备份外泄（密钥在 KeyStore 里，换机/清数据即失效）。
 * 种类：订阅令牌 / SSH 密钥 / 节点凭证 / 其他。
 */
object KeyVaultStore {
    enum class Kind(val label: String) {
        SUBSCRIPTION("订阅令牌"),
        SSH("SSH 密钥"),
        NODE("节点凭证"),
        OTHER("其他"),
    }

    data class Entry(
        val id: String,
        val name: String,
        val kind: Kind,
        val secret: String, // 解密后的明文；列表页只用 id/name/kind
        val createdAtMillis: Long,
    )

    private const val FILE_NAME = "keyvault.json"
    private const val KEY_ALIAS = "dreambox_key_vault"
    private const val KEYSTORE = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"

    private fun file(filesDir: File): File = File(filesDir, "toolbox/$FILE_NAME")

    private fun getOrCreateKey(): SecretKey {
        val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
        ks.getKey(KEY_ALIAS, null)?.let { return it as SecretKey }
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
            init(spec)
        }.generateKey()
    }

    /** 明文 -> Base64(iv[12] + 密文)。 */
    fun encrypt(plain: String): String = encryptBytes(plain.toByteArray(Charsets.UTF_8))

    /** 字节 -> Base64(iv[12] + 密文)，供云通知凭据/配置快照等 core 内复用同一 KeyStore 密钥。 */
    fun encryptBytes(plain: ByteArray): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plain)
        val combined = ByteArray(iv.size + ct.size)
        iv.copyInto(combined)
        ct.copyInto(combined, iv.size)
        return Base64.encodeToString(combined, Base64.NO_WRAP)
    }

    fun decryptBytes(encoded: String): ByteArray? =
        runCatching {
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            require(combined.size > 12)
            val iv = combined.copyOfRange(0, 12)
            val ct = combined.copyOfRange(12, combined.size)
            val cipher = Cipher.getInstance(TRANSFORMATION)
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            cipher.doFinal(ct)
        }.getOrNull()

    /** Base64(iv + 密文) -> 明文；解不开返回 null（密钥丢了/换机）。 */
    fun decrypt(encoded: String): String? =
        decryptBytes(encoded)?.let { String(it, Charsets.UTF_8) }

    /** 列表（不解密 secret，只返回元数据；secret 字段为空串）。文件损坏时返回空表，
     *  但原文件已备份且 [hasCorruptPayload] 为 true，UI 应提示而非当作真空。 */
    fun listMeta(filesDir: File): List<Entry> =
        when (val result = readRawResult(filesDir)) {
            is ReadResult.Ok ->
                result.entries
                    .map { Entry(it.id, it.name, it.kind, "", it.createdAtMillis) }
                    .sortedByDescending { it.createdAtMillis }
            else -> emptyList()
        }

    fun reveal(filesDir: File, id: String): String? =
        when (val result = readRawResult(filesDir)) {
            is ReadResult.Ok -> result.entries.firstOrNull { it.id == id }?.let { decrypt(it.enc) }
            else -> null
        }

    /** TB-D6：密钥库文件是否存在但已损坏。true 时空表不可信，add/remove 会拒绝写入。 */
    fun hasCorruptPayload(filesDir: File): Boolean = readRawResult(filesDir) is ReadResult.Corrupt

    fun add(filesDir: File, name: String, kind: Kind, secret: String): Entry {
        val entry = Entry(
            id = java.util.UUID.randomUUID().toString(),
            name = name,
            kind = kind,
            secret = secret,
            createdAtMillis = System.currentTimeMillis(),
        )
        val entries = readRawOrThrow(filesDir).toMutableList()
        // 写盘前先加密：RawEntry.enc 永远是密文，writeRaw 不做任何明文/密文猜测。
        entries.add(RawEntry(entry.id, entry.name, entry.kind, encrypt(secret), entry.createdAtMillis))
        writeRaw(filesDir, entries)
        return entry
    }

    fun remove(filesDir: File, id: String) {
        writeRaw(filesDir, readRawOrThrow(filesDir).filter { it.id != id })
    }

    private data class RawEntry(val id: String, val name: String, val kind: Kind, val enc: String, val createdAtMillis: Long)

    /**
     * TB-D6 三态读取（参考 AppBindingStore）：区分文件不存在（真空）与损坏。
     * 旧 readRaw 损坏返空表，add/remove 随即整表写回，全部密钥永久丢失；
     * writeRaw 还吞异常假报成功。损坏时备份原文件、拒绝覆盖写并抛错。
     */
    private sealed interface ReadResult {
        data object Missing : ReadResult
        data class Ok(val entries: List<RawEntry>) : ReadResult
        data class Corrupt(val error: Throwable) : ReadResult
    }

    private fun readRawResult(filesDir: File): ReadResult {
        val f = file(filesDir)
        if (!f.isFile) return ReadResult.Missing
        return runCatching {
            val arr = JSONArray(f.readText())
            ReadResult.Ok(
                buildList {
                    for (i in 0 until arr.length()) {
                        val j = arr.getJSONObject(i)
                        add(
                            RawEntry(
                                id = j.optString("id"),
                                name = j.optString("name"),
                                kind = runCatching { Kind.valueOf(j.optString("kind", "OTHER")) }.getOrDefault(Kind.OTHER),
                                enc = j.optString("secret", ""),
                                createdAtMillis = j.optLong("createdAtMillis", 0L),
                            ),
                        )
                    }
                },
            )
        }.getOrElse { error ->
            Timber.e(error, "KeyVaultStore: $FILE_NAME unreadable/corrupt, refusing overwrite")
            backupCorruptFile(filesDir)
            ReadResult.Corrupt(error)
        }
    }

    private fun readRawOrThrow(filesDir: File): List<RawEntry> =
        when (val result = readRawResult(filesDir)) {
            is ReadResult.Ok -> result.entries
            ReadResult.Missing -> emptyList()
            is ReadResult.Corrupt ->
                throw IllegalStateException(
                    "密钥库文件已损坏（原文件已备份），拒绝覆盖写入以免丢失全部密钥",
                    result.error,
                )
        }

    private fun backupCorruptFile(filesDir: File) {
        runCatching {
            val source = file(filesDir)
            if (!source.isFile) return
            val bytes = source.readBytes()
            val backup = File(source.parentFile, "$FILE_NAME.corrupt.bak")
            if (backup.isFile && backup.readBytes().contentEquals(bytes)) return
            backup.writeBytes(bytes)
        }.onFailure { Timber.e(it, "KeyVaultStore: failed to back up corrupt payload") }
    }

    /** TB-D6：写盘失败抛错，不再吞异常；唯一 tmp + fsync + rename 校验。 */
    private fun writeRaw(filesDir: File, entries: List<RawEntry>) {
        val f = file(filesDir)
        f.parentFile?.mkdirs()
        val arr = JSONArray()
        entries.forEach { e ->
            arr.put(
                JSONObject().apply {
                    put("id", e.id)
                    put("name", e.name)
                    put("kind", e.kind.name)
                    put("secret", e.enc)
                    put("createdAtMillis", e.createdAtMillis)
                },
            )
        }
        val tmp = File(f.parentFile, "$FILE_NAME.${System.nanoTime()}.tmp")
        try {
            FileOutputStream(tmp).use { out ->
                out.write(arr.toString().toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            if (!tmp.renameTo(f)) {
                throw java.io.IOException("KeyVaultStore: rename $FILE_NAME failed")
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}
