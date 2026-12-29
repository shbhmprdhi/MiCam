package com.example.core.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.core.protocol.PureKotlinCodecs
import com.example.core.protocol.RdtProtocol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * Disk-backed cache & staging manager for Milestone 3 RDT gallery:
 * - RDT 5 thumbnails: `cacheDir/rdt_thumbs/<camera_did>/<rdt_start_sec>.jpg`
 * - RDT 1 staged MP4s: `filesDir/vault_staging/<Camera>/<YYYY-MM-DD>/<rdt_start_sec>.mp4`
 * - MediaMetadataRetriever fallback (always released via `use`)
 * - Save to Phone (`MediaStore.Downloads` `Downloads/MiCam Archives/<Camera>/<YYYY-MM-DD>/`)
 * - Snapshot export (`MediaStore.Downloads` `Downloads/MiCam Archives/<Camera>/<YYYY-MM-DD>/`)
 * - Staging cap enforcement (512 MB default / 1,024 MB max)
 */
class RdtGalleryManager(context: Context) {

    private val appContext = context.applicationContext
    private val thumbsRoot = File(appContext.cacheDir, "rdt_thumbs")
    private val stagingRoot = File(appContext.filesDir, "vault_staging")

    fun thumbnailFile(cameraDid: String, rdtStartSec: Long): File {
        val safeDid = sanitizePathSegment(cameraDid.ifBlank { "default" })
        return File(File(thumbsRoot, safeDid), "$rdtStartSec.jpg")
    }

    fun stagedClipFile(cameraName: String, dateKey: String, rdtStartSec: Long): File {
        val safeCam = sanitizePathSegment(cameraName.ifBlank { "Camera" })
        val safeDate = sanitizePathSegment(dateKey.ifBlank { RdtProtocol.formatIstDate(rdtStartSec) })
        return File(File(File(stagingRoot, safeCam), safeDate), "$rdtStartSec.mp4")
    }

    fun stagedPartFile(cameraName: String, dateKey: String, rdtStartSec: Long): File {
        val finalFile = stagedClipFile(cameraName, dateKey, rdtStartSec)
        return File(finalFile.parentFile, "${finalFile.name}.part")
    }

    fun saveVerifiedThumbnail(cameraDid: String, rdtStartSec: Long, jpegBytes: ByteArray): File? {
        if (!RdtProtocol.isValidJpeg(jpegBytes)) return null
        val dest = thumbnailFile(cameraDid, rdtStartSec)
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, "${dest.name}.tmp")
        FileOutputStream(tmp).use { it.write(jpegBytes) }
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
        return dest
    }

    /**
     * Generates a 640x360 JPEG thumbnail fallback from a locally downloaded MP4 using
     * `MediaMetadataRetriever` inside a guaranteed `release()` block.
     */
    suspend fun extractThumbnailFromLocalMp4(
        mp4File: File,
        cameraDid: String,
        rdtStartSec: Long
    ): File? = withContext(Dispatchers.IO) {
        if (!mp4File.exists() || mp4File.length() == 0L) return@withContext null
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(mp4File.absolutePath)
            val bmp = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(
                    0L,
                    MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    640,
                    360
                )
            } else {
                retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            } ?: return@withContext null

            val dest = thumbnailFile(cameraDid, rdtStartSec)
            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, "${dest.name}.tmp")
            FileOutputStream(tmp).use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
            }
            bmp.recycle()
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            dest
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    /**
     * Verifies exact byte length and SHA-256 readback before atomically promoting `.part` -> `.mp4`.
     */
    suspend fun verifyAndPromoteClip(
        partFile: File,
        finalFile: File,
        expectedBytes: Long,
        expectedSha256Hex: String
    ): Result<RdtProtocol.Mp4AuditReport> = withContext(Dispatchers.IO) {
        runCatching {
            require(partFile.exists()) { "Staging part file missing" }
            val actualLen = partFile.length()
            require(actualLen == expectedBytes) {
                "Clip byte-length mismatch: expected=$expectedBytes actual=$actualLen"
            }
            val readbackSha = computeFileSha256(partFile)
            require(readbackSha.equals(expectedSha256Hex, ignoreCase = true)) {
                "Clip SHA-256 readback mismatch"
            }
            val audit = RdtProtocol.inspectMp4File(partFile)
            finalFile.parentFile?.mkdirs()
            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            audit
        }.onFailure {
            runCatching { if (partFile.exists()) partFile.delete() }
        }
    }

    fun computeFileSha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(64 * 1024)
        FileInputStream(file).use { fis ->
            var read = fis.read(buf)
            while (read > 0) {
                digest.update(buf, 0, read)
                read = fis.read(buf)
            }
        }
        return PureKotlinCodecs.bytesToHex(digest.digest())
    }

    /**
     * Exports original MP4 bytes cleanly to `MediaStore.Downloads`
     * (`Downloads/MiCam Archives/<Camera>/<YYYY-MM-DD>/`).
     */
    suspend fun saveClipToPhoneMediaStore(
        mp4File: File,
        cameraName: String,
        displayTitle: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(mp4File.exists() && mp4File.length() > 0L) { "Local MP4 missing or empty" }
            val safeCam = sanitizePathSegment(cameraName)
            val now = java.util.Date()
            val dateFolder = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("Asia/Kolkata")
            }.format(now)
            val hhmmss = java.text.SimpleDateFormat("HHmmss", java.util.Locale.US).apply {
                timeZone = java.util.TimeZone.getTimeZone("Asia/Kolkata")
            }.format(now)
            val fileName = "${sanitizePathSegment(displayTitle)}_${hhmmss}.mp4"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "video/mp4")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(
                        MediaStore.Downloads.RELATIVE_PATH,
                        "${Environment.DIRECTORY_DOWNLOADS}/MiCam Archives/$safeCam/$dateFolder"
                    )
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
            }
            val resolver = appContext.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("MediaStore Downloads insert failed")
            try {
                resolver.openOutputStream(uri)?.use { out ->
                    FileInputStream(mp4File).use { input -> input.copyTo(out, bufferSize = 64 * 1024) }
                } ?: throw IllegalStateException("Could not open MediaStore output stream")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                }
                uri.toString()
            } catch (t: Throwable) {
                resolver.delete(uri, null, null)
                throw t
            }
        }
    }

    /**
     * Exports a video snapshot frame to `MediaStore.Downloads`
     * (`Downloads/MiCam Archives/<Camera>/<YYYY-MM-DD>/`).
     */
    suspend fun saveSnapshotFromClip(
        mp4File: File,
        positionMs: Long,
        cameraName: String,
        rdtStartSec: Long
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            require(mp4File.exists() && mp4File.length() > 0L) { "Local MP4 missing or empty" }
            val retriever = MediaMetadataRetriever()
            val bmp = try {
                retriever.setDataSource(mp4File.absolutePath)
                retriever.getFrameAtTime(positionMs.coerceAtLeast(0L) * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: throw IllegalStateException("Could not extract video frame")
            } finally {
                runCatching { retriever.release() }
            }
            try {
                val safeCam = sanitizePathSegment(cameraName)
                val dateFolder = RdtProtocol.formatIstDate(rdtStartSec)
                val hhmmss = java.text.SimpleDateFormat("HHmmss", java.util.Locale.US).apply {
                    timeZone = java.util.TimeZone.getTimeZone("Asia/Kolkata")
                }.format(java.util.Date(rdtStartSec * 1000L + positionMs.coerceAtLeast(0L)))
                val fileName = "snap_${safeCam}_${dateFolder}_${hhmmss}.jpg"
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "image/jpeg")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(
                            MediaStore.Downloads.RELATIVE_PATH,
                            "${Environment.DIRECTORY_DOWNLOADS}/MiCam Archives/$safeCam/$dateFolder"
                        )
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                }
                val resolver = appContext.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: throw IllegalStateException("MediaStore Downloads insert failed")
                try {
                    resolver.openOutputStream(uri)?.use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    } ?: throw IllegalStateException("Could not open snapshot stream")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        values.clear()
                        values.put(MediaStore.Downloads.IS_PENDING, 0)
                        resolver.update(uri, values, null, null)
                    }
                    uri.toString()
                } catch (t: Throwable) {
                    resolver.delete(uri, null, null)
                    throw t
                }
            } finally {
                bmp.recycle()
            }
        }
    }

    fun stagingUsedBytes(): Long {
        if (!stagingRoot.exists()) return 0L
        return stagingRoot.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    /**
     * Clears staged MP4 clips (optionally only selected files or trimming oldest files down to [capMb]).
     */
    suspend fun clearLocalCache(capMb: Int? = null): Long = withContext(Dispatchers.IO) {
        if (!stagingRoot.exists()) return@withContext 0L
        var freed = 0L
        val files = stagingRoot.walkTopDown()
            .filter { it.isFile }
            .sortedBy { it.lastModified() }
            .toList()
        if (capMb == null) {
            for (f in files) {
                freed += f.length()
                f.delete()
            }
        } else {
            val targetBytes = capMb.coerceIn(0, 1024).toLong() * 1024L * 1024L
            var currentBytes = files.sumOf { it.length() }
            for (f in files) {
                if (currentBytes <= targetBytes) break
                val len = f.length()
                if (f.delete()) {
                    currentBytes -= len
                    freed += len
                }
            }
        }
        freed
    }

    suspend fun deleteClipFiles(paths: List<String>): Long = withContext(Dispatchers.IO) {
        var freed = 0L
        for (p in paths) {
            val f = File(p)
            if (f.exists() && f.isFile) {
                val len = f.length()
                if (f.delete()) freed += len
            }
        }
        freed
    }

    private fun sanitizePathSegment(raw: String): String =
        raw.replace(Regex("[^A-Za-z0-9_.-]"), "_").ifBlank { "default" }
}
