package com.example.core.updater

import android.content.Context
import android.content.Intent
import android.net.Network
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.example.core.data.BootGate
import com.example.core.logging.LogSanitizer
import com.example.core.network.NetworkMonitor
import com.example.core.protocol.ConnectionTraceLog
import com.example.core.protocol.TraceTag
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Dual-channel public-repo-friendly GitHub Releases updater (`core.updater`).
 *
 * - Strictly gated behind [BootGate.awaitPhase1] so cold boot stays offline-WLAN-first.
 * - Uses a SoftAP-safe [OkHttpClient] pinned to the validated upstream internet [Network]
 *   (NEVER calls `bindProcessToNetwork()`).
 * - Requires NO GitHub PAT for public repositories (`update-stable.json` direct download on Stable;
 *   `releases?per_page=10` with `If-None-Match` ETag caching on Beta).
 * - Verifies exact SHA-256 before renaming `.apk.part` -> `.apk` or launching package installer.
 */
class GitHubReleaseUpdater(
    private val context: Context,
    private val networkMonitor: NetworkMonitor,
    private val currentVersionCode: Long,
    private val currentVersionName: String
) {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val _state = MutableStateFlow<UpdateUiState>(UpdateUiState.Idle)
    val state: StateFlow<UpdateUiState> = _state.asStateFlow()

    @Volatile
    private var rateLimitBackoffUntilMs: Long = 0L

    private fun buildPinnedClient(network: Network?, timeoutSec: Long = 20L): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(timeoutSec, TimeUnit.SECONDS)
            .readTimeout(timeoutSec, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
        if (network != null) {
            builder.socketFactory(network.socketFactory)
        }
        return builder.build()
    }

    private fun Request.Builder.withOptionalPat(pat: String): Request.Builder {
        header("User-Agent", "MiCam-Updater/$currentVersionName")
        if (pat.isNotBlank()) {
            header("Authorization", "Bearer ${pat.trim()}")
        }
        return this
    }

    private fun trace(msg: String) {
        ConnectionTraceLog.info(TraceTag.UPDATE, LogSanitizer.sanitize(msg))
    }

    private fun traceError(msg: String, err: Throwable? = null) {
        ConnectionTraceLog.error(TraceTag.UPDATE, LogSanitizer.sanitize(msg), err)
    }

    /**
     * Removes stale downloaded APKs and leftover `.part` files from `cacheDir/updates/`.
     */
    fun pruneCachedApks(keepFileName: String? = null) {
        runCatching {
            val dir = File(context.cacheDir, UPDATES_DIR)
            if (!dir.exists()) return
            dir.listFiles()?.forEach { file ->
                if (keepFileName == null || file.name != keepFileName) {
                    file.delete()
                }
            }
        }
    }

    fun autoCheckIntervalMs(channel: UpdateChannel): Long = when (channel) {
        UpdateChannel.STABLE -> STABLE_CHECK_INTERVAL_MS
        UpdateChannel.BETA -> BETA_CHECK_INTERVAL_MS
    }

    fun dismissSheet() {
        val cur = _state.value
        if (cur is UpdateUiState.Available ||
            cur is UpdateUiState.ReadyToInstall ||
            cur is UpdateUiState.NeedsInstallPermission ||
            cur is UpdateUiState.DowngradeBlocked ||
            cur is UpdateUiState.Error
        ) {
            _state.value = UpdateUiState.Idle
        }
    }

    suspend fun checkForUpdates(
        repoSlug: String,
        channel: UpdateChannel,
        skippedVersionCode: Long,
        cachedEtag: String,
        optionalPat: String,
        isManual: Boolean,
        lastCheckMs: Long,
        onMetaUpdated: suspend (newCheckMs: Long, newEtag: String) -> Unit
    ) {
        val slug = sanitizeRepoSlug(repoSlug)
        if (slug == null) {
            if (isManual) {
                _state.value = UpdateUiState.Error("Enter a valid public GitHub repo (owner/repo).")
            }
            return
        }

        // Strict Phase 1 gate: never race cold camera startup
        BootGate.awaitPhase1()

        val now = System.currentTimeMillis()
        if (!isManual) {
            val interval = autoCheckIntervalMs(channel)
            if (lastCheckMs > 0L && now - lastCheckMs < interval) {
                return
            }
            if (now < rateLimitBackoffUntilMs) {
                trace("Auto-check skipped: rate-limit backoff active")
                return
            }
        } else if (now < rateLimitBackoffUntilMs) {
            val waitSec = ((rateLimitBackoffUntilMs - now) / 1000L).coerceAtLeast(1L)
            _state.value = UpdateUiState.Error("GitHub rate limit active. Try again in ${waitSec}s.")
            return
        }

        val netStatus = networkMonitor.status.value
        if (!netStatus.upstreamConnected) {
            if (isManual) {
                _state.value = UpdateUiState.Error("No validated internet upstream available.")
            }
            return
        }

        _state.value = UpdateUiState.Checking
        trace("Checking $slug (${channel.label}, manual=$isManual, auth=${if (optionalPat.isNotBlank()) "pat" else "public"})")

        withContext(Dispatchers.IO) {
            runCatching {
                val client = buildPinnedClient(netStatus.upstreamNetwork)
                val (manifests, newEtag, notModified) = when (channel) {
                    UpdateChannel.STABLE -> fetchStableManifest(client, slug, optionalPat)
                    UpdateChannel.BETA -> fetchBetaAndStableManifests(client, slug, cachedEtag, optionalPat)
                }

                onMetaUpdated(now, newEtag.ifBlank { cachedEtag })

                if (notModified) {
                    trace("HTTP 304 Not Modified (ETag cache hit)")
                    if (isManual) {
                        _state.value = UpdateUiState.UpToDate("You're on the latest ${channel.label} ($currentVersionName).")
                    } else {
                        _state.value = UpdateUiState.Idle
                    }
                    return@runCatching
                }

                if (manifests.isEmpty()) {
                    trace("No published ${channel.label} releases found")
                    _state.value = if (isManual) {
                        UpdateUiState.UpToDate("No published ${channel.label} release found yet.")
                    } else {
                        UpdateUiState.Idle
                    }
                    return@runCatching
                }

                when (val sel = ReleaseChannelSelector.selectBest(
                    manifests = manifests,
                    selectedChannel = channel,
                    currentVersionCode = currentVersionCode,
                    currentVersionName = currentVersionName,
                    skippedVersionCode = skippedVersionCode,
                    ignoreSkipped = isManual
                )) {
                    is ReleaseChannelSelector.SelectionResult.Found -> {
                        val enriched = sel.candidate.copy(isMeteredConnection = !netStatus.upstreamUnmetered)
                        trace("Update available: v${enriched.versionName} (${enriched.channel.label}, code=${enriched.versionCode}, metered=${enriched.isMeteredConnection})")
                        _state.value = UpdateUiState.Available(enriched)
                    }
                    is ReleaseChannelSelector.SelectionResult.DowngradeBlocked -> {
                        trace("Downgrade blocked on Stable: ${sel.message}")
                        _state.value = UpdateUiState.DowngradeBlocked(sel.message)
                    }
                    ReleaseChannelSelector.SelectionResult.Skipped -> {
                        trace("Latest update matches skipped versionCode=$skippedVersionCode")
                        _state.value = UpdateUiState.Idle
                    }
                    ReleaseChannelSelector.SelectionResult.UpToDate,
                    ReleaseChannelSelector.SelectionResult.None -> {
                        trace("Already up to date ($currentVersionName / code=$currentVersionCode)")
                        _state.value = if (isManual) {
                            UpdateUiState.UpToDate("Up to date — MiCam v$currentVersionName (${channel.label}).")
                        } else {
                            UpdateUiState.Idle
                        }
                    }
                }
            }.onFailure { err ->
                traceError("Update check failed", err)
                _state.value = if (isManual) {
                    UpdateUiState.Error(LogSanitizer.sanitize(err.message ?: "Update check failed"))
                } else {
                    UpdateUiState.Idle
                }
            }
        }
    }

    private data class FetchResult(
        val manifests: List<UpdateManifest>,
        val etag: String,
        val notModified: Boolean
    )

    private fun fetchStableManifest(
        client: OkHttpClient,
        slug: String,
        pat: String
    ): FetchResult {
        // For public repos, direct download avoids GitHub API rate limits completely.
        val directUrl = "https://github.com/$slug/releases/latest/download/update-stable.json"
        if (pat.isBlank()) {
            val req = Request.Builder().url(directUrl).header("User-Agent", "MiCam-Updater/$currentVersionName").build()
            client.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string().orEmpty()
                    val manifest = json.decodeFromString<UpdateManifest>(body)
                    return FetchResult(listOf(manifest), "", false)
                }
                if (resp.code == 404) {
                    return FetchResult(emptyList(), "", false)
                }
            }
        }

        // Fallback / PAT path via GitHub Releases API
        val apiUrl = "https://api.github.com/repos/$slug/releases/latest"
        val req = Request.Builder()
            .url(apiUrl)
            .header("Accept", "application/vnd.github+json")
            .withOptionalPat(pat)
            .build()
        client.newCall(req).execute().use { resp ->
            handleRateLimitIfAny(resp.code, resp.header("Retry-After"), resp.header("X-RateLimit-Reset"))
            if (resp.code == 404) return FetchResult(emptyList(), "", false)
            if (!resp.isSuccessful) throw IllegalStateException("GitHub returned HTTP ${resp.code}")
            val release = json.decodeFromString<GitHubReleaseDto>(resp.body?.string().orEmpty())
            val manifest = releaseToManifest(client, release, pat)
            return FetchResult(listOfNotNull(manifest), resp.header("ETag").orEmpty(), false)
        }
    }

    private fun fetchBetaAndStableManifests(
        client: OkHttpClient,
        slug: String,
        cachedEtag: String,
        pat: String
    ): FetchResult {
        val apiUrl = "https://api.github.com/repos/$slug/releases?per_page=10"
        val reqBuilder = Request.Builder()
            .url(apiUrl)
            .header("Accept", "application/vnd.github+json")
            .withOptionalPat(pat)
        if (cachedEtag.isNotBlank()) {
            reqBuilder.header("If-None-Match", cachedEtag)
        }
        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (resp.code == 304) {
                return FetchResult(emptyList(), cachedEtag, true)
            }
            handleRateLimitIfAny(resp.code, resp.header("Retry-After"), resp.header("X-RateLimit-Reset"))
            if (resp.code == 404) return FetchResult(emptyList(), "", false)
            if (!resp.isSuccessful) throw IllegalStateException("GitHub returned HTTP ${resp.code}")

            val etag = resp.header("ETag").orEmpty()
            val releases = json.decodeFromString<List<GitHubReleaseDto>>(resp.body?.string().orEmpty())
                .filter { !it.draft }
            val manifests = releases.mapNotNull { releaseToManifest(client, it, pat) }
            return FetchResult(manifests, etag, false)
        }
    }

    private fun releaseToManifest(
        client: OkHttpClient,
        release: GitHubReleaseDto,
        pat: String
    ): UpdateManifest? {
        val manifestAsset = release.assets.firstOrNull {
            it.name == "update-beta.json" || it.name == "update-stable.json"
        }
        if (manifestAsset != null) {
            val url = if (pat.isNotBlank() && manifestAsset.url.isNotBlank()) manifestAsset.url else manifestAsset.browserDownloadUrl
            val req = Request.Builder()
                .url(url)
                .apply {
                    if (pat.isNotBlank() && manifestAsset.url.isNotBlank()) {
                        header("Accept", "application/octet-stream")
                    }
                }
                .withOptionalPat(pat)
                .build()
            val parsed = runCatching {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null
                    else json.decodeFromString<UpdateManifest>(resp.body?.string().orEmpty())
                }
            }.getOrNull()
            if (parsed != null) return parsed
        }

        // Minimal fallback if manifest asset is absent but APK + SHA256SUMS.txt exist
        val apkAsset = release.assets.firstOrNull { it.name.endsWith(".apk", ignoreCase = true) } ?: return null
        val sumsAsset = release.assets.firstOrNull { it.name == "SHA256SUMS.txt" }
        val sha256 = sumsAsset?.let { asset ->
            runCatching {
                val req = Request.Builder().url(asset.browserDownloadUrl).withOptionalPat(pat).build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) null
                    else Sha256SumsParser.parse(resp.body?.string().orEmpty(), apkAsset.name)
                }
            }.getOrNull()
        }.orEmpty()
        if (sha256.length != 64) return null

        val cleanVersion = release.tagName.removePrefix("v")
        val bullets = release.body.lineSequence()
            .map { it.trim().trimStart('-', '*', ' ') }
            .filter { it.isNotEmpty() && !it.startsWith("---") }
            .take(8)
            .toList()

        return UpdateManifest(
            channel = if (release.prerelease) "beta" else "stable",
            versionName = cleanVersion,
            versionCode = currentVersionCode, // Cannot verify monotonicity without manifest
            apkName = apkAsset.name,
            apkUrl = apkAsset.browserDownloadUrl,
            sha256 = sha256,
            sizeBytes = apkAsset.size,
            publishedAtIso = release.publishedAt,
            changelog = bullets
        )
    }

    private fun handleRateLimitIfAny(code: Int, retryAfterHeader: String?, resetHeader: String?) {
        if (code == 403 || code == 429) {
            val nowSec = System.currentTimeMillis() / 1000L
            val retrySec = retryAfterHeader?.toLongOrNull()
                ?: resetHeader?.toLongOrNull()?.let { (it - nowSec).coerceAtLeast(30L) }
                ?: 120L
            rateLimitBackoffUntilMs = System.currentTimeMillis() + (retrySec.coerceIn(30L, 1800L) * 1000L)
            throw IllegalStateException("GitHub rate limit reached (HTTP $code). Backing off ${retrySec}s.")
        }
    }

    /**
     * Streams the APK into `cacheDir/updates/<apkName>.part`, verifies SHA-256 exactly,
     * aborts and deletes on mismatch, then checks unknown-app install permission.
     */
    suspend fun downloadAndVerify(candidate: UpdateCandidate, optionalPat: String) {
        if (candidate.sha256.length != 64) {
            _state.value = UpdateUiState.Error("Missing valid SHA-256 checksum; download refused.")
            return
        }
        val netStatus = networkMonitor.status.value
        if (!netStatus.upstreamConnected) {
            _state.value = UpdateUiState.Error("No validated internet upstream for download.")
            return
        }

        val safeName = candidate.apkName.replace(Regex("[^A-Za-z0-9._-]"), "_")
            .ifBlank { "MiCam-v${candidate.versionName}.apk" }
        val updatesDir = File(context.cacheDir, UPDATES_DIR).apply { mkdirs() }
        pruneCachedApks()
        val partFile = File(updatesDir, "$safeName.part")
        val finalFile = File(updatesDir, safeName)

        trace("Downloading $safeName (${candidate.sizeBytes / (1024 * 1024)} MB)")
        _state.value = UpdateUiState.Downloading(candidate, 0L, candidate.sizeBytes, 0L)

        withContext(Dispatchers.IO) {
            val result = runCatching {
                val client = buildPinnedClient(netStatus.upstreamNetwork, timeoutSec = 60L)
                val req = Request.Builder()
                    .url(candidate.apkUrl)
                    .withOptionalPat(optionalPat)
                    .build()

                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("Download failed (HTTP ${resp.code})")
                    val body = resp.body ?: throw IllegalStateException("Empty download response")
                    val totalBytes = body.contentLength().takeIf { it > 0 } ?: candidate.sizeBytes
                    val digest = MessageDigest.getInstance("SHA-256")
                    var downloaded = 0L
                    var lastEmitMs = System.currentTimeMillis()
                    var lastBytes = 0L
                    val buf = ByteArray(32 * 1024)

                    body.byteStream().use { input ->
                        FileOutputStream(partFile).use { output ->
                            while (true) {
                                val n = input.read(buf)
                                if (n <= 0) break
                                output.write(buf, 0, n)
                                digest.update(buf, 0, n)
                                downloaded += n
                                val now = System.currentTimeMillis()
                                if (now - lastEmitMs >= 180L) {
                                    val elapsedSec = ((now - lastEmitMs) / 1000.0).coerceAtLeast(0.05)
                                    val speed = ((downloaded - lastBytes) / elapsedSec).toLong()
                                    _state.value = UpdateUiState.Downloading(candidate, downloaded, totalBytes, speed)
                                    lastEmitMs = now
                                    lastBytes = downloaded
                                }
                            }
                            output.flush()
                        }
                    }

                    val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actualSha.equals(candidate.sha256, ignoreCase = true)) {
                        partFile.delete()
                        throw SecurityException("SHA-256 mismatch — downloaded file aborted and deleted.")
                    }

                    if (finalFile.exists()) finalFile.delete()
                    if (!partFile.renameTo(finalFile)) {
                        partFile.copyTo(finalFile, overwrite = true)
                        partFile.delete()
                    }
                    trace("SHA-256 verified OK for $safeName ($downloaded bytes)")
                    finalFile
                }
            }

            result.onSuccess { file ->
                if (canInstallPackages()) {
                    _state.value = UpdateUiState.ReadyToInstall(candidate, file.absolutePath)
                    launchInstallIntent(file)
                } else {
                    _state.value = UpdateUiState.NeedsInstallPermission(candidate, file.absolutePath)
                }
            }.onFailure { err ->
                runCatching { partFile.delete() }
                traceError("Update download failed", err)
                _state.value = UpdateUiState.Error(LogSanitizer.sanitize(err.message ?: "Download failed"))
            }
        }
    }

    fun canInstallPackages(): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.packageManager.canRequestPackageInstalls()
        } else {
            true
        }

    fun buildManageUnknownSourcesIntent(): Intent =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

    fun launchInstallFromPath(apkPath: String): Boolean {
        val file = File(apkPath)
        if (!file.exists()) {
            _state.value = UpdateUiState.Error("Verified APK file is no longer in cache.")
            return false
        }
        return if (canInstallPackages()) {
            launchInstallIntent(file)
        } else {
            runCatching { context.startActivity(buildManageUnknownSourcesIntent()) }
            false
        }
    }

    private fun launchInstallIntent(apkFile: File): Boolean = runCatching {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apkFile
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
        trace("Launched installer for ${apkFile.name}")
        true
    }.onFailure { err ->
        traceError("Failed to launch installer", err)
        _state.value = UpdateUiState.Error("Could not launch installer: ${err.message}")
    }.getOrDefault(false)

    companion object {
        private const val UPDATES_DIR = "updates"
        private const val STABLE_CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L // 12h
        private const val BETA_CHECK_INTERVAL_MS = 3L * 60L * 60L * 1000L    // 3h
        private val REPO_SLUG_REGEX = Regex("^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$")

        fun sanitizeRepoSlug(raw: String?): String? {
            val cleaned = raw?.trim()
                ?.removePrefix("https://github.com/")
                ?.removePrefix("http://github.com/")
                ?.removeSuffix(".git")
                ?.trim('/')
                .orEmpty()
            return cleaned.takeIf { REPO_SLUG_REGEX.matches(it) }
        }
    }
}
