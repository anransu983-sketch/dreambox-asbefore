package com.suanran.dreambox.feature.settings.data

import com.suanran.dreambox.core.util.KeyVaultStore
import timber.log.Timber

/**
 * C-03：feature/settings 侧密钥的落盘编解码，与 data 层
 * MMKVPreference.encryptedStrFlow 同格式：`enc:v1:<Base64(iv+密文)>`，
 * 密钥同为 KeyVaultStore 的 AndroidKeyStore AES-GCM 密钥。
 *
 * 兼容策略（与 data 层一致）：
 * - 存量明文可读，调用方读到 [Decoded.wasPlaintext] 应加密回写完成迁移；
 *   迁移/加密失败时保留并返回原明文，绝不丢值，下次读再重试。
 * - 已加密但解不开（换机/清数据丢密钥）：[Decoded.plain] 为 null 且
 *   [Decoded.decryptFailed] 为 true，调用方不得覆盖/清空原密文。
 * - 新写入加密不可用时回落明文（只记日志、不带值），避免用户刚填的
 *   密钥因 KeyStore 故障直接丢失；下次读会再尝试迁移。
 * 密钥明文绝不进日志：这里只记 tag 名。
 */
internal object SecretCodec {
    const val PREFIX = "enc:v1:"

    data class Decoded(
        /** 解出的明文；解不开时为 null。 */
        val plain: String?,
        /** 原值是存量明文（非空且无加密前缀），读后应迁移回写。 */
        val wasPlaintext: Boolean = false,
        /** 原值是密文但解不开，原密文必须原样保留。 */
        val decryptFailed: Boolean = false,
    )

    fun isEncrypted(raw: String): Boolean = raw.startsWith(PREFIX)

    /** 明文 -> 落盘形式。空串原样；已是密文原样（幂等，防解不开的密文被二次加密）。 */
    fun encodeStored(plain: String, tag: String): String {
        if (plain.isEmpty() || isEncrypted(plain)) return plain
        return runCatching { PREFIX + KeyVaultStore.encrypt(plain) }
            .getOrElse { error ->
                Timber.w(error, "SecretCodec: encryption unavailable for %s; storing plaintext fallback", tag)
                plain
            }
    }

    /** 落盘形式 -> 明文。明文原样返回并标记待迁移；密文解不开返回 null。 */
    fun decodeStored(raw: String, tag: String): Decoded {
        if (raw.isEmpty()) return Decoded(plain = "")
        if (!isEncrypted(raw)) return Decoded(plain = raw, wasPlaintext = true)
        val plain = KeyVaultStore.decrypt(raw.removePrefix(PREFIX))
        if (plain == null) {
            Timber.w("SecretCodec: cannot decrypt secret for %s; keeping ciphertext", tag)
            return Decoded(plain = null, decryptFailed = true)
        }
        return Decoded(plain = plain)
    }
}
