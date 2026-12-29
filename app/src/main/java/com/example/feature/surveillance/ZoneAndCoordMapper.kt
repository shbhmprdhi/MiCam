package com.example.feature.surveillance

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Pure-Kotlin coordinate normalisation, 3x3 zone alias mapping, and pinpoint caption formatter.
 * Safe for direct offline JVM unit tests (zero Android framework dependency).
 */
object ZoneAndCoordMapper {
    private val IST_TZ: TimeZone = TimeZone.getTimeZone("Asia/Kolkata")
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    val DEFAULT_ZONE_ALIASES: List<String> = listOf(
        "Top-Left", "Top-Center", "Top-Right",
        "Mid-Left", "Center", "Mid-Right",
        "Lower-Left", "Lower-Center", "Lower-Right"
    )

    val GROUND_DEFAULT_ALIASES: List<String> = listOf(
        "Boundary", "Gate", "Driveway",
        "Porch", "Parking", "Pathway",
        "Curb", "Entry", "Corner"
    )

    val MAIN_DEFAULT_ALIASES: List<String> = listOf(
        "Upper Hall", "Balcony", "Window",
        "Stairs", "Living", "Doorway",
        "Landing", "Foyer", "Corridor"
    )

    fun defaultAliasesFor(cameraKey: String): List<String> {
        val k = cameraKey.lowercase()
        return when {
            k.contains("ground") -> GROUND_DEFAULT_ALIASES
            k.contains("main") -> MAIN_DEFAULT_ALIASES
            else -> DEFAULT_ZONE_ALIASES
        }
    }

    fun normalizeRect(
        leftPx: Float,
        topPx: Float,
        rightPx: Float,
        bottomPx: Float,
        imageWidth: Int,
        imageHeight: Int
    ): NormBox {
        val w = imageWidth.coerceAtLeast(1).toFloat()
        val h = imageHeight.coerceAtLeast(1).toFloat()
        val x1 = (leftPx / w).coerceIn(0f, 1f)
        val y1 = (topPx / h).coerceIn(0f, 1f)
        val x2 = (rightPx / w).coerceIn(x1, 1f)
        val y2 = (bottomPx / h).coerceIn(y1, 1f)
        return NormBox(x1, y1, x2, y2)
    }

    fun zoneIndexForPoint(cx: Float, cy: Float): Int {
        val col = (cx.coerceIn(0f, 0.9999f) * 3f).toInt().coerceIn(0, 2)
        val row = (cy.coerceIn(0f, 0.9999f) * 3f).toInt().coerceIn(0, 2)
        return row * 3 + col
    }

    fun zoneNameForBox(
        box: NormBox,
        aliases: List<String> = DEFAULT_ZONE_ALIASES
    ): String {
        val idx = zoneIndexForPoint(box.cx, box.cy)
        return aliases.getOrNull(idx)?.takeIf { it.isNotBlank() }
            ?: DEFAULT_ZONE_ALIASES.getOrElse(idx) { "Zone ${idx + 1}" }
    }

    fun isBoxMasked(box: NormBox, maskedZones3x3: Set<Int>): Boolean {
        if (maskedZones3x3.isEmpty()) return false
        return zoneIndexForPoint(box.cx, box.cy) in maskedZones3x3
    }

    /**
     * Exact pinpoint caption format requested:
     * `Ground Floor · Person (89%) · Gate (x:0.41–0.62, y:0.30–0.86) · 06:42:18 IST`
     */
    fun formatPinpointCaption(
        cameraName: String,
        label: String,
        confidence: Float,
        zoneName: String,
        box: NormBox?,
        timestampMs: Long
    ): String {
        val titleLabel = label.replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.US) else it.toString() }
        val pct = (confidence.coerceIn(0f, 1f) * 100f).toInt()
        val timeFmt = SimpleDateFormat("HH:mm:ss 'IST'", Locale.US).apply { timeZone = IST_TZ }
        val timeStr = timeFmt.format(Date(timestampMs))
        val coordPart = if (box != null) {
            String.format(
                Locale.US,
                " (x:%.2f–%.2f, y:%.2f–%.2f)",
                box.x1, box.x2, box.y1, box.y2
            )
        } else {
            ""
        }
        return "$cameraName · $titleLabel ($pct%) · $zoneName$coordPart · $timeStr"
    }

    fun encodeBoxJson(box: NormBox?): String =
        if (box == null) "" else json.encodeToString(box)

    fun decodeBoxJson(raw: String?): NormBox? {
        if (raw.isNullOrBlank()) return null
        return runCatching { json.decodeFromString<NormBox>(raw) }.getOrNull()
    }

    fun encodePointJson(point: NormPoint?): String =
        if (point == null) "" else json.encodeToString(point)

    fun decodePointJson(raw: String?): NormPoint? {
        if (raw.isNullOrBlank()) return null
        return runCatching { json.decodeFromString<NormPoint>(raw) }.getOrNull()
    }

    fun decodeZoneMasks(rawJson: String): Map<String, Set<Int>> =
        runCatching {
            json.decodeFromString<Map<String, List<Int>>>(rawJson)
                .mapValues { (_, list) -> list.filter { it in 0..8 }.toSet() }
        }.getOrDefault(emptyMap())

    fun encodeZoneMasks(masks: Map<String, Set<Int>>): String =
        json.encodeToString(masks.mapValues { (_, set) -> set.sorted() })

    fun decodeZoneAliases(rawJson: String): Map<String, List<String>> =
        runCatching { json.decodeFromString<Map<String, List<String>>>(rawJson) }
            .getOrDefault(emptyMap())

    fun encodeZoneAliases(aliases: Map<String, List<String>>): String =
        json.encodeToString(aliases)

    fun decodeCocoCategories(rawJson: String): Set<CocoCategory> =
        runCatching {
            json.decodeFromString<List<String>>(rawJson)
                .mapNotNull { name -> CocoCategory.entries.firstOrNull { it.name == name } }
                .toSet()
        }.getOrDefault(CocoCategory.entries.toSet())

    fun encodeCocoCategories(cats: Set<CocoCategory>): String =
        json.encodeToString(cats.map { it.name }.sorted())

    fun formatDateKeyIst(timestampMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = IST_TZ }.format(Date(timestampMs))

    fun formatTimeIst(timestampMs: Long): String =
        SimpleDateFormat("HH:mm:ss 'IST'", Locale.US).apply { timeZone = IST_TZ }.format(Date(timestampMs))

    fun formatShortDateTimeIst(timestampMs: Long): String =
        SimpleDateFormat("dd MMM, HH:mm 'IST'", Locale.US).apply { timeZone = IST_TZ }.format(Date(timestampMs))
}
