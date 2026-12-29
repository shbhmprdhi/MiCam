package com.example.core.data.datastore

import android.content.Context
import android.graphics.Bitmap
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileOutputStream

/**
 * Tiny, strictly NON-SENSITIVE UI boot metadata cache for instant frame-1 rendering.
 * SECURITY RULE: NEVER store tokens, passwords, ssecurity, passToken, crcKey, sign, or private keys here.
 */
@Serializable
data class FastBootCamera(
    val id: String,
    val did: String = "",
    val displayName: String,
    val lanIp: String = "Pending LAN",
    val nightModeName: String = "GLIMMER_COLOR",
    val lastSnapshotPath: String? = null
)

@Serializable
data class FastBootSnapshot(
    val hasActiveSession: Boolean = false,
    val darkTheme: Boolean = false,
    val profileName: String = "MiCam User",
    val decoderModeName: String = DecoderMode.AUTO_HW_TO_SW.name,
    val cachedDecoderName: String = "",
    val cameras: List<FastBootCamera> = emptyList()
)

class FastBootCache(context: Context) {
    private val appContext = context.applicationContext
    private val prefs by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val snapshotsDir by lazy { File(appContext.cacheDir, "home_snaps") }

    @Volatile
    private var cachedSnapshot: FastBootSnapshot? = null

    fun readFast(): FastBootSnapshot {
        cachedSnapshot?.let { return it }
        val loaded = runCatching {
            val raw = prefs.getString(KEY_SNAPSHOT_JSON, null)
            if (raw.isNullOrBlank()) FastBootSnapshot()
            else json.decodeFromString(FastBootSnapshot.serializer(), raw)
        }.getOrDefault(FastBootSnapshot())
        cachedSnapshot = loaded
        return loaded
    }

    fun writeFromPreferences(p: MiCamPreferences) {
        val current = readFast()
        val prevById = current.cameras.associateBy { it.id }
        val cams = p.storedCameras.mapIndexed { idx, cred ->
            val id = normalizeId(cred.name, cred.did)
            val prevSnap = prevById[id]?.lastSnapshotPath
            val validSnap = prevSnap?.takeIf { File(it).exists() }
                ?: snapshotFile(id).takeIf { it.exists() }?.absolutePath
            FastBootCamera(
                id = id,
                did = cred.did,
                displayName = toWidgetTitleCase(cred.name.ifBlank { if (idx == 0) "Ground Floor" else "Main Floor" }),
                lanIp = cred.localIp.ifBlank { "Pending LAN" },
                nightModeName = if (id == "groundfloor" || idx == 0) "GLIMMER_COLOR" else "IR_MONOCHROME",
                lastSnapshotPath = validSnap
            )
        }
        val next = FastBootSnapshot(
            hasActiveSession = p.onboardingCompleted && p.storedCameras.isNotEmpty(),
            darkTheme = p.darkTheme,
            profileName = p.profileName,
            decoderModeName = p.decoderMode.name,
            cachedDecoderName = current.cachedDecoderName,
            cameras = cams
        )
        cachedSnapshot = next
        runCatching {
            prefs.edit().putString(KEY_SNAPSHOT_JSON, json.encodeToString(next)).apply()
        }
    }

    fun saveCachedDecoderName(codecName: String) {
        if (codecName.isBlank() || codecName == "waiting-csd0") return
        val current = readFast()
        if (current.cachedDecoderName == codecName) return
        val next = current.copy(cachedDecoderName = codecName)
        cachedSnapshot = next
        runCatching {
            prefs.edit().putString(KEY_SNAPSHOT_JSON, json.encodeToString(next)).apply()
        }
    }

    fun getCachedDecoderName(): String = readFast().cachedDecoderName

    fun snapshotPathForDid(did: String): String? {
        val snap = readFast()
        val match = snap.cameras.firstOrNull { it.did == did || it.id == did }
        return match?.lastSnapshotPath?.takeIf { File(it).exists() }
            ?: match?.id?.let { snapshotFile(it).takeIf { f -> f.exists() }?.absolutePath }
    }

    fun saveDarkTheme(dark: Boolean) {
        val current = readFast()
        val next = current.copy(darkTheme = dark)
        cachedSnapshot = next
        runCatching {
            prefs.edit().putString(KEY_SNAPSHOT_JSON, json.encodeToString(next)).apply()
        }
    }

    fun saveDecoderMode(mode: DecoderMode) {
        val current = readFast()
        val next = current.copy(decoderModeName = mode.name)
        cachedSnapshot = next
        runCatching {
            prefs.edit().putString(KEY_SNAPSHOT_JSON, json.encodeToString(next)).apply()
        }
    }

    fun clearOnSignOut() {
        val next = FastBootSnapshot(hasActiveSession = false, darkTheme = readFast().darkTheme)
        cachedSnapshot = next
        runCatching {
            prefs.edit().putString(KEY_SNAPSHOT_JSON, json.encodeToString(next)).apply()
            snapshotsDir.deleteRecursively()
        }
    }

    fun snapshotFile(cameraId: String): File =
        File(snapshotsDir, "${cameraId.replace(Regex("[^A-Za-z0-9_-]"), "_")}.jpg")

    fun saveSnapshotBitmap(cameraId: String, bitmap: Bitmap): String? {
        return runCatching {
            snapshotsDir.mkdirs()
            val dest = snapshotFile(cameraId)
            val tmp = File(snapshotsDir, "${dest.name}.tmp")
            FileOutputStream(tmp).use { out ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 78, out)
            }
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            val current = readFast()
            val updatedCams = current.cameras.map { cam ->
                if (cam.id == cameraId) cam.copy(lastSnapshotPath = dest.absolutePath) else cam
            }
            val next = current.copy(cameras = updatedCams)
            cachedSnapshot = next
            prefs.edit().putString(KEY_SNAPSHOT_JSON, json.encodeToString(next)).apply()
            dest.absolutePath
        }.getOrNull()
    }

    private fun normalizeId(name: String, did: String): String {
        val lower = name.lowercase()
        return when {
            lower.contains("ground") -> "groundfloor"
            lower.contains("main") -> "mainfloor"
            else -> did.ifBlank { lower.replace(" ", "_") }
        }
    }

    companion object {
        private const val PREFS_NAME = "micam_fast_boot_ui"
        private const val KEY_SNAPSHOT_JSON = "snapshot_v1"

        /**
         * Strips any city prefix (e.g. "<City> | Ground Floor") and formats Title Case
         * ("GroundFloor" -> "Ground Floor", "MainFloor" -> "Main Floor").
         */
        fun toWidgetTitleCase(raw: String): String {
            val stripped = raw.substringAfterLast("|").substringAfterLast("-").trim()
            val lower = stripped.lowercase()
            return when {
                lower.contains("ground") -> "Ground Floor"
                lower.contains("main") -> "Main Floor"
                stripped.isBlank() -> "Camera"
                else -> stripped
                    .replace(Regex("([a-z])([A-Z])"), "$1 $2")
                    .split(Regex("\\s+"))
                    .joinToString(" ") { word ->
                        word.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }
                    }
            }
        }

        fun shortLabel(raw: String): String {
            val title = toWidgetTitleCase(raw)
            val lower = title.lowercase()
            return when {
                lower.contains("ground") -> "Ground"
                lower.contains("main") -> "Main"
                else -> title.substringBefore(" ").take(8)
            }
        }
    }
}
