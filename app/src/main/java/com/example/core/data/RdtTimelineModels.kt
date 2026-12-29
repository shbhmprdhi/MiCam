package com.example.core.data

enum class RdtLabTestKind(val label: String) {
    RDT6_AUDIT("RDT 6 Timeline & Gap Audit"),
    RDT5_THUMB("RDT 5 Thumbnail Pull"),
    RDT1_CLIP("RDT 1 MP4 Integrity & ISO BMFF"),
    SURFACE_REPLAY_2K("2K Surface Replay Check")
}

data class RdtLabTestReport(
    val kind: RdtLabTestKind,
    val passed: Boolean,
    val summary: String,
    val detail: String,
    val elapsedMs: Long,
    val timestampMs: Long = System.currentTimeMillis()
)

data class ClipDownloadState(
    val clipId: String,
    val bytesWritten: Long,
    val totalBytes: Long,
    val inProgress: Boolean,
    val error: String? = null
) {
    val progress: Float
        get() = if (totalBytes > 0L) (bytesWritten.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f
}
