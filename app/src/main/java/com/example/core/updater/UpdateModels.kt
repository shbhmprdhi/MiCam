package com.example.core.updater

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Manifest matching `update-stable.json` published by `.github/workflows/stable-release.yml`.
 */
@Serializable
data class UpdateManifest(
    val versionName: String,
    val versionCode: Long = 0L,
    val apkName: String = "",
    val sizeBytes: Long = 0L,
    val sha256: String = "",
    val publishedAt: String = "",
    val notes: String = "",
    val downloadUrl: String = ""
)

@Serializable
data class GitHubReleaseAsset(
    val name: String = "",
    val size: Long = 0L,
    @SerialName("browser_download_url")
    val browserDownloadUrl: String = "",
    val url: String = ""
)

@Serializable
data class GitHubReleaseDto(
    @SerialName("tag_name")
    val tagName: String = "",
    val name: String = "",
    val prerelease: Boolean = false,
    val draft: Boolean = false,
    val body: String = "",
    @SerialName("published_at")
    val publishedAt: String = "",
    val assets: List<GitHubReleaseAsset> = emptyList()
)

data class UpdateCandidate(
    val versionName: String,
    val versionCode: Long,
    val apkName: String,
    val downloadUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val publishedAt: String,
    val changelog: List<String>,
    val isMeteredConnection: Boolean = false
)

sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState
    data class UpToDate(val message: String) : UpdateUiState
    data class Available(val candidate: UpdateCandidate) : UpdateUiState
    data class Downloading(
        val candidate: UpdateCandidate,
        val downloadedBytes: Long,
        val totalBytes: Long,
        val speedBytesPerSec: Long
    ) : UpdateUiState
    data class ReadyToInstall(val candidate: UpdateCandidate, val apkPath: String) : UpdateUiState
    data class NeedsInstallPermission(val candidate: UpdateCandidate, val apkPath: String) : UpdateUiState
    data class Error(val message: String) : UpdateUiState
}

object Sha256SumsParser {
    private val HEX_64 = Regex("^[a-fA-F0-9]{64}$")

    fun parse(content: String, expectedFileName: String? = null): String? {
        val lines = content.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }
        var firstValid: String? = null
        for (line in lines) {
            val parts = line.split(Regex("\\s+"), limit = 2)
            if (parts.isEmpty()) continue
            val digest = parts[0].lowercase()
            if (!HEX_64.matches(digest)) continue
            if (firstValid == null) firstValid = digest
            if (expectedFileName != null && parts.size == 2) {
                val fileToken = parts[1].trimStart('*', ' ')
                if (fileToken == expectedFileName || fileToken.endsWith("/$expectedFileName")) {
                    return digest
                }
            }
        }
        return if (expectedFileName == null) firstValid else null
    }
}

object StableUpdateSelector {

    fun notesToBullets(raw: String, maxItems: Int = 12): List<String> =
        raw.lineSequence()
            .map { it.trim().trimStart('-', '*', ' ') }
            .filter { it.isNotEmpty() && !it.startsWith("---") }
            .take(maxItems)
            .toList()

    /**
     * Compares [manifest] against the installed build strictly by `versionCode`,
     * falling back to semantic version comparison when `versionCode` is missing or equal.
     */
    fun evaluate(
        manifest: UpdateManifest,
        currentVersionCode: Long,
        currentVersionName: String,
        skippedVersionCode: Long,
        ignoreSkipped: Boolean = false
    ): SelectionResult {
        val isNewer = when {
            manifest.versionCode > 0L && manifest.versionCode != currentVersionCode ->
                manifest.versionCode > currentVersionCode
            else -> {
                val cur = Semver.parseOrNull(currentVersionName)
                val tgt = Semver.parseOrNull(manifest.versionName)
                cur != null && tgt != null && tgt > cur
            }
        }
        if (!isNewer) return SelectionResult.UpToDate

        if (!ignoreSkipped && manifest.versionCode > 0L && manifest.versionCode == skippedVersionCode) {
            return SelectionResult.Skipped
        }

        val bullets = notesToBullets(manifest.notes)
        return SelectionResult.Found(
            UpdateCandidate(
                versionName = manifest.versionName,
                versionCode = manifest.versionCode,
                apkName = manifest.apkName.ifBlank { "Chowkidaar-v${manifest.versionName}.apk" },
                downloadUrl = manifest.downloadUrl,
                sha256 = manifest.sha256.lowercase(),
                sizeBytes = manifest.sizeBytes,
                publishedAt = manifest.publishedAt,
                changelog = bullets
            )
        )
    }

    sealed interface SelectionResult {
        data object UpToDate : SelectionResult
        data object Skipped : SelectionResult
        data class Found(val candidate: UpdateCandidate) : SelectionResult
    }
}
