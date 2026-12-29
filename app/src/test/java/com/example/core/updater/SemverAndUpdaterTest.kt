package com.example.core.updater

import com.example.core.logging.LogSanitizer
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SemverAndUpdaterTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun semver_parsesAndComparesStableAndBeta() {
        val beta1 = Semver.parseOrNull("v2026.12.28-beta.1")
        val beta2 = Semver.parseOrNull("2026.12.28-beta.2")
        val stable = Semver.parseOrNull("2026.12.28")
        val newerStable = Semver.parseOrNull("2027.01.01")

        assertNotNull(beta1)
        assertNotNull(beta2)
        assertNotNull(stable)
        assertNotNull(newerStable)
        assertTrue(beta1!!.isPrerelease)
        assertFalse(stable!!.isPrerelease)

        assertTrue(beta1 < beta2!!)
        assertTrue(beta2 < stable)
        assertTrue(stable < newerStable!!)
    }

    @Test
    fun downgradeBlock_blocksOlderStableWhenOnNewerBeta() {
        val blocked = Semver.isDowngradeBlocked(
            currentVersionCode = 5000L,
            currentVersionName = "2026.12.28-beta.5",
            targetVersionCode = 4900L,
            targetVersionName = "2026.12.20",
            targetChannel = UpdateChannel.STABLE
        )
        assertTrue(blocked)

        val allowedNewerStable = Semver.isDowngradeBlocked(
            currentVersionCode = 5000L,
            currentVersionName = "2026.12.28-beta.5",
            targetVersionCode = 5100L,
            targetVersionName = "2026.12.29",
            targetChannel = UpdateChannel.STABLE
        )
        assertFalse(allowedNewerStable)
    }

    @Test
    fun channelSelector_filtersAndPicksHighestVersionCodeOnBeta() {
        val stableOld = UpdateManifest(
            channel = "stable",
            versionName = "1.1.0",
            versionCode = 110L,
            changelog = listOf("Stable fix")
        )
        val betaNew = UpdateManifest(
            channel = "beta",
            versionName = "2026.12.28-beta.3",
            versionCode = 200L,
            changelog = listOf("Beta feature")
        )
        val stableNewer = UpdateManifest(
            channel = "stable",
            versionName = "1.2.0",
            versionCode = 250L,
            changelog = listOf("Newer stable")
        )

        // On Stable channel: ignore betaNew (200), pick stableOld (110) if newer than current (100)
        val stableSel = ReleaseChannelSelector.selectBest(
            manifests = listOf(stableOld, betaNew),
            selectedChannel = UpdateChannel.STABLE,
            currentVersionCode = 100L,
            currentVersionName = "1.0.0",
            skippedVersionCode = 0L
        )
        assertTrue(stableSel is ReleaseChannelSelector.SelectionResult.Found)
        assertEquals("1.1.0", (stableSel as ReleaseChannelSelector.SelectionResult.Found).candidate.versionName)

        // On Beta channel: pick higher versionCode between beta (200) and stable (250) -> 250
        val betaSel = ReleaseChannelSelector.selectBest(
            manifests = listOf(stableOld, betaNew, stableNewer),
            selectedChannel = UpdateChannel.BETA,
            currentVersionCode = 190L,
            currentVersionName = "2026.12.28-beta.2",
            skippedVersionCode = 0L
        )
        assertTrue(betaSel is ReleaseChannelSelector.SelectionResult.Found)
        assertEquals("1.2.0", (betaSel as ReleaseChannelSelector.SelectionResult.Found).candidate.versionName)
        assertEquals(UpdateChannel.STABLE, betaSel.candidate.channel)

        // On Stable channel when already on newer Beta (code 220 > 110): downgrade blocked
        val blockedSel = ReleaseChannelSelector.selectBest(
            manifests = listOf(stableOld, betaNew),
            selectedChannel = UpdateChannel.STABLE,
            currentVersionCode = 220L,
            currentVersionName = "2026.12.28-beta.4",
            skippedVersionCode = 0L
        )
        assertTrue(blockedSel is ReleaseChannelSelector.SelectionResult.DowngradeBlocked)
    }

    @Test
    fun updateManifestAndSha256Sums_parseCorrectly() {
        val sampleJson = """
            {
              "channel": "beta",
              "versionName": "2026.12.28-beta.7",
              "versionCode": 9500,
              "apkName": "MiCam-v2026.12.28-beta.7.apk",
              "apkUrl": "https://example.invalid/MiCam.apk",
              "sha256": "${"a".repeat(64)}",
              "sizeBytes": 18874368,
              "publishedAtIso": "2026-12-28T12:00:00Z",
              "changelog": ["Fix 90Hz scroll", "Add dual updater"]
            }
        """.trimIndent()
        val parsed = json.decodeFromString<UpdateManifest>(sampleJson)
        assertEquals("beta", parsed.channel)
        assertEquals(9500L, parsed.versionCode)
        assertEquals(2, parsed.changelog.size)

        val shaA = "a".repeat(64)
        val shaB = "b".repeat(64)
        val sumsText = """
            $shaA  MiCam-other.apk
            $shaB  MiCam-v2026.12.28-beta.7.apk
        """.trimIndent()
        assertEquals(shaB, Sha256SumsParser.parse(sumsText, "MiCam-v2026.12.28-beta.7.apk"))
        assertNull(Sha256SumsParser.parse("invalid-checksum", "MiCam.apk"))
    }

    @Test
    fun repoSlugValidation_andPatRedaction() {
        assertEquals("owner/micam", GitHubReleaseUpdater.sanitizeRepoSlug("https://github.com/owner/micam.git"))
        assertNull(GitHubReleaseUpdater.sanitizeRepoSlug("not a repo"))

        // Dynamically built fake PAT (never literal secret regex match)
        val fakePat = listOf("ghp", "_", "X".repeat(36)).joinToString("")
        val scrubbed = LogSanitizer.sanitize("Authorization: Bearer $fakePat | pat=$fakePat")
        assertFalse(scrubbed.contains(fakePat))
        assertTrue(LogSanitizer.auditClean(scrubbed).isClean)
    }
}
