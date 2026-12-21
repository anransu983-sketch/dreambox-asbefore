package com.suanran.dreambox.feature.about

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import androidx.core.content.FileProvider
import com.suanran.dreambox.core.contract.UpdateSettings
import com.suanran.dreambox.core.model.UpdateSource
import com.suanran.dreambox.core.util.AppForegroundState
import com.suanran.dreambox.core.util.HttpClientProfile
import com.suanran.dreambox.core.util.createHttpClient
import com.suanran.dreambox.locale.FlyTxt
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.isSuccess
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerialName
import kotlinx.serialization.json.Json
import timber.log.Timber

data class UpdateBuildConfig(
    val versionName: String,
    val updateSource: String,
    val uiBuildId: String,
    val updateRepository: String,
    val updateMirrorTemplates: String,
    val userAgentAppName: String = "DreamBox",
)

@Serializable
data class GitHubReleaseAsset(
    val name: String = "",
    @SerialName("browser_download_url")
    val browserDownloadUrl: String = "",
    val size: Long = 0L,
    // HOME-51：GitHub API 的资产摘要（形如 "sha256:<hex>"），旧模型没接，
    // 导致下载校验永远只有大小。接上后有摘要必验。
    val digest: String? = null,
)

@Serializable
data class GitHubRelease(
    val id: Long = 0L,
    @SerialName("tag_name")
    val tagName: String = "",
    val name: String? = null,
    val body: String? = null,
    @SerialName("html_url")
    val htmlUrl: String = "",
    @SerialName("published_at")
    val publishedAt: String? = null,
    @SerialName("target_commitish")
    val targetCommitish: String? = null,
    val draft: Boolean = false,
    val prerelease: Boolean = false,
    val assets: List<GitHubReleaseAsset> = emptyList(),
)

@Serializable
data class UpdateManifestPackage(
    val abi: String = "",
    val fileName: String = "",
    val downloadUrl: String = "",
    val size: Long = 0L,
    val sha256: String = "",
    val isUniversal: Boolean = false,
)

@Serializable
data class UpdateManifest(
    val schemaVersion: Int = 0,
    val manifestUrl: String = "",
    val channel: String = "",
    val module: String = "",
    val artifactPrefix: String = "",
    val tag: String = "",
    val versionName: String = "",
    val versionCode: Long = 0L,
    val releaseNotes: String = "",
    val releaseUrl: String = "",
    val publishedAt: String = "",
    val commitSha: String = "",
    val packages: List<UpdateManifestPackage> = emptyList(),
)

data class UpdateCandidate(
    val manifest: UpdateManifest,
) {
    val tag: String get() = manifest.tag
    val versionName: String get() = manifest.versionName
    val releaseNotes: String get() = manifest.releaseNotes
}

data class UpdateDownloadProgress(
    val isDownloading: Boolean = false,
    val progress: Int = 0,
    val message: String = "",
)

class GitHubUpdateManager(
    context: Context,
    private val appSettingsStore: UpdateSettings,
    private val buildConfig: UpdateBuildConfig,
) {
    private val appContext = context.applicationContext
    private val json = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }
    private val client: HttpClient by lazy {
        createHttpClient(
            HttpClientProfile.DOWNLOAD,
            json = json,
            installContentNegotiation = false,
        )
    }
    private val preferences = appContext.getSharedPreferences(PREFERENCE_FILE, Context.MODE_PRIVATE)
    private val packageProfile = PackageProfile.fromPackageName(appContext.packageName)
    private val _downloadProgress = MutableStateFlow(UpdateDownloadProgress())
    // HOME-53：下载互斥用原子 CAS，旧实现“查 isDownloading 再置位”非原子，
    // 两路并发可同写一个 outputFile。
    private val downloadInFlight = AtomicBoolean(false)
    // HOME-49：自动检查发现的候选先挂在这里等界面消费/确认，
    // 不再在返回前就 markPrompted 烧掉唯一提示机会。
    private val _pendingCandidate = MutableStateFlow<UpdateCandidate?>(null)
    val pendingCandidate: StateFlow<UpdateCandidate?> = _pendingCandidate.asStateFlow()
    @Volatile
    private var activeConnection: java.net.HttpURLConnection? = null
    @Volatile
    private var downloadCancelRequested: Boolean = false
    @Volatile
    private var autoCheckJob: Job? = null
    val downloadProgress: StateFlow<UpdateDownloadProgress> = _downloadProgress.asStateFlow()
    fun getSelectedSource(): UpdateSource {
        val stored = appSettingsStore.updateSourceKey.value.ifBlank { buildConfig.updateSource }
        return UpdateSource.fromKey(stored)
    }
    fun setSelectedSource(source: UpdateSource) {
        appSettingsStore.updateSourceKey.set(source.key)
    }
    suspend fun checkForUpdate(
        source: UpdateSource = getSelectedSource(),
        isManualCheck: Boolean = false,
    ): Result<UpdateCandidate?> = withContext(Dispatchers.IO) {
        runCatching {
            Timber.i("Update check start: source=%s manual=%s", source.key, isManualCheck)
            // HOME-50：拉最近 100 个并按通道排序逐个评估（见 fetchCandidates），
            // 不再只看 20 个、按 API 顺序取第一个。
            val candidates = fetchCandidates(source)
            var picked: UpdateCandidate? = null
            for (candidate in candidates) {
                if (candidate.manifest.resolveBestPackageTarget() == null) {
                    Timber.i(
                        "Update candidate skipped, no compatible package: source=%s tag=%s assets=%d",
                        source.key, candidate.tag, candidate.manifest.packages.size,
                    )
                    continue
                }
                val newer = if (source == UpdateSource.Latest) {
                    isLatestNewer(candidate.versionName, candidate.tag)
                } else {
                    isNonLatestNewer(candidate)
                }
                if (!newer) continue
                picked = candidate
                break
            }
            val candidate = picked ?: run {
                Timber.i(
                    "Update check no newer version: source=%s local=%s localBuildId=%s",
                    source.key, buildConfig.versionName, buildConfig.uiBuildId,
                )
                // 已无更新（例如刚装完），清掉过期 pending，避免界面再弹旧候选。
                _pendingCandidate.value = null
                return@runCatching null
            }
            if (!isManualCheck && source != UpdateSource.Latest &&
                shouldSuppressRepeatedPrompt(source, candidate)
            ) {
                if (_pendingCandidate.value?.let { candidatePromptFingerprint(it) } ==
                    candidatePromptFingerprint(candidate)
                ) {
                    _pendingCandidate.value = null
                }
                return@runCatching null
            }
            Timber.i(
                "Update check candidate ready: source=%s tag=%s version=%s manual=%s",
                source.key, candidate.tag, candidate.versionName, isManualCheck,
            )
            // HOME-49：只挂 pending 等界面真正展示/确认时再 markPrompted，
            // 自动检查不再烧掉提示机会（旧实现返回前就标记、结果还没人看）。
            _pendingCandidate.value = candidate
            candidate
        }
    }

    /**
     * 界面已展示并处理（关闭弹窗/安装成功）后调用：记录已提示指纹，
     * 自动检查不再为同一构建重复弹；手动检查不受影响。
     */
    fun acknowledgeCandidate(candidate: UpdateCandidate) {
        markPrompted(getSelectedSource(), candidate)
        // 自动通道固定 Smart，指纹按 Smart 再记一份，避免设置里残留旧通道时对不上。
        markPrompted(UpdateSource.Smart, candidate)
        if (_pendingCandidate.value?.let { candidatePromptFingerprint(it) } ==
            candidatePromptFingerprint(candidate)
        ) {
            _pendingCandidate.value = null
        }
    }

    fun startAutoCheck(scope: CoroutineScope, intervalMs: Long = AUTO_CHECK_INTERVAL_MS) {
        if (autoCheckJob?.isActive == true) return
        synchronized(this) {
            if (autoCheckJob?.isActive == true) return
            autoCheckJob = scope.launch(Dispatchers.IO) {
                var lastCheckAtMs: Long? = null
                // 仅前台自动检查：检查结果只被界面消费，后台/灭屏的请求纯属浪费。
                AppForegroundState.foreground.collect { foreground ->
                    if (!foreground) return@collect
                    lastCheckAtMs?.let { done ->
                        val waitMs = intervalMs - (SystemClock.elapsedRealtime() - done)
                        if (waitMs > 0) delay(waitMs)
                    }
                    while (AppForegroundState.foreground.value) {
                        lastCheckAtMs = SystemClock.elapsedRealtime()
                        runCatching {
                            // 通道已固定为 Smart：按构建 ID 比较，不再读旧的通道设置。
                            // 结果挂到 pendingCandidate，About 界面打开时消费展示；
                            // 在用户真正看到并关闭前不 markPrompted（HOME-49）。
                            checkForUpdate(UpdateSource.Smart)
                        }.onFailure { throwable ->
                            if (throwable is CancellationException) throw throwable
                            Timber.w(throwable, "Update auto check failed")
                        }
                        delay(intervalMs)
                    }
                }
            }
        }
    }
    fun stopAutoCheck() {
        synchronized(this) {
            autoCheckJob?.cancel()
            autoCheckJob = null
        }
    }
    suspend fun downloadAndInstall(
        candidate: UpdateCandidate,
        selectedPackage: UpdateManifestPackage? = null,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        // HOME-53：CAS 抢占，检查与置位原子化，两路并发只有一个能进。
        if (!downloadInFlight.compareAndSet(false, true)) {
            return@withContext Result.failure(
                IllegalStateException(FlyTxt.Component.Update.Message.DownloadAlreadyRunning),
            )
        }
        try {
            val targets = candidate.resolveDownloadTargets(selectedPackage)
            if (targets.isEmpty()) {
                _downloadProgress.value = UpdateDownloadProgress(
                    isDownloading = false,
                    progress = 0,
                    message = FlyTxt.Component.Update.Message.NoCompatibleAsset,
                )
                return@withContext Result.failure(
                    IllegalStateException(FlyTxt.Component.Update.Message.NoCompatibleAsset),
                )
            }
            val outputFile = File(appContext.cacheDir, "updates/${targets.first().fileName}")
            runCatching {
                downloadCancelRequested = false
                // 清理过期的更新APK文件以防止缓存膨胀
                purgeOldUpdateApks(keepFile = outputFile)
                outputFile.parentFile?.mkdirs()
                val errors = mutableListOf<String>()
                // HOME-52：本机 7890 有监听时先试代理，但每个源失败后回退直连，
                // 不再被占口的其它进程/需鉴权的混口永久堵死（直连通也下不了）。
                val proxyAvailable = localProxyOrNull() != null
                for (target in targets) {
                    val routes = if (proxyAvailable) listOf(true, false) else listOf(false)
                    for (useProxy in routes) {
                        if (downloadCancelRequested) throw UpdateDownloadCancelledException()
                        coroutineContext.ensureActive()
                        if (outputFile.exists()) outputFile.delete()
                        _downloadProgress.value = UpdateDownloadProgress(
                            isDownloading = true,
                            progress = 0,
                            message = FlyTxt.Component.Update.Message.Downloading,
                        )
                        val downloaded = runCatching {
                            downloadToFile(target.url, outputFile, target.expectedSize, useProxy)
                            // HOME-51：大小 + SHA-256（有摘要时）+ 包名/versionCode/签名
                            // 全部通过才拉起安装器；任一不符删包换路线/源。
                            verifyDownloadedFile(outputFile, target)
                            if (downloadCancelRequested) throw UpdateDownloadCancelledException()
                            true
                        }.onFailure { throwable ->
                            if (throwable is CancellationException &&
                                !downloadCancelRequested
                            ) {
                                throw throwable
                            }
                            if (throwable.isUpdateDownloadCancelled()) throw throwable
                            // 下载 URL 可能带镜像凭据，日志只记 host。
                            Timber.e(
                                throwable,
                                "Update download failed: host=%s viaProxy=%s",
                                runCatching { java.net.URI(target.url).host }.getOrNull() ?: "?",
                                useProxy,
                            )
                            errors += sanitizeErrorMessage(throwable.message)
                            if (outputFile.exists()) outputFile.delete()
                        }.getOrDefault(false)
                        if (downloaded) {
                            _downloadProgress.value = UpdateDownloadProgress(
                                isDownloading = false,
                                progress = 100,
                                message = FlyTxt.Component.Update.Message.DownloadReady,
                            )
                            openInstaller(outputFile)
                            return@runCatching
                        }
                    }
                }
                error(errors.firstOrNull() ?: FlyTxt.Component.Update.Message.Error)
            }.onFailure { throwable ->
                if (throwable is CancellationException && !downloadCancelRequested) {
                    _downloadProgress.value = UpdateDownloadProgress(
                        isDownloading = false,
                        progress = 0,
                        message = FlyTxt.Component.Button.Cancel,
                    )
                    throw throwable
                }
                _downloadProgress.value = UpdateDownloadProgress(
                    isDownloading = false,
                    progress = 0,
                    message = if (throwable.isUpdateDownloadCancelled()) {
                        FlyTxt.Component.Button.Cancel
                    } else {
                        sanitizeErrorMessage(throwable.message)
                            .ifBlank { FlyTxt.Component.Update.Message.Error }
                    },
                )
                if (throwable.isUpdateDownloadCancelled() && outputFile.exists()) {
                    outputFile.delete()
                }
            }
        } finally {
            downloadCancelRequested = false
            activeConnection = null
            downloadInFlight.set(false)
        }
    }

    fun cancelDownload() {
        // HOME-53：只置取消标志并断开当前连接唤醒阻塞读，
        // 不再 cancel 调用方（ViewModel）的整个下载协程——
        // 旧实现那样会让 onFailure 根本不执行、状态/提示丢失。
        downloadCancelRequested = true
        runCatching { activeConnection?.disconnect() }
        _downloadProgress.value = UpdateDownloadProgress(
            isDownloading = false,
            progress = 0,
            message = FlyTxt.Component.Button.Cancel,
        )
    }

    private fun sanitizeErrorMessage(message: String?): String =
        message.orEmpty().replace(Regex("""https?://\S+"""), "<url>")

    //** 删除 cache/updates/ 目录下除 [keepFile] 之外的所有APK文件。 */
    private fun purgeOldUpdateApks(keepFile: File? = null) {
        val updatesDir = File(appContext.cacheDir, "updates")
        if (!updatesDir.isDirectory) return
        updatesDir.listFiles()?.forEach { file ->
            if (file != keepFile && file.name.endsWith(".apk", ignoreCase = true)) {
                runCatching { file.delete() }.onFailure {
                    Timber.tag(TAG).w(it, "Failed to delete stale update APK: %s", file.name)
                }
            }
        }
    }

    /**
     * HOME-50：拉最近 100 个 Release 并按通道排序后逐个评估。
     * 旧实现只看 20 个、按 API 返回顺序取第一个：旧分支热修复后创建会
     * 被当成更新，20 个预发布还能把正式版挤出窗口报“暂无正式版”。
     * Latest 按版本号降序（同版再按发布时间）；预发布/Smart 按发布时间降序
     * （构建新旧再由资产时间戳判定）。
     */
    private suspend fun fetchCandidates(source: UpdateSource): List<UpdateCandidate> {
        val repository = buildConfig.updateRepository.trim().trim('/')
        if (!repository.contains('/')) {
            error("Invalid UPDATE_REPOSITORY: $repository")
        }
        val endpoint = "https://api.github.com/repos/$repository/releases?per_page=100"
        Timber.i("Update fetch releases endpoint: source=%s endpoint=%s", source.key, endpoint)
        val response = client.get(endpoint) {
            header("User-Agent", updateUserAgent())
            header("Accept", "application/vnd.github+json")
        }
        Timber.i("Update fetch releases response: source=%s code=%d", source.key, response.status.value)
        if (!response.status.isSuccess()) {
            error("HTTP ${response.status.value}")
        }
        val releases: List<GitHubRelease> = json.decodeFromString(response.bodyAsText())
        val usable = releases.filter { !it.draft && it.tagName.isNotBlank() }
        val picked = when (source) {
            // Stable 通道只取正式版，没有正式版时不退到预发布。
            UpdateSource.Latest -> usable.filter { !it.prerelease }
            else -> usable
        }
        if (picked.isEmpty()) {
            error(if (source == UpdateSource.Latest) "暂无正式版" else "HTTP 404")
        }
        // Latest 按语义版本降序（避开 1.9 > 1.10 的字符串陷阱），
        // 无可解析版本的排最后；其余通道按发布时间降序。
        val ordered = if (source == UpdateSource.Latest) {
            picked.sortedWith { a, b ->
                val av = extractVersion(a.tagName) ?: extractVersion(a.name.orEmpty())
                val bv = extractVersion(b.tagName) ?: extractVersion(b.name.orEmpty())
                when {
                    av == null && bv == null ->
                        b.publishedAt.orEmpty().compareTo(a.publishedAt.orEmpty())
                    av == null -> 1
                    bv == null -> -1
                    else -> {
                        val byVersion = compareSemanticVersion(bv, av)
                        if (byVersion != 0) byVersion
                        else b.publishedAt.orEmpty().compareTo(a.publishedAt.orEmpty())
                    }
                }
            }
        } else {
            picked.sortedByDescending { it.publishedAt.orEmpty() }
        }
        return ordered.map { it.toUpdateCandidate(source) }
    }
    private fun GitHubRelease.toUpdateCandidate(source: UpdateSource): UpdateCandidate {
        val allowedPrefixes = releasePrefixesFor(source)
        val normalizedAssets = assets
            .filter { asset ->
                val lowerName = asset.name.lowercase()
                asset.browserDownloadUrl.isNotBlank() &&
                    asset.name.endsWith(".apk", ignoreCase = true) &&
                    isSupportedReleaseAssetName(lowerName, allowedPrefixes)
            }
            .map { asset ->
                val inferredAbi = inferAbiFromAssetName(asset.name)
                UpdateManifestPackage(
                    abi = inferredAbi,
                    fileName = asset.name,
                    downloadUrl = asset.browserDownloadUrl,
                    size = asset.size,
                    // HOME-51：接 GitHub 资产 digest（"sha256:<hex>"），有则必验。
                    sha256 = asset.digest
                        ?.removePrefix("sha256:")
                        ?.trim()
                        ?.takeIf { it.matches(Regex("[0-9a-fA-F]{64}")) }
                        .orEmpty(),
                    isUniversal = inferredAbi == "universal",
                )
            }
        val notes = body.orEmpty().ifBlank { FlyTxt.Component.Update.Message.Available }
        val manifest = UpdateManifest(
            schemaVersion = 1,
            manifestUrl = "",
            channel = "",
            module = "app",
            artifactPrefix = "",
            tag = tagName,
            // HOME-47：版本号只认严格提取的版本串（tag 优先、标题兜底），
            // 标题里的年份等数字不再被当版本；提取不到才回退标题/tag 仅供展示，
            // 比较逻辑对无版本候选一律判“不更新”，不误报降级。
            versionName = extractVersion(tagName)
                ?: extractVersion(name.orEmpty())
                ?: name.orEmpty().ifBlank { tagName },
            versionCode = id,
            releaseNotes = notes,
            releaseUrl = htmlUrl,
            publishedAt = publishedAt.orEmpty(),
            commitSha = targetCommitish.orEmpty(),
            packages = normalizedAssets,
        )
        return UpdateCandidate(manifest)
    }
    private fun releasePrefixesFor(source: UpdateSource): List<String> = when (source) {
        UpdateSource.Latest -> listOf("dreambox-stable", "dreambox-stable-extension", "dreambox-stable-extension-standalone", "dreambox-builtin")
        UpdateSource.Prerelease -> listOf("dreambox-pre", "dreambox-pre-extension", "dreambox-pre-extension-standalone", "dreambox-builtin")
        UpdateSource.Smart -> listOf("dreambox-smart", "dreambox-smart-extension", "dreambox-smart-extension-standalone", "dreambox-builtin")
    }
    private fun isSupportedReleaseAssetName(lowerName: String, allowedPrefixes: List<String>): Boolean {
        return allowedPrefixes.any { prefix ->
            RELEASE_ABI_MARKERS.any { abi -> lowerName.startsWith("$prefix-$abi-") }
        }
    }
    private fun inferAbiFromAssetName(name: String): String {
        val lower = name.lowercase()
        return when {
            "arm64-v8a" in lower -> "arm64-v8a"
            "armeabi-v7a" in lower -> "armeabi-v7a"
            REGEX_X86_64.containsMatchIn(lower) -> "x86_64"
            REGEX_X86.containsMatchIn(lower) -> "x86"
            "universal" in lower -> "universal"
            else -> "universal"
        }
    }
    /**
     * HOME-47：只提取严格形态的版本串（至少两段数字，如 1.286 / v1.286.1 /
     * 1.285-beta.2）。标题“2026 年终版”这类单数字不再被当版本，
     * 数字段也不再移位拼接。
     */
    private fun extractVersion(raw: String): String? {
        if (raw.isBlank()) return null
        val match = VERSION_REGEX.find(raw.trim()) ?: return null
        return match.groupValues[1]
    }

    private fun isLatestNewer(versionName: String, tag: String): Boolean {
        // tag 是版本时以 tag 为准；Smart/Pre-release 这类渠道 tag 提取不到
        // 版本，再看标题提取结果。任一侧无可解析版本都判不更新：
        // 宁可漏报也不能把降级/同版误报成更新。
        val remote = extractVersion(tag) ?: extractVersion(versionName)
        val local = extractVersion(buildConfig.versionName)
        if (remote == null || local == null) {
            Timber.w(
                "Update version unparseable, treating as not newer: remoteTag=%s remoteVersion=%s local=%s",
                tag, versionName, buildConfig.versionName,
            )
            return false
        }
        return compareSemanticVersion(remote, local) > 0
    }

    /**
     * 语义版本比较：数字核心段逐段比（缺段补 0）；核心相等时
     * 正式版 > 预发布版（1.285 > 1.285-beta.2）；同为预发布按标识符逐段比
     * （数字段按数值、数字 < 字母、短的更小）。
     */
    private fun compareSemanticVersion(a: String, b: String): Int {
        val (aCore, aPre) = splitVersion(a)
        val (bCore, bPre) = splitVersion(b)
        val size = maxOf(aCore.size, bCore.size)
        for (index in 0 until size) {
            val lv = aCore.getOrElse(index) { 0 }
            val rv = bCore.getOrElse(index) { 0 }
            if (lv != rv) return lv.compareTo(rv)
        }
        if (aPre.isEmpty() && bPre.isEmpty()) return 0
        if (aPre.isEmpty()) return 1
        if (bPre.isEmpty()) return -1
        val preSize = maxOf(aPre.size, bPre.size)
        for (index in 0 until preSize) {
            if (index >= aPre.size) return -1
            if (index >= bPre.size) return 1
            val left = aPre[index]
            val right = bPre[index]
            val leftNum = left.toLongOrNull()
            val rightNum = right.toLongOrNull()
            val compared = when {
                leftNum != null && rightNum != null -> leftNum.compareTo(rightNum)
                leftNum != null -> -1
                rightNum != null -> 1
                else -> left.compareTo(right)
            }
            if (compared != 0) return compared
        }
        return 0
    }

    private fun splitVersion(raw: String): Pair<List<Int>, List<String>> {
        val text = raw.trim().removePrefix("v").removePrefix("V")
        val coreMatch = Regex("""^([0-9]+(?:\.[0-9]+)*)(.*)$""").find(text)
            ?: return emptyList<Int>() to listOf(text)
        val core = coreMatch.groupValues[1].split('.').mapNotNull { it.toIntOrNull() }
        val rest = coreMatch.groupValues[2].trimStart('-', '.', '_')
        val pre = if (rest.isBlank()) {
            emptyList()
        } else {
            rest.split('.', '-', '_').filter { it.isNotBlank() }
        }
        return core to pre
    }

    private fun isNonLatestNewer(candidate: UpdateCandidate): Boolean {
        // tag 带明确版本时先看版本：高于本地直接算新版；低于本地是旧分支
        // 热修复，不因资产时间戳新就误报成更新（降级）。
        val tagVersion = extractVersion(candidate.tag)
        val localVersion = extractVersion(buildConfig.versionName)
        if (tagVersion != null && localVersion != null) {
            val compared = compareSemanticVersion(tagVersion, localVersion)
            if (compared > 0) return true
            if (compared < 0) return false
        }
        val remoteAssetName = candidate.manifest.resolveBestPackageFileName().ifBlank {
            candidate.manifest.packages.firstOrNull()?.fileName.orEmpty()
        }
        val remoteBuildId = extractBuildIdFromFileName(remoteAssetName)
        val localBuildId = buildConfig.uiBuildId.trim()
        if (remoteBuildId != null && localBuildId.isNotBlank()) {
            return compareBuildId(remoteBuildId, localBuildId) > 0
        }
        // HOME-48：资产改名无时间戳 / 本地 buildId 空时，旧实现一律 return true，
        // 同版/旧版反复弹更新。改为用发布时间与本地构建时刻比；
        // 两边任一时刻不可知就判不更新，不猜。
        val publishedAt = runCatching {
            Instant.parse(candidate.manifest.publishedAt)
        }.getOrNull() ?: return false
        val localBuiltAt = parseLocalBuildInstant(localBuildId) ?: return false
        return publishedAt.isAfter(localBuiltAt)
    }

    /** 本地 uiBuildId 形如 yyyyMMddHHmm-<hash>，时刻为 Asia/Shanghai（构建脚本注入）。 */
    private fun parseLocalBuildInstant(buildId: String): Instant? {
        val stamp = buildId.substringBefore('-').trim()
        if (stamp.length != 12 || !stamp.all { it.isDigit() }) return null
        return runCatching {
            LocalDateTime.parse(stamp, BUILD_STAMP_FORMATTER)
                .atZone(ZoneId.of("Asia/Shanghai"))
                .toInstant()
        }.getOrNull()
    }

    private fun extractBuildIdFromFileName(fileName: String): String? {
        if (fileName.isBlank()) return null
        val match = BUILD_ID_REGEX.find(fileName) ?: return null
        return match.groupValues.getOrNull(1)
    }

    private fun compareBuildId(remote: String, local: String): Int {
        val remoteStamp = remote.substringBefore('-').trim()
        val localStamp = local.substringBefore('-').trim()
        val byStamp = remoteStamp.compareTo(localStamp)
        if (byStamp != 0) return byStamp
        // HOME-48：同分钟连发时时间戳相同，再比哈希——哈希不同视为另一构建
        // （装上后本地哈希即与之相同，不会反复弹；自动提示另有指纹抑制）。
        val remoteHash = remote.substringAfter('-', "").trim()
        val localHash = local.substringAfter('-', "").trim()
        return if (remoteHash.isNotBlank() && localHash.isNotBlank() &&
            !remoteHash.equals(localHash, ignoreCase = true)
        ) {
            1
        } else {
            0
        }
    }

    private fun mirrorUrlsFor(sourceUrl: String, templates: String): List<String> {
        if (sourceUrl.isBlank() || templates.isBlank()) return emptyList()
        // 审计 1.201：镜像只接受 https，http 镜像直接丢弃（此前无协议白名单，中间人可替换 APK）。
        return templates.split('\n', ',', ';')
            .map(String::trim)
            .filter(String::isNotBlank)
            .mapNotNull { template ->
                val built = when {
                    "{url}" in template -> template.replace("{url}", sourceUrl)
                    "{encodedUrl}" in template -> template.replace("{encodedUrl}", Uri.encode(sourceUrl))
                    else -> template.trimEnd('/') + "/" + sourceUrl
                }
                if (built.startsWith("https://")) built else {
                    // 镜像模板可能含凭据，不落日志。
                    Timber.w("Update mirror dropped non-https template")
                    null
                }
            }
    }
    private data class DownloadTarget(
        val url: String,
        val fileName: String,
        val expectedSize: Long = 0L,
        val sha256: String = "",
    )
    private fun UpdateCandidate.resolveDownloadTargets(selectedPackage: UpdateManifestPackage? = null): List<DownloadTarget> {
        // 包列表非空但无匹配 ABI 时直接返回空（走 NoCompatibleAsset），
        // 不许再 fallback 到 legacy 通用地址装错 ABI 的包。
        if (selectedPackage == null && manifest.packages.isNotEmpty() &&
            manifest.resolveBestPackageTarget() == null
        ) {
            return emptyList()
        }
        // HOME-46：界面选出的包也要过兼容校验（ABI + 变体），
        // 不能绕过管理器的无兼容包保护直达下载/安装器。
        if (selectedPackage != null && !isPackageCompatible(selectedPackage)) {
            Timber.w(
                "Update selected package incompatible: abi=%s file=%s",
                selectedPackage.abi, selectedPackage.fileName,
            )
            return emptyList()
        }
        val urls = resolveDownloadUrls(selectedPackage)
        val fileName = resolveDownloadFileName(selectedPackage)
        val best = manifest.resolveBestPackageTarget()
        // 选中包的大小/摘要只认选中包本身，不拿 best 包的数值去验另一个文件。
        val expectedSize = if (selectedPackage != null) {
            selectedPackage.size.takeIf { it > 0 } ?: 0L
        } else {
            best?.size?.takeIf { it > 0 } ?: 0L
        }
        val expectedSha256 = if (selectedPackage != null) {
            selectedPackage.sha256.takeIf { it.isNotBlank() } ?: ""
        } else {
            best?.sha256?.takeIf { it.isNotBlank() } ?: ""
        }
        return urls
            .filter(String::isNotBlank)
            // HOME-51：直连/legacy 地址同样只接受 https（此前只有镜像做白名单），
            // http 地址可被中间人替换成同大小的其它 APK。
            .filter { url ->
                val allowed = url.startsWith("https://")
                if (!allowed) Timber.w("Update download url dropped non-https")
                allowed
            }
            .map {
                DownloadTarget(
                    url = it,
                    fileName = fileName,
                    expectedSize = expectedSize,
                    sha256 = expectedSha256,
                )
            }
    }

    /**
     * ABI 必须在本机支持列表内（或 universal），否则硬拒绝。
     * 变体（extension/standalone）只做评分偏好不做硬拒绝：各变体
     * applicationId 相同且构建未注入变体标志，运行时无法区分本机装的是
     * 哪个变体，硬拒绝会让 extension 用户永远更新不了（残留项，
     * 需构建侧注入变体标志后才能严格匹配）。
     */
    private fun isPackageCompatible(pkg: UpdateManifestPackage): Boolean {
        val supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        return pkg.isUniversal ||
            pkg.abi.equals("universal", ignoreCase = true) ||
            supportedAbis.any { it.equals(pkg.abi, ignoreCase = true) }
    }
    private fun UpdateCandidate.resolveDownloadUrls(selectedPackage: UpdateManifestPackage? = null): List<String> {
        val directUrl = selectedPackage?.downloadUrl?.takeIf { it.isNotBlank() } ?: manifest.resolveBestPackageUrl()
        if (directUrl.isNotBlank()) {
            // 审计 1.201：直连优先、镜像兜底（此前镜像先试，坏镜像会先吃掉一次下载机会还可能先送错包）。
            val urls = linkedSetOf<String>()
            urls += directUrl
            urls += mirrorUrlsFor(directUrl, buildConfig.updateMirrorTemplates)
            return urls.filter(String::isNotBlank)
        }
        val downloadUrl = manifest.toLegacyApkDownloadUrl()
        val urls = linkedSetOf<String>()
        urls += downloadUrl
        urls += mirrorUrlsFor(downloadUrl, buildConfig.updateMirrorTemplates)
        return urls.filter(String::isNotBlank)
    }
    private fun UpdateCandidate.resolveDownloadFileName(selectedPackage: UpdateManifestPackage? = null): String {
        val packageFileName = selectedPackage?.fileName?.takeIf { it.isNotBlank() } ?: manifest.resolveBestPackageFileName()
        if (packageFileName.isNotBlank()) return packageFileName
        return FALLBACK_APK_FILE_NAME
    }
    private fun UpdateManifest.resolveBestPackageUrl(): String {
        val target = resolveBestPackageTarget() ?: return ""
        return target.downloadUrl
    }
    private fun UpdateManifest.resolveBestPackageFileName(): String {
        val target = resolveBestPackageTarget() ?: return ""
        if (target.fileName.isNotBlank()) return target.fileName
        return target.downloadUrl.substringAfterLast('/').substringBefore('?')
    }
    private fun UpdateManifest.resolveBestPackageTarget(): UpdateManifestPackage? {
        val available = packages.filter { it.downloadUrl.isNotBlank() }
        if (available.isEmpty()) return null
        // 同分时优先选构建时间戳最新的包，避免在多个历史包并存时永远选中最早上传的旧包。
        val byNewest =
            compareByDescending<UpdateManifestPackage> { packageScore(it.fileName) }
                .thenByDescending { extractBuildStamp(it.fileName) }
        val supportedAbis = Build.SUPPORTED_ABIS?.toList().orEmpty()
        val exactMatch = supportedAbis.firstNotNullOfOrNull { abi ->
            available
                .asSequence()
                .filter { it.abi.equals(abi, ignoreCase = true) }
                .sortedWith(byNewest)
                .firstOrNull()
        }
        if (exactMatch != null) return exactMatch
        val universal = available
            .asSequence()
            .filter { it.isUniversal || it.abi.equals("universal", ignoreCase = true) }
            .sortedWith(byNewest)
            .firstOrNull()
        if (universal != null) return universal
        // 审计 1.201：无精确 ABI 且无 universal 时返回 null，不再任意挑一个 ABI 的包装上（此前会装错 ABI）。
        return null
    }

    /** 从文件名提取构建时间戳（形如 …-202610071820-8cca33.apk 取 202610071820），取不到返回空。 */
    private fun extractBuildStamp(fileName: String): String {
        return BUILD_ID_REGEX.find(fileName)?.groupValues?.getOrNull(1)?.substringBefore('-').orEmpty()
    }
    private fun packageScore(fileName: String): Int {
        val lower = fileName.lowercase()
        val isExtension = "extension" in lower
        val isStandalone = "standalone" in lower
        var score = 0
        if (isExtension == packageProfile.extension) score += 6
        if (isStandalone == packageProfile.standalone) score += 4
        if (!packageProfile.extension && !isExtension) score += 2
        if (!packageProfile.standalone && !isStandalone) score += 1
        return score
    }
    private fun shouldSuppressRepeatedPrompt(source: UpdateSource, candidate: UpdateCandidate): Boolean {
        val current = candidatePromptFingerprint(candidate)
        if (current.isBlank()) return false
        val cached = preferences.getString(promptedKey(source), "").orEmpty()
        return cached == current
    }
    private fun markPrompted(source: UpdateSource, candidate: UpdateCandidate) {
        val fingerprint = candidatePromptFingerprint(candidate)
        if (fingerprint.isBlank()) return
        preferences.edit().putString(promptedKey(source), fingerprint).apply()
    }
    private fun promptedKey(source: UpdateSource): String = "prompted_${source.key}"
    private fun candidatePromptFingerprint(candidate: UpdateCandidate): String {
        val assetName = candidate.manifest.resolveBestPackageFileName().ifBlank { "no-asset" }
        return "${candidate.tag}|$assetName"
    }
    private fun UpdateManifest.toLegacyApkDownloadUrl(): String {
        val releaseUrl = releaseUrl.trim().trimEnd('/')
        val tag = tag.trim()
        if (releaseUrl.isBlank() || tag.isBlank()) {
            error(FlyTxt.Component.Update.Message.MissingReleaseMetadata)
        }
        val marker = "/releases/"
        val markerIndex = releaseUrl.indexOf(marker)
        if (markerIndex < 0) error(FlyTxt.Component.Update.Message.MissingReleaseMetadata)
        val repoUrl = releaseUrl.substring(0, markerIndex)
        return "$repoUrl/releases/download/${Uri.encode(tag)}/${Uri.encode(FALLBACK_APK_FILE_NAME)}"
    }
    /**
     * 本机代理口（mihomo mixed-port 7890）有没有监听：200ms TCP 探活。
     * HOME-52：探活只决定“先试代理”，代理路线失败会回退直连，
     * 占口的其它进程不再能永久堵死更新。
     */
    private fun localProxyOrNull(): java.net.Proxy? {
        return runCatching {
            java.net.Socket().use { socket ->
                socket.connect(java.net.InetSocketAddress("127.0.0.1", 7890), 200)
            }
            java.net.Proxy(
                java.net.Proxy.Type.HTTP,
                java.net.InetSocketAddress("127.0.0.1", 7890),
            )
        }.getOrNull()
    }

    private suspend fun downloadToFile(
        url: String,
        outputFile: File,
        expectedSize: Long = 0L,
        useProxy: Boolean = false,
    ) {
        // HOME-51：下载地址 https 白名单在落盘前再验一次（纵深防御）。
        val parsedUrl = java.net.URL(url)
        require(parsedUrl.protocol.equals("https", ignoreCase = true)) {
            "更新下载地址不是 https，已拒绝"
        }
        val proxy = if (useProxy) localProxyOrNull() else null
        val connection = (if (proxy != null) {
            parsedUrl.openConnection(proxy)
        } else {
            parsedUrl.openConnection()
        }) as java.net.HttpURLConnection
        activeConnection = connection
        try {
            connection.setRequestProperty("User-Agent", updateUserAgent())
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            // HttpURLConnection 不跨协议跟随重定向，https 不会被降级到 http。
            connection.instanceFollowRedirects = true
            val responseCode = connection.responseCode
            if (responseCode !in 200..299) error("HTTP $responseCode")
            val contentLength = connection.contentLength.takeIf { it > 0 }?.toLong()
                ?: expectedSize
            connection.inputStream.use { input ->
                outputFile.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    var total = 0L
                    var lastReportedProgress = -1
                    // HOME-54：总时长上限 + 停滞熔断。旧实现无总超时，
                    // 20 秒涨满 16KB（约 0.8KB/s）即可续命挂数小时。
                    val deadlineMs = System.currentTimeMillis() + MAX_DOWNLOAD_DURATION_MS
                    var stallWindowStart = System.currentTimeMillis()
                    var stallWindowBytes = 0L
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        if (downloadCancelRequested) throw UpdateDownloadCancelledException()
                        coroutineContext.ensureActive()
                        output.write(buffer, 0, read)
                        total += read
                        if (total > MAX_DOWNLOAD_BYTES) {
                            throw IOException("下载文件超过上限（200MB），已中止")
                        }
                        if (contentLength > 0 && total > contentLength) {
                            throw IOException("下载文件大小超过声明长度，已中止")
                        }
                        val nowMs = System.currentTimeMillis()
                        if (nowMs > deadlineMs) {
                            throw IOException("下载超时（超过 30 分钟），切换下载源")
                        }
                        stallWindowBytes += read
                        if (nowMs - stallWindowStart >= STALL_WINDOW_MS) {
                            if (stallWindowBytes < STALL_MIN_BYTES) {
                                throw IOException("下载停滞（20 秒内不足 64KB），切换下载源")
                            }
                            stallWindowStart = nowMs
                            stallWindowBytes = 0
                        }
                        // HOME-54：校验完成前进度封顶 99%，不再提前显示 100%。
                        val progress = if (contentLength > 0) {
                            ((total * 100) / contentLength).toInt().coerceIn(0, 99)
                        } else {
                            0
                        }
                        if (progress != lastReportedProgress) {
                            lastReportedProgress = progress
                            _downloadProgress.value = UpdateDownloadProgress(
                                isDownloading = true,
                                progress = progress,
                                message = if (progress > 0) {
                                    FlyTxt.Component.Update.Message.DownloadingWithProgress.format(progress)
                                } else {
                                    FlyTxt.Component.Update.Message.Downloading
                                },
                            )
                        }
                    }
                    if (contentLength > 0 && total != contentLength) {
                        throw IOException("下载不完整：期望 $contentLength 字节，实际 $total 字节")
                    }
                }
            }
        } catch (throwable: CancellationException) {
            if (downloadCancelRequested) {
                throw UpdateDownloadCancelledException()
            }
            throw throwable
        } catch (throwable: IOException) {
            // cancelDownload 断开连接会让阻塞读抛 IOException，归一为取消。
            if (downloadCancelRequested) {
                throw UpdateDownloadCancelledException()
            }
            throw throwable
        } finally {
            if (activeConnection === connection) {
                activeConnection = null
            }
            connection.disconnect()
        }
    }

    /**
     * HOME-51：拉起安装器前的终验。大小、SHA-256（资产有 digest 时）、
     * 包名、versionCode（不低于本机，防同签名旧版降级）、签名证书
     * （与本机已装包一致）全部通过才放行；任一不可知都 fail-closed。
     */
    private fun verifyDownloadedFile(file: File, target: DownloadTarget) {
        if (target.expectedSize > 0 && file.length() != target.expectedSize) {
            error("下载文件大小不符：期望 ${target.expectedSize}，实际 ${file.length()}")
        }
        if (target.sha256.isNotBlank()) {
            val actual = sha256Hex(file)
            if (!actual.equals(target.sha256.trim(), ignoreCase = true)) {
                error("下载文件 SHA-256 不符")
            }
        }
        val packageManager = appContext.packageManager
        val archiveInfo = packageArchiveInfo(packageManager, file.absolutePath)
            ?: error("下载文件不是有效的 APK，已拒绝安装")
        if (archiveInfo.packageName != appContext.packageName) {
            error("下载包包名不符（${archiveInfo.packageName}），已拒绝安装")
        }
        val installedInfo = runCatching {
            packageInfo(packageManager, appContext.packageName)
        }.getOrNull() ?: error("无法读取本机包信息，已拒绝安装")
        val archiveVersionCode = versionCodeOf(archiveInfo)
        val installedVersionCode = versionCodeOf(installedInfo)
        if (archiveVersionCode < installedVersionCode) {
            error(
                "下载包版本低于本机（$archiveVersionCode < $installedVersionCode），" +
                    "已拒绝降级安装",
            )
        }
        val archiveSigners = signingCertificates(archiveInfo)
        val installedSigners = signingCertificates(installedInfo)
        if (archiveSigners.isEmpty() || installedSigners.isEmpty() ||
            archiveSigners != installedSigners
        ) {
            error("下载包签名与本机不一致，已拒绝安装")
        }
    }

    private fun packageArchiveInfo(
        packageManager: PackageManager,
        path: String,
    ): PackageInfo? {
        val flags = signingFlags()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageArchiveInfo(
                path,
                PackageManager.PackageInfoFlags.of(flags.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageArchiveInfo(path, flags)
        }
    }

    private fun packageInfo(
        packageManager: PackageManager,
        packageName: String,
    ): PackageInfo {
        val flags = signingFlags()
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getPackageInfo(
                packageName,
                PackageManager.PackageInfoFlags.of(flags.toLong()),
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, flags)
        }
    }

    private fun signingFlags(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }

    private fun versionCodeOf(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }

    /** 签名证书字节集合；取不到返回空集，由调用方 fail-closed。 */
    private fun signingCertificates(info: PackageInfo): Set<String> {
        val certificates: List<ByteArray> = if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        ) {
            val signingInfo = info.signingInfo ?: return emptySet()
            // 只比当前签名者集合，不比轮换历史（已装包历史含旧证书会误判）。
            signingInfo.apkContentsSigners?.map { it.toByteArray() } ?: emptyList()
        } else {
            @Suppress("DEPRECATION")
            info.signatures?.map { it.toByteArray() } ?: emptyList()
        }
        return certificates.map { bytes ->
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
        }.toSet()
    }

    private fun sha256Hex(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            var read: Int
            while (input.read(buffer).also { read = it } != -1) {
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    private fun openInstaller(file: File) {
        val uri = FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}.fileprovider",
            file,
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        appContext.startActivity(intent)
    }
    private fun updateUserAgent(): String {
        return "${buildConfig.userAgentAppName}/${buildConfig.versionName}"
    }
    private companion object {
        private const val TAG = "GitHubUpdateManager"
        const val MAX_DOWNLOAD_BYTES = 200L * 1024L * 1024L
        const val MAX_DOWNLOAD_DURATION_MS = 30L * 60L * 1000L
        const val STALL_WINDOW_MS = 20_000L
        const val STALL_MIN_BYTES = 64L * 1024L
        val VERSION_REGEX = Regex(
            """(?<![0-9A-Za-z.])[vV]?(\d+\.\d+(?:\.\d+){0,2}(?:[-.][0-9A-Za-z]+(?:\.[0-9A-Za-z]+)*)?)""",
        )
        val BUILD_STAMP_FORMATTER: DateTimeFormatter =
            DateTimeFormatter.ofPattern("yyyyMMddHHmm")
        const val FALLBACK_APK_FILE_NAME = "FlyCat-release.apk"
        const val AUTO_CHECK_INTERVAL_MS = 1 * 60 * 60 * 1000L
        const val PREFERENCE_FILE = "update_preferences"
        val BUILD_ID_REGEX = Regex("([0-9]{12}-[0-9a-fA-F]{5,8})\\.apk$")
        val REGEX_X86_64 = Regex("(^|[^a-z])x86_64([^a-z]|$)")
        val REGEX_X86 = Regex("(^|[^a-z])x86([^a-z]|$)")
        val RELEASE_ABI_MARKERS = listOf("arm64-v8a", "armeabi-v7a", "x86_64", "x86", "universal")
    }
}

private data class PackageProfile(
    val extension: Boolean,
    val standalone: Boolean,
) {
    companion object {
        fun fromPackageName(packageName: String): PackageProfile {
            val lower = packageName.lowercase()
            return PackageProfile(
                extension = ".extension" in lower || "extension" in lower,
                standalone = ".standalone" in lower || "standalone" in lower,
            )
        }
    }
}

internal class UpdateDownloadCancelledException : IOException(FlyTxt.Component.Button.Cancel)

internal fun Throwable.isUpdateDownloadCancelled(): Boolean =
    this is UpdateDownloadCancelledException || message == FlyTxt.Component.Button.Cancel
