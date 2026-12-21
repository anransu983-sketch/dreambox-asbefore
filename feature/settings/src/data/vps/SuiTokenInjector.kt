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
import java.security.SecureRandom
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * s-ui API Token 自动注入器。
 *
 * s-ui（alireza0/s-ui）的 /apiv2 API 使用 token 认证，token 存在 SQLite 数据库中：
 * - 数据库文件：`/usr/local/s-ui/db/s-ui.db`
 * - 表名：`tokens`
 * - 字段：`id`（自增）、`desc`、`token`（32 位字母数字）、`expiry`（0=永不过期）、`user_id`
 *
 * 注入后需重启 s-ui 服务（token 在启动时加载到内存）。
 * 生成的 token 加密存于独立 MMKV（key: sui_token_<serverId>，enc:v1:，
 * 见 SecretCodec；存量明文读到即迁移），不打日志。
 * C-30：token 经 SSH stdin 传递，绝不拼进远端命令行（同机 ps 可见）；
 * 失败日志只记退出码与输出长度，不记远端输出（sqlite 报错可能回显 SQL）。
 */
class SuiTokenInjector(
    private val ssh: SshScriptRunner,
) {
    private val mmkv: MMKV by lazy { MMKV.mmkvWithID("vps_test") }

    companion object {
        const val SUI_DB_PATH = "/usr/local/s-ui/db/s-ui.db"
        private const val TOKEN_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        private const val TOKEN_LENGTH = 32
    }

    sealed interface Result {
        data class Ok(val token: String) : Result
        data class Err(val message: String) : Result
    }

    /**
     * 为 [server] 上的 s-ui 生成并注入 API token。
     * @return Ok(token) 或 Err(原因)。
     */
    suspend fun injectToken(server: VpsServer): Result = withContext(Dispatchers.IO) {
        // 1. 检查数据库文件是否存在
        val (checkExit, checkOut) = ssh.runAndCapture(
            server,
            "test -f $SUI_DB_PATH && echo EXISTS || echo MISSING",
        )
        if (checkExit != 0 || !checkOut.contains("EXISTS")) {
            return@withContext Result.Err("s-ui 数据库不存在（$SUI_DB_PATH），请先安装 s-ui")
        }

        // 2. 生成 32 位随机 token（格式与 s-ui 一致：A-Za-z0-9）
        val token = generateToken()

        // 3. 确保有可用的 SQLite 工具（优先 sqlite3 CLI，否则用 python3）
        val (toolExit, toolOut) = ssh.runAndCapture(
            server,
            "command -v sqlite3 >/dev/null 2>&1 && echo SQLITE3 || (python3 -c 'import sqlite3; print(\"PYSQLITE\")' 2>/dev/null || echo NONE)",
        )
        if (toolExit != 0) {
            return@withContext Result.Err("检查 SQLite 工具失败")
        }
        val useSqlite3 = when {
            toolOut.contains("SQLITE3") -> true
            toolOut.contains("PYSQLITE") -> false
            else -> {
                // 尝试安装 sqlite3
                val (aptExit, _) = ssh.runAndCapture(
                    server,
                    "apt-get update -qq && apt-get install -y -qq sqlite3",
                    timeoutMinutes = 5L,
                )
                if (aptExit != 0) {
                    return@withContext Result.Err("服务器缺少 sqlite3 且自动安装失败，请手动安装后重试")
                }
                true
            }
        }

        // 4. 插入 token 记录（expiry=0 永不过期，user_id 取第一个用户）。
        // C-30：token 只经 stdin 传，命令串里只有占位逻辑、无 token 本身。
        val (insertExit, insertOut) = ssh.runAndCapture(
            server,
            if (useSqlite3) sqlite3InsertCommand() else pythonInsertCommand(),
            stdin = token + "\n",
        )
        if (insertExit != 0) {
            // 远端输出可能回显含 token 的 SQL，只记退出码与长度。
            Timber.w(
                "SuiTokenInjector: insert failed exit=%d outputLen=%d",
                insertExit, insertOut.length,
            )
            return@withContext Result.Err("写入 token 失败（退出码 $insertExit），请确认 s-ui 数据库可写后重试")
        }

        // 5. 验证 token 已写入（同样 stdin 传 token，不进命令行）
        val (verifyExit, verifyOut) = ssh.runAndCapture(
            server,
            if (useSqlite3) sqlite3VerifyCommand() else pythonVerifyCommand(),
            stdin = token + "\n",
        )
        if (verifyExit != 0 || verifyOut.trim() != "1") {
            Timber.w(
                "SuiTokenInjector: verify failed exit=%d outputLen=%d",
                verifyExit, verifyOut.length,
            )
            return@withContext Result.Err("token 写入验证失败")
        }

        // 6. 重启 s-ui 使 token 生效（token 在启动时加载到内存）
        val (restartExit, _) = ssh.runAndCapture(
            server,
            "systemctl restart s-ui 2>/dev/null || service s-ui restart 2>/dev/null || (pkill -f 's-ui' ; sleep 2 ; /usr/local/s-ui/s-ui >/dev/null 2>&1 &)",
            timeoutMinutes = 1L,
        )
        // 重启命令的退出码不可靠（服务重启时连接可能断开），不强制检查
        if (restartExit != 0) {
            Timber.w("SuiTokenInjector: restart command exit=$restartExit (may be normal)")
        }

        // 7. 保存 token 到 MMKV
        saveToken(server.id, token)

        Result.Ok(token)
    }

    /**
     * 从 MMKV 获取某服务器的 token（可能为空）。
     * C-03：存量明文读到即加密回写迁移；迁移失败保留明文原值；
     * 密文解不开返回空且不覆盖原密文。
     */
    fun getToken(serverId: String): String {
        val key = "sui_token_$serverId"
        val raw = mmkv.decodeString(key).orEmpty()
        val decoded = SecretCodec.decodeStored(raw, "sui_token")
        if (decoded.wasPlaintext) {
            val encoded = SecretCodec.encodeStored(raw, "sui_token")
            if (encoded != raw) {
                runCatching { mmkv.encode(key, encoded) }
                    .onFailure {
                        Timber.w("SuiTokenInjector: token migration deferred (%s)", it.javaClass.simpleName)
                    }
            }
        }
        return decoded.plain.orEmpty()
    }

    /** 保存 token 到 MMKV（加密落盘，见 [SecretCodec]）。 */
    fun saveToken(serverId: String, token: String) {
        runCatching {
            mmkv.encode("sui_token_$serverId", SecretCodec.encodeStored(token, "sui_token"))
        }.onFailure {
            Timber.w("SuiTokenInjector: save token failed (%s)", it.javaClass.simpleName)
        }
    }

    private fun generateToken(): String {
        val random = SecureRandom()
        return (1..TOKEN_LENGTH)
            .map { TOKEN_CHARS[random.nextInt(TOKEN_CHARS.length)] }
            .joinToString("")
    }

    /**
     * C-30 远端命令构造：命令串固定、不含 token；token 由 stdin 第一行读入。
     * - sqlite3 路径：shell 内置 printf 把 token 填进 SQL 再经管道喂 sqlite3
     *   的 stdin，token 不出现在任何进程的 argv 里。token 由 [generateToken]
     *   生成、字符集恒为 [A-Za-z0-9]，填进 SQL 单引号内无注入面；
     *   printf 的格式串固定，token 只作 %s 参数，不会被当格式/选项解析。
     * - python3 路径：脚本在 -c 参数里（不含 token），token 从 stdin 读，
     *   SQL 用参数化绑定（? 占位），无拼接注入。
     */
    private fun sqlite3InsertCommand(): String =
        "IFS= read -r _dbx_t; " +
            "printf \"INSERT INTO tokens (desc, token, expiry, user_id) " +
            "VALUES ('dreambox-auto', '%s', 0, (SELECT id FROM users LIMIT 1));\\n\" \"\$_dbx_t\" " +
            "| sqlite3 $SUI_DB_PATH"

    private fun sqlite3VerifyCommand(): String =
        "IFS= read -r _dbx_t; " +
            "printf \"SELECT COUNT(*) FROM tokens WHERE token='%s';\\n\" \"\$_dbx_t\" " +
            "| sqlite3 $SUI_DB_PATH"

    private fun pythonInsertCommand(): String =
        "python3 -c 'import sys,sqlite3; " +
            "t=sys.stdin.read().strip(); " +
            "db=sqlite3.connect(\"$SUI_DB_PATH\"); " +
            "uid=db.execute(\"SELECT id FROM users LIMIT 1\").fetchone()[0]; " +
            "db.execute(\"INSERT INTO tokens (desc, token, expiry, user_id) VALUES (?, ?, 0, ?)\", " +
            "(\"dreambox-auto\", t, uid)); " +
            "db.commit()'"

    private fun pythonVerifyCommand(): String =
        "python3 -c 'import sys,sqlite3; " +
            "t=sys.stdin.read().strip(); " +
            "print(sqlite3.connect(\"$SUI_DB_PATH\")" +
            ".execute(\"SELECT COUNT(*) FROM tokens WHERE token=?\", (t,)).fetchone()[0])'"
}
