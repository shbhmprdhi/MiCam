package com.example.core.updater

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class UpdateChannel(val label: String, val apiValue: String) {
    STABLE("Stable", "stable"),
    BETA("Beta", "beta");

    companion object {
        fun fromStored(raw: String?): UpdateChannel =
            if (raw.equals("BETA", ignoreCase = true)) BETA else STABLE
    }
}

@Serializable
data class UpdateManifest(
    val channel: String = "stable",
    val versionName: String,
    val versionCode: Long,
    val apkName: String = "",
    val apkUrl: String = "",
    val sha256: String = "",
    val sizeBytes: Long = 0L,
    val publishedAtIso: String = "",
    val changelog: List<String> = emptyList()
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
    val channel: UpdateChannel,
    val versionName: String,
    val versionCode: Long,
    val apkName: String,
    val apkUrl: String,
    val sha256: String,
    val sizeBytes: Long,
    val publishedAtIso: String,
    val changelog: List<String>,
    val isMeteredConnection: Boolean = false
)

sealed interface UpdateUiState {
    data object Idle : UpdateUiState
    data object Checking : UpdateUiState
    data class UpToDate(val message: String) : UpdateUiState
    data class DowngradeBlocked(val message: String) : UpdateUiState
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
        return if (expectedFileName == null) firstValid else firstValid
    }
}

object ReleaseChannelSelector {
    /**
     * Selects the best update candidate for [selectedChannel] from parsed manifests.
     * - On STABLE: considers only stable manifests; blocks downgrade if current build is a newer Beta.
     * - On BETA: compares newest Beta and newest Stable and picks the higher `versionCode`.
     */
    fun selectBest(
        manifests: List<UpdateManifest>,
        selectedChannel: UpdateChannel,
        currentVersionCode: Long,
        currentVersionName: String,
        skippedVersionCode: Long,
        ignoreSkipped: Boolean = false
    ): SelectionResult {
        val eligible = manifests.filter { m ->
            val isBeta = m.channel.equals("beta", ignoreCase = true) ||
                m.versionName.contains("-beta", ignoreCase = true)
            when (selectedChannel) {
                UpdateChannel.STABLE -> !isBeta
                UpdateChannel.BETA -> true
            }
        }
        val best = eligible.maxByOrNull { it.versionCode }
            ?: return SelectionResult.None

        val targetChannel = if (best.channel.equals("beta", ignoreCase = true) ||
            best.versionName.contains("-beta", ignoreCase = true)
        ) UpdateChannel.BETA else UpdateChannel.STABLE

        if (selectedChannel == UpdateChannel.STABLE &&
            Semver.isDowngradeBlocked(
                currentVersionCode = currentVersionCode,
                currentVersionName = currentVersionName,
                targetVersionCode = best.versionCode,
                targetVersionName = best.versionName,
                targetChannel = targetChannel
            )
        ) {
            return SelectionResult.DowngradeBlocked(
                "On newer Beta — you'll move to Stable on the next Stable release"
            )
        }

        if (best.versionCode <= currentVersionCode) {
            return SelectionResult.UpToDate
        }
        if (!ignoreSkipped && best.versionCode == skippedVersionCode) {
            return SelectionResult.Skipped
        }

        val combinedNotes = eligible
            .filter { it.versionCode > currentVersionCode }
            .sortedByDescending { it.versionCode }
            .flatMap { m -> m.changelog.map { note -> if (eligible.size > 1) "v${m.versionName}: $note" else note } }
            .distinct()
            .take(12)

        return SelectionResult.Found(
            UpdateCandidate(
                channel = targetChannel,
                versionName = best.versionName,
                versionCode = best.versionCode,
                apkName = best.apkName.ifBlank { "MiCam-v${best.versionName}.apk" },
                apkUrl = best.apkUrl,
                sha256 = best.sha256.lowercase(),
                sizeBytes = best.sizeBytes,
                publishedAtIso = best.publishedAtIso,
                changelog = if (combinedNotes.isNotEmpty()) combinedNotes else best.changelog
            )
        )
    }

    sealed interface SelectionResult {
        data object None : SelectionResult
        data object UpToDate : SelectionResult
        data object Skipped : SelectionResult
        data class DowngradeBlocked(val message: String) : SelectionResult
        data class Found(val candidate: UpdateCandidate) : SelectionResult
    }
}
