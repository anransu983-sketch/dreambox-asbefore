package com.suanran.dreambox.feature.settings.presentation.util

import android.content.Context
import com.suanran.dreambox.core.contract.BackupDataSource
import com.suanran.dreambox.core.contract.BackupRestoreInspection
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.time.format.DateTimeFormatter
import java.time.ZonedDateTime
import java.util.Base64
import java.util.Locale
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory

data class MetaWebDavConfig(
    val url: String,
    val account: String,
    val password: String,
    val directory: String,
) {
    /** 配置是否填齐（不含协议校验；协议问题见 [validationError]，需给用户明确报错）。 */
    fun isValid(): Boolean {
        return url.isNotBlank() && account.isNotBlank() && password.isNotBlank()
    }

    /**
     * B-02：WebDAV 只允许 HTTPS。存量 http 配置返回明确错误文案，
     * 调用方应在发起连接前展示，而不是静默失败或明文传输凭据与备份。
     */
    fun validationError(): String? {
        if (!isValid()) return "WebDAV 未配置完整"
        val uri = runCatching { URI(url.trim()) }.getOrNull()
            ?: return "WebDAV 地址格式不正确"
        if (!uri.scheme.equals("https", ignoreCase = true)) {
            return "WebDAV 仅支持 HTTPS 地址（当前为 ${uri.scheme ?: "未知协议"}），" +
                "为避免账号密码与备份明文传输，请把地址改为 https:// 后重试"
        }
        if (uri.host.isNullOrBlank()) return "WebDAV 地址缺少主机名"
        if (uri.userInfo != null) return "WebDAV 地址中不要内嵌账号密码，请填到账号/密码栏"
        return null
    }

    fun normalizedRootUrl(): String {
        val base = url.trim().removeSuffix("/")
        val dir = directory.trim().trim('/').takeIf { it.isNotBlank() }
        val merged = if (dir == null) base else "$base/$dir"
        return "$merged/"
    }
}

internal data class MetaWebDavBackupFile(
    val name: String,
    val lastModified: Long,
)

internal object MetaWebDavBackup {
    private const val TEMP_DOWNLOAD_NAME = "meta_webdav_restore.zip"
    private const val EMPTY_XML = "<?xml version=\"1.0\"?><propfind xmlns=\"DAV:\"><prop><displayname/><getlastmodified/><resourcetype/></prop></propfind>"

    suspend fun test(config: MetaWebDavConfig): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            config.validationError()?.let { throw IllegalStateException(it) }
            val client = WebDavClient(config)
            runCatching { client.ensureRootDirectory() }
            client.listBackups()
            Unit
        }
    }

    /**
     * B-03：WebDAV 上传一律口令加密后再传（云端不落明文备份）。
     * [password] 由调用方持有并负责用后清零；至少 8 位由数据层校验。
     */
    suspend fun backup(
        context: Context,
        config: MetaWebDavConfig,
        repository: BackupDataSource,
        password: CharArray,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            config.validationError()?.let { throw IllegalStateException(it) }
            val client = WebDavClient(config)
            client.ensureRootDirectory()
            val tempFile = File(context.cacheDir, repository.defaultBackupFileName())
            try {
                tempFile.outputStream().use { repository.exportEncryptedBackup(it, password) }
                client.uploadBackup(tempFile)
                tempFile.name
            } finally {
                tempFile.delete()
            }
        }
    }

    /**
     * B-04：只下载最新备份并 inspect（不恢复），供 UI 展示敏感清单/明文警告。
     * 加密包需传 [password]；异常（口令必需/口令错误/校验失败）原样以 Result.failure 返回，
     * 调用方按异常类型弹口令框或报错。确认后调 [restoreLatest]（会重新下载）。
     */
    suspend fun inspectLatest(
        context: Context,
        config: MetaWebDavConfig,
        repository: BackupDataSource,
        password: CharArray?,
    ): Result<Pair<String, BackupRestoreInspection>> = withContext(Dispatchers.IO) {
        runCatching {
            config.validationError()?.let { throw IllegalStateException(it) }
            val client = WebDavClient(config)
            client.ensureRootDirectory()
            val latest = client.listBackups().maxByOrNull { it.lastModified }
                ?: throw IllegalStateException("no remote backup found")
            val tempFile = File(context.cacheDir, TEMP_DOWNLOAD_NAME)
            try {
                client.downloadBackup(latest.name, tempFile)
                val inspection = tempFile.inputStream().use {
                    repository.inspectBackup(it, password)
                }
                latest.name to inspection
            } finally {
                tempFile.delete()
            }
        }
    }

    /**
     * 下载最新备份并恢复。须先经 [inspectLatest] 展示清单并取得用户确认，
     * 再以 [confirmSensitiveItems]/[acknowledgePlaintextBackup] 标志调用；
     * 未确认时数据层抛 BackupRestoreConfirmationRequiredException（内含清单）。
     */
    suspend fun restoreLatest(
        context: Context,
        config: MetaWebDavConfig,
        repository: BackupDataSource,
        password: CharArray?,
        confirmSensitiveItems: Boolean,
        acknowledgePlaintextBackup: Boolean,
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            config.validationError()?.let { throw IllegalStateException(it) }
            val client = WebDavClient(config)
            client.ensureRootDirectory()
            val latest = client.listBackups().maxByOrNull { it.lastModified }
                ?: throw IllegalStateException("no remote backup found")
            val tempFile = File(context.cacheDir, TEMP_DOWNLOAD_NAME)
            try {
                client.downloadBackup(latest.name, tempFile)
                tempFile.inputStream().use {
                    repository.restoreBackup(
                        input = it,
                        password = password,
                        confirmSensitiveItems = confirmSensitiveItems,
                        acknowledgePlaintextBackup = acknowledgePlaintextBackup,
                    )
                }
                latest.name
            } finally {
                tempFile.delete()
            }
        }
    }

    /**
     * Lightweight WebDAV HTTP client that uses raw sockets, bypassing
     * Android's OkHttp-backed HttpURLConnection which rejects non-standard
     * HTTP methods like PROPFIND and MKCOL.
     *
     * B-01/B-02/B-15/B-16：仅 HTTPS + 主机名校验（endpointIdentificationAlgorithm
     * + SNI）、跟随 https 重定向（跨主机不带凭据）、解析 chunked/Content-Length、
     * 上传下载流式传输、连接与读取超时。日志/异常不包含账号、密码与完整 URL。
     */
    private class WebDavClient(config: MetaWebDavConfig) {
        private val rootUrl = config.normalizedRootUrl()
        private val authHeader = "Basic " + Base64.getEncoder().encodeToString(
            "${config.account.trim()}:${config.password}".toByteArray(StandardCharsets.UTF_8)
        )

        fun ensureRootDirectory() {
            // 逐级 MKCOL，支持 directory 为多级路径；已存在返回 405，忽略。
            val uri = URI(rootUrl)
            val segments = (uri.rawPath ?: "").split('/').filter { it.isNotBlank() }
            var prefix = "${uri.scheme}://${uri.authority}"
            for (segment in segments) {
                prefix += "/$segment"
                runCatching {
                    val resp = requestBytes("MKCOL", "$prefix/")
                    check(resp.statusCode in setOf(200, 201, 204, 207, 405)) {
                        "MKCOL failed with HTTP ${resp.statusCode}"
                    }
                }
            }
            val resp = requestBytes(
                "PROPFIND", rootUrl,
                body = EMPTY_XML.toByteArray(StandardCharsets.UTF_8),
                extraHeaders = mapOf("Depth" to "0"),
            )
            if (resp.statusCode !in setOf(200, 207)) {
                throw IllegalStateException("WebDAV directory not accessible: HTTP ${resp.statusCode}")
            }
        }

        fun listBackups(): List<MetaWebDavBackupFile> {
            val resp = requestBytes(
                "PROPFIND", rootUrl,
                body = EMPTY_XML.toByteArray(StandardCharsets.UTF_8),
                extraHeaders = mapOf("Depth" to "1"),
            )
            if (resp.statusCode !in setOf(200, 207)) {
                throw IllegalStateException("PROPFIND failed with HTTP ${resp.statusCode}")
            }
            return parseListResponse(resp.bodyText())
                .filter {
                    it.name.endsWith(".zip", ignoreCase = true) ||
                        it.name.endsWith(".dbxbk", ignoreCase = true)
                }
        }

        fun uploadBackup(file: File) {
            val resp = execute(
                method = "PUT",
                url = rootUrl + encodeSegment(file.name),
                bodyFile = file,
                contentType = "application/octet-stream",
            ) { status, _, input ->
                drainCapped(input, MAX_SMALL_RESPONSE_BYTES)
                status
            }
            if (resp !in 200..299) {
                throw IllegalStateException("PUT failed with HTTP $resp")
            }
        }

        fun downloadBackup(fileName: String, targetFile: File) {
            val safeName = fileName.substringAfterLast('/').substringAfterLast('\\')
            require(safeName.isNotBlank()) { "invalid backup file name" }
            targetFile.parentFile?.mkdirs()
            val partFile = File(targetFile.parentFile, targetFile.name + ".part")
            try {
                val status = execute(
                    method = "GET",
                    url = rootUrl + encodeSegment(safeName),
                ) { status, headers, input ->
                    if (status in 200..299) {
                        val declared = headers["content-length"]?.toLongOrNull()
                        require(declared == null || declared <= MAX_DOWNLOAD_BYTES) {
                            "remote backup is too large"
                        }
                        FileOutputStream(partFile).use { output ->
                            copyCapped(input, output, MAX_DOWNLOAD_BYTES)
                        }
                    } else {
                        drainCapped(input, MAX_SMALL_RESPONSE_BYTES)
                    }
                    status
                }
                if (status !in 200..299) {
                    throw IllegalStateException("GET failed with HTTP $status")
                }
                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }
            } catch (error: Exception) {
                partFile.delete()
                throw error
            }
        }

        // -- Raw HTTP over TLS socket ------------------------------------------

        private class HttpResponse(val statusCode: Int, val body: ByteArray) {
            fun bodyText(): String = body.toString(StandardCharsets.UTF_8)
        }

        private fun requestBytes(
            method: String,
            url: String,
            body: ByteArray? = null,
            contentType: String? = null,
            extraHeaders: Map<String, String> = emptyMap(),
        ): HttpResponse = execute(method, url, bodyBytes = body, contentType = contentType, extraHeaders = extraHeaders) { status, _, input ->
            val sink = ByteArrayOutputStream()
            copyCapped(input, sink, MAX_SMALL_RESPONSE_BYTES)
            HttpResponse(status, sink.toByteArray())
        }

        /**
         * 发起请求并把响应体流交给 [handler]。跟随最多 5 次重定向：
         * 只允许跳到 https；跨主机/端口时去掉 Authorization 防凭据外泄。
         */
        private fun <T> execute(
            method: String,
            url: String,
            bodyBytes: ByteArray? = null,
            bodyFile: File? = null,
            contentType: String? = null,
            extraHeaders: Map<String, String> = emptyMap(),
            handler: (status: Int, headers: Map<String, String>, body: InputStream) -> T,
        ): T {
            var currentUrl = url
            var sendAuth = true
            repeat(MAX_REDIRECTS + 1) { attempt ->
                val uri = URI(currentUrl)
                require(uri.scheme.equals("https", ignoreCase = true)) {
                    "WebDAV 仅支持 HTTPS 地址"
                }
                val host = uri.host ?: throw IllegalArgumentException("WebDAV 地址缺少主机名")
                val port = if (uri.port > 0) uri.port else 443
                val path = buildRequestPath(uri)
                val socket = openTlsSocket(host, port)
                try {
                    val out = socket.getOutputStream().buffered()
                    out.write("$method $path HTTP/1.1\r\n".toByteArray(StandardCharsets.US_ASCII))
                    val hostHeader = if (host.contains(':')) "[$host]" else host
                    writeHeader(out, "Host", if (port == 443) hostHeader else "$hostHeader:$port")
                    if (sendAuth) writeHeader(out, "Authorization", authHeader)
                    writeHeader(out, "Connection", "close")
                    for ((k, v) in extraHeaders) writeHeader(out, k, v)
                    val bodyLength = bodyFile?.length() ?: bodyBytes?.size?.toLong()
                    if (bodyLength != null) {
                        writeHeader(out, "Content-Length", bodyLength.toString())
                        writeHeader(out, "Content-Type", contentType ?: "text/xml; charset=utf-8")
                    }
                    out.write("\r\n".toByteArray(StandardCharsets.US_ASCII))
                    if (bodyFile != null) {
                        bodyFile.inputStream().use { it.copyTo(out) }
                    } else if (bodyBytes != null) {
                        out.write(bodyBytes)
                    }
                    out.flush()

                    val input = socket.getInputStream().buffered()
                    val statusLine = readLine(input)
                    val status = parseStatusCode(statusLine)
                    require(status in 100..599) { "WebDAV 服务器响应异常" }
                    val headers = readHeaders(input)
                    if (status in REDIRECT_STATUSES && attempt < MAX_REDIRECTS) {
                        val location = headers["location"]
                        if (!location.isNullOrBlank()) {
                            val next = uri.resolve(location)
                            require(next.scheme.equals("https", ignoreCase = true)) {
                                "WebDAV 服务器重定向到非 HTTPS 地址，已拒绝"
                            }
                            if (!next.host.equals(host, ignoreCase = true) ||
                                (if (next.port > 0) next.port else 443) != port
                            ) {
                                sendAuth = false
                            }
                            currentUrl = next.toString()
                            return@repeat
                        }
                    }
                    val bodyStream = responseBodyStream(input, headers, status)
                    return handler(status, headers, bodyStream)
                } finally {
                    runCatching { socket.close() }
                }
            }
            throw IllegalStateException("WebDAV 重定向次数过多")
        }

        /** B-01：TLS 主机名校验 + SNI + 连接超时；证书链由系统信任库校验。 */
        private fun openTlsSocket(host: String, port: Int): SSLSocket {
            val socket = SSLSocketFactory.getDefault().createSocket() as SSLSocket
            try {
                socket.sslParameters = socket.sslParameters.apply {
                    endpointIdentificationAlgorithm = "HTTPS"
                    // IP 字面量/非法 SNI 名时跳过 SNI，主机名校验仍按 IP/名称执行。
                    runCatching { serverNames = listOf(SNIHostName(host)) }
                }
                socket.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
                socket.soTimeout = READ_TIMEOUT_MS
                socket.startHandshake()
                return socket
            } catch (error: Exception) {
                runCatching { socket.close() }
                throw error
            }
        }

        private fun responseBodyStream(
            input: InputStream,
            headers: Map<String, String>,
            status: Int,
        ): InputStream {
            if (status in 100..199 || status == 204 || status == 304) {
                return ByteArray(0).inputStream()
            }
            val transferEncoding = headers["transfer-encoding"]?.lowercase(Locale.ROOT).orEmpty()
            if ("chunked" in transferEncoding) return ChunkedInputStream(input)
            val length = headers["content-length"]?.toLongOrNull()
            if (length != null) {
                require(length >= 0) { "WebDAV 服务器响应异常" }
                return BoundedInputStream(input, length)
            }
            // 无长度且非 chunked：Connection: close 下读到关闭为止（仍受调用方上限约束）。
            return input
        }

        /** B-15：解析 chunked 传输编码，剥掉帧头/尾部 trailer。 */
        private class ChunkedInputStream(private val input: InputStream) : InputStream() {
            private var remainingInChunk = 0L
            private var finished = false

            override fun read(): Int {
                val single = ByteArray(1)
                val n = read(single, 0, 1)
                return if (n < 0) -1 else single[0].toInt() and 0xFF
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (finished) return -1
                if (remainingInChunk == 0L && !advanceChunk()) return -1
                val toRead = minOf(length.toLong(), remainingInChunk).toInt()
                val n = input.read(buffer, offset, toRead)
                if (n < 0) {
                    finished = true
                    return -1
                }
                remainingInChunk -= n
                if (remainingInChunk == 0L) consumeChunkTerminator()
                return n
            }

            private fun advanceChunk(): Boolean {
                val line = readAsciiLine(input).trim()
                val size = line.substringBefore(';').trim().toLongOrNull(16)
                    ?: throw IllegalStateException("WebDAV 服务器 chunked 响应异常")
                if (size == 0L) {
                    // trailer 头直到空行
                    while (readAsciiLine(input).isNotEmpty()) { /* skip */ }
                    finished = true
                    return false
                }
                remainingInChunk = size
                return true
            }

            private fun consumeChunkTerminator() {
                // 每块数据后跟 CRLF
                val first = input.read()
                if (first == '\r'.code) input.read()
            }

            private fun readAsciiLine(stream: InputStream): String {
                val sb = StringBuilder()
                while (true) {
                    val b = stream.read()
                    if (b < 0 || b == '\n'.code) break
                    if (b != '\r'.code) sb.append(b.toChar())
                    require(sb.length <= 8192) { "WebDAV 服务器响应异常" }
                }
                return sb.toString()
            }
        }

        private class BoundedInputStream(
            private val input: InputStream,
            private var remaining: Long,
        ) : InputStream() {
            override fun read(): Int {
                if (remaining <= 0) return -1
                val value = input.read()
                if (value >= 0) remaining--
                return value
            }

            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                if (remaining <= 0) return -1
                val n = input.read(buffer, offset, minOf(length.toLong(), remaining).toInt())
                if (n > 0) remaining -= n
                return n
            }
        }

        private fun copyCapped(input: InputStream, output: OutputStream, cap: Long) {
            val buffer = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                total += n
                require(total <= cap) { "WebDAV 响应过大，已中止" }
                output.write(buffer, 0, n)
            }
            output.flush()
        }

        private fun drainCapped(input: InputStream, cap: Long) {
            copyCapped(input, ByteArrayOutputStream(), cap)
        }

        private fun buildRequestPath(uri: URI): String {
            val rawPath = uri.rawPath?.takeIf { it.isNotBlank() } ?: "/"
            val encodedPath = encodePathPreservingEscapes(rawPath)
            val query = uri.rawQuery
            return if (query.isNullOrBlank()) encodedPath
            else "$encodedPath?${encodePathPreservingEscapes(query)}"
        }

        /** 编码空格/非 ASCII/控制字符，保留已有 %XX 转义与路径分隔符，避免二次编码。 */
        private fun encodePathPreservingEscapes(raw: String): String {
            val sb = StringBuilder()
            for (ch in raw) {
                when {
                    ch.code in 0x21..0x7E && ch != '"' && ch != '<' && ch != '>' &&
                        ch != '\\' && ch != '^' && ch != '`' && ch != '{' &&
                        ch != '|' && ch != '}' && ch != '#' -> sb.append(ch)
                    else -> {
                        for (byte in ch.toString().toByteArray(StandardCharsets.UTF_8)) {
                            sb.append('%').append("%02X".format(byte.toInt() and 0xFF))
                        }
                    }
                }
            }
            return sb.toString()
        }

        private fun encodeSegment(name: String): String =
            encodePathPreservingEscapes(name).replace("/", "%2F")

        private fun writeHeader(out: OutputStream, name: String, value: String) {
            out.write("$name: $value\r\n".toByteArray(StandardCharsets.US_ASCII))
        }

        private fun readHeaders(input: InputStream): Map<String, String> {
            val headers = mutableMapOf<String, String>()
            var count = 0
            while (true) {
                val line = readLine(input)
                if (line.isEmpty()) break
                require(++count <= 200 && line.length <= 16384) { "WebDAV 服务器响应异常" }
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                    headers[name] = headers[name]?.let { "$it, $value" } ?: value
                }
            }
            return headers
        }

        private fun readLine(input: InputStream): String {
            val sb = StringBuilder()
            while (true) {
                val b = input.read()
                if (b < 0 || b == '\n'.code) break
                if (b != '\r'.code) sb.append(b.toChar())
                require(sb.length <= 16384) { "WebDAV 服务器响应异常" }
            }
            return sb.toString()
        }

        private fun parseStatusCode(statusLine: String): Int {
            val parts = statusLine.split(" ", limit = 3)
            return parts.getOrNull(1)?.toIntOrNull() ?: 0
        }

        // -- XML parsing ---------------------------------------------------------

        private fun parseListResponse(xml: String): List<MetaWebDavBackupFile> {
            if (xml.isBlank()) return emptyList()
            val factory = XmlPullParserFactory.newInstance().apply {
                isNamespaceAware = true
                // 防 XXE/实体扩张：不支持该特性的实现忽略即可。
                runCatching {
                    setFeature("http://xmlpull.org/v1/doc/features.html#process-docdecl", false)
                }
            }
            val parser = factory.newPullParser().apply {
                setInput(xml.reader())
            }
            val result = mutableListOf<MetaWebDavBackupFile>()
            var currentHref: String? = null
            var currentLastModified: Long = 0L
            var currentIsDir = false
            while (parser.eventType != XmlPullParser.END_DOCUMENT) {
                when (parser.eventType) {
                    XmlPullParser.START_TAG -> {
                        when (parser.name.lowercase(Locale.ROOT)) {
                            "href" -> currentHref = parser.nextText()
                            "getlastmodified" -> {
                                val raw = parser.nextText()
                                currentLastModified = parseHttpDate(raw)
                            }
                            "collection" -> currentIsDir = true
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name.lowercase(Locale.ROOT) == "response") {
                            val href = currentHref
                            if (!href.isNullOrBlank() && !currentIsDir) {
                                val name = extractFileName(href)
                                if (name.isNotBlank()) {
                                    result += MetaWebDavBackupFile(name = name, lastModified = currentLastModified)
                                }
                            }
                            currentHref = null
                            currentLastModified = 0L
                            currentIsDir = false
                        }
                    }
                }
                parser.next()
            }
            return result
        }

        private fun extractFileName(href: String): String {
            val decoded = URLDecoder.decode(href, Charsets.UTF_8.name())
            return decoded.trimEnd('/').substringAfterLast('/', "")
        }

        private fun parseHttpDate(raw: String?): Long {
            if (raw.isNullOrBlank()) return 0L
            return runCatching {
                ZonedDateTime.parse(raw, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
            }.getOrDefault(0L)
        }

        private companion object {
            const val CONNECT_TIMEOUT_MS = 15_000
            const val READ_TIMEOUT_MS = 120_000
            const val MAX_REDIRECTS = 5
            const val MAX_SMALL_RESPONSE_BYTES = 8L * 1024 * 1024
            const val MAX_DOWNLOAD_BYTES = 2L * 1024 * 1024 * 1024
            val REDIRECT_STATUSES = setOf(301, 302, 307, 308)
        }
    }
}
