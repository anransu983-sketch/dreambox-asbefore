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

package com.suanran.dreambox.feature.settings.data.vps

import com.suanran.dreambox.feature.settings.data.SecretCodec
import com.tencent.mmkv.MMKV
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import timber.log.Timber

/**
 * VPS 服务器仓库：服务器列表以 JSON 存于独立 MMKV。
 *
 * C-03：SSH 密码在 JSON 内以 enc:v1: 密文落盘（KeyVaultStore 的 KeyStore
 * 密钥，见 [SecretCodec]）；内存里的 [VpsServer.password] 仍是明文供 SSH
 * 登录。存量明文读到即加密回写迁移，迁移失败保留原明文不丢、下次读重试；
 * 密文解不开时原样保留密文（不清空、不二次加密），登录会失败但数据不毁。
 * 密码不打日志、不上报。
 */
class VpsTestRepository {
    private val mmkv: MMKV by lazy { MMKV.mmkvWithID("vps_test") }
    private val json = Json { ignoreUnknownKeys = true }

    private companion object {
        const val KEY_SERVERS = "servers"
    }

    suspend fun listServers(): List<VpsServer> = withContext(Dispatchers.IO) {
        runCatching {
            val stored = mmkv.decodeString(KEY_SERVERS)
                ?.takeIf { it.isNotBlank() }
                ?.let { json.decodeFromString<List<VpsServer>>(it) }
                .orEmpty()
            var needsMigration = false
            val servers = stored.map { server ->
                val decoded = SecretCodec.decodeStored(server.password, "vps_password")
                if (decoded.wasPlaintext) needsMigration = true
                // 解不开时保留原密文，避免下一次 persist 把它清掉/二次加密。
                server.copy(password = decoded.plain ?: server.password)
            }
            if (needsMigration) {
                // C-03 存量迁移：加密回写整表；persist 失败只记日志，
                // 明文原值仍在 MMKV 里不丢，下次读再重试。
                persist(servers)
            }
            servers
        }.onFailure { Timber.w("VpsTest: decode servers failed (%s)", it.javaClass.simpleName) }.getOrDefault(emptyList())
    }

    suspend fun saveServer(server: VpsServer) = withContext(Dispatchers.IO) {
        val list = listServers().toMutableList()
        val idx = list.indexOfFirst { it.id == server.id }
        if (idx >= 0) list[idx] = server else list.add(server)
        persist(list)
    }

    suspend fun deleteServer(id: String) = withContext(Dispatchers.IO) {
        persist(listServers().filterNot { it.id == id })
    }

    private fun persist(list: List<VpsServer>) {
        runCatching {
            val stored = list.map { server ->
                server.copy(password = SecretCodec.encodeStored(server.password, "vps_password"))
            }
            mmkv.encode(KEY_SERVERS, json.encodeToString(stored))
        }.onFailure { Timber.w("VpsTest: persist servers failed (%s)", it.javaClass.simpleName) }
    }
}
