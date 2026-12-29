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
    fun semver_parsesAndComparesStableVersions() {
        val v100 = Semver.parseOrNull("v1.0.0")
        val v110 = Semver.parseOrNull("1.1.0")
        val v120 = Semver.parseOrNull("1.2")
        val v2026 = Semver.parseOrNull("2026.12.28")
        val v2027 = Semver.parseOrNull("2027.01.01")

        assertNotNull(v100)
        assertNotNull(v110)
        assertNotNull(v120)
        assertNotNull(v2026)
        assertNotNull(v2027)
        assertFalse(v100!!.isPrerelease)

        assertTrue(v100 < v110!!)
        assertTrue(v110 < v120!!)
        assertTrue(v120 < v2026!!)
        assertTrue(v2026 < v2027!!)
    }

    @Test
    fun stableSelector_gatesByVersionCodeWithSemverFallbackAndSkipReset() {
        val manifest = UpdateManifest(
            versionName = "1.2.0",
            versionCode = 200L,
            apkName = "Chowkidaar-v1.2.0.apk",
            sizeBytes = 12_345_678L,
            sha256 = "a".repeat(64),
            publishedAt = "2026-12-29T10:00:00Z",
            notes = "- Faster boot\n- Cleaner logs",
            downloadUrl = "https://example.invalid/Chowkidaar-v1.2.0.apk"
        )

        // Newer versionCode -> Found
        val found = StableUpdateSelector.evaluate(
            manifest = manifest,
            currentVersionCode = 100L,
            currentVersionName = "1.1.0",
            skippedVersionCode = 0L
        )
        assertTrue(found is StableUpdateSelector.SelectionResult.Found)
        val candidate = (found as StableUpdateSelector.SelectionResult.Found).candidate
        assertEquals("1.2.0", candidate.versionName)
        assertEquals(listOf("Faster boot", "Cleaner logs"), candidate.changelog)

        // Matching versionCode -> UpToDate
        val same = StableUpdateSelector.evaluate(
            manifest = manifest,
            currentVersionCode = 200L,
            currentVersionName = "1.2.0",
            skippedVersionCode = 0L
        )
        assertTrue(same is StableUpdateSelector.SelectionResult.UpToDate)

        // Older versionCode -> UpToDate (never downgrades)
        val older = StableUpdateSelector.evaluate(
            manifest = manifest,
            currentVersionCode = 250L,
            currentVersionName = "1.3.0",
            skippedVersionCode = 0L
        )
        assertTrue(older is StableUpdateSelector.SelectionResult.UpToDate)

        // Skipped on auto-check -> Skipped; manual/reset -> Found
        val skipped = StableUpdateSelector.evaluate(
            manifest = manifest,
            currentVersionCode = 100L,
            currentVersionName = "1.1.0",
            skippedVersionCode = 200L,
            ignoreSkipped = false
        )
        assertTrue(skipped is StableUpdateSelector.SelectionResult.Skipped)

        val manualOverride = StableUpdateSelector.evaluate(
            manifest = manifest,
            currentVersionCode = 100L,
            currentVersionName = "1.1.0",
            skippedVersionCode = 200L,
            ignoreSkipped = true
        )
        assertTrue(manualOverride is StableUpdateSelector.SelectionResult.Found)

        // Missing versionCode (0L) falls back to semver comparison
        val noCodeNewer = manifest.copy(versionCode = 0L, versionName = "1.3.0")
        assertTrue(
            StableUpdateSelector.evaluate(
                manifest = noCodeNewer,
                currentVersionCode = 100L,
                currentVersionName = "1.2.0",
                skippedVersionCode = 0L
            ) is StableUpdateSelector.SelectionResult.Found
        )
        val noCodeOlder = manifest.copy(versionCode = 0L, versionName = "1.1.0")
        assertTrue(
            StableUpdateSelector.evaluate(
                manifest = noCodeOlder,
                currentVersionCode = 100L,
                currentVersionName = "1.2.0",
                skippedVersionCode = 0L
            ) is StableUpdateSelector.SelectionResult.UpToDate
        )
    }

    @Test
    fun updateManifestAndSha256Sums_parseCorrectly() {
        val sampleJson = """
            {
              "versionName": "1.2.0",
              "versionCode": 9500,
              "apkName": "Chowkidaar-v1.2.0.apk",
              "sizeBytes": 18874368,
              "sha256": "${"a".repeat(64)}",
              "publishedAt": "2026-12-29T12:00:00Z",
              "notes": "- Fix 90Hz scroll\n- Simplify updater",
              "downloadUrl": "https://example.invalid/Chowkidaar-v1.2.0.apk"
            }
        """.trimIndent()
        val parsed = json.decodeFromString<UpdateManifest>(sampleJson)
        assertEquals("1.2.0", parsed.versionName)
        assertEquals(9500L, parsed.versionCode)
        assertEquals("Chowkidaar-v1.2.0.apk", parsed.apkName)
        assertEquals(18874368L, parsed.sizeBytes)
        assertEquals("2026-12-29T12:00:00Z", parsed.publishedAt)
        assertEquals("https://example.invalid/Chowkidaar-v1.2.0.apk", parsed.downloadUrl)
        assertEquals(2, StableUpdateSelector.notesToBullets(parsed.notes).size)

        val shaA = "a".repeat(64)
        val shaB = "b".repeat(64)
        val sumsText = """
            $shaA  Chowkidaar-other.apk
            $shaB  Chowkidaar-v1.2.0.apk
        """.trimIndent()
        assertEquals(shaB, Sha256SumsParser.parse(sumsText, "Chowkidaar-v1.2.0.apk"))
        assertNull(Sha256SumsParser.parse(sumsText, "Chowkidaar-missing.apk"))
        assertNull(Sha256SumsParser.parse("invalid-checksum", "Chowkidaar.apk"))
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
