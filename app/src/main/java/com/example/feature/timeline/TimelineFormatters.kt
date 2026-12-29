package com.example.feature.timeline

import com.example.core.data.db.ClipLedgerEntity
import com.example.core.data.db.MissingGapEntity
import com.example.core.protocol.RdtProtocol
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

enum class TimelineSourceTab(val label: String) {
    LOCAL("Local"),
    MICRO_SD("microSD card")
}

enum class TimelineEventFilter(val label: String) {
    ALL("All"),
    PERSON("Person"),
    PETS("Pets"),
    MOTION("Motion"),
    SUSPICIOUS("Suspicious"),
    POWER_CUTS("Power Cuts / Missing")
}

data class CalendarDayItem(
    val dateKey: String,
    val dayNumber: String,
    val dayOfWeekShort: String,
    val inCurrentMonth: Boolean,
    val hasFootage: Boolean,
    val hasGaps: Boolean,
    val isFuture: Boolean = false
)

data class HourlyBucket(
    val hour: Int,
    val label: String,
    val clips: List<ClipLedgerEntity>,
    val gapCount: Int,
    val representativeClip: ClipLedgerEntity?
)

sealed class GalleryLevel2Item(val key: String, val sortSec: Long) {
    data class ClipItem(val clip: ClipLedgerEntity) :
        GalleryLevel2Item("clip_${clip.id}", clip.rdtStartSec)

    data class GapItem(val gap: MissingGapEntity) :
        GalleryLevel2Item("gap_${gap.id}", gap.gapStartMs / 1000L)
}

object TimelineFormatters {
    val istZone: TimeZone = TimeZone.getTimeZone("Asia/Kolkata")

    fun todayIstDateKey(): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = istZone }
        return fmt.format(Date())
    }

    fun isFutureDateKey(dateKey: String, todayKey: String = todayIstDateKey()): Boolean =
        dateKey > todayKey

    fun nowSecondOfDayIst(): Int {
        val cal = Calendar.getInstance(istZone)
        return (cal.get(Calendar.HOUR_OF_DAY) * 3600 +
            cal.get(Calendar.MINUTE) * 60 +
            cal.get(Calendar.SECOND)).coerceIn(0, 86_399)
    }

    fun isFutureMonth(year: Int, month0: Int): Boolean {
        val now = Calendar.getInstance(istZone)
        val nowYear = now.get(Calendar.YEAR)
        val nowMonth = now.get(Calendar.MONTH)
        return year > nowYear || (year == nowYear && month0 > nowMonth)
    }

    fun isCurrentOrFutureMonth(dateKey: String): Boolean {
        val cal = parseDateKeyToCalendar(dateKey)
        val now = Calendar.getInstance(istZone)
        val y = cal.get(Calendar.YEAR)
        val m = cal.get(Calendar.MONTH)
        val ny = now.get(Calendar.YEAR)
        val nm = now.get(Calendar.MONTH)
        return y > ny || (y == ny && m >= nm)
    }

    fun shiftDateKey(dateKey: String, deltaDays: Int): String {
        val cal = parseDateKeyToCalendar(dateKey)
        cal.add(Calendar.DAY_OF_MONTH, deltaDays)
        return formatCalendarKey(cal)
    }

    fun shiftMonthKey(dateKey: String, deltaMonths: Int): String {
        val cal = parseDateKeyToCalendar(dateKey)
        cal.set(Calendar.DAY_OF_MONTH, 1)
        cal.add(Calendar.MONTH, deltaMonths)
        return formatCalendarKey(cal)
    }

    fun formatMonthYear(dateKey: String): String {
        val cal = parseDateKeyToCalendar(dateKey)
        val fmt = SimpleDateFormat("MMMM yyyy", Locale.US).apply { timeZone = istZone }
        return fmt.format(cal.time)
    }

    fun formatReadableDate(dateKey: String): String {
        val cal = parseDateKeyToCalendar(dateKey)
        val fmt = SimpleDateFormat("EEE, dd MMM", Locale.US).apply { timeZone = istZone }
        return fmt.format(cal.time)
    }

    fun buildWeekStrip(
        anchorDateKey: String,
        datesWithFootage: Set<String>,
        datesWithGaps: Set<String>,
        todayKey: String = todayIstDateKey()
    ): List<CalendarDayItem> {
        val dowFmt = SimpleDateFormat("EEE", Locale.US).apply { timeZone = istZone }
        val dayFmt = SimpleDateFormat("dd", Locale.US).apply { timeZone = istZone }
        val items = ArrayList<CalendarDayItem>(7)
        for (offset in -3..3) {
            val cal = parseDateKeyToCalendar(anchorDateKey)
            cal.add(Calendar.DAY_OF_MONTH, offset)
            val key = formatCalendarKey(cal)
            items.add(
                CalendarDayItem(
                    dateKey = key,
                    dayNumber = dayFmt.format(cal.time),
                    dayOfWeekShort = dowFmt.format(cal.time),
                    inCurrentMonth = true,
                    hasFootage = key in datesWithFootage,
                    hasGaps = key in datesWithGaps,
                    isFuture = isFutureDateKey(key, todayKey)
                )
            )
        }
        return items
    }

    fun buildMonthGrid(
        anchorDateKey: String,
        datesWithFootage: Set<String>,
        datesWithGaps: Set<String>,
        todayKey: String = todayIstDateKey()
    ): List<CalendarDayItem> {
        val cal = parseDateKeyToCalendar(anchorDateKey)
        val targetMonth = cal.get(Calendar.MONTH)
        cal.set(Calendar.DAY_OF_MONTH, 1)
        val startOffset = (cal.get(Calendar.DAY_OF_WEEK) - Calendar.SUNDAY + 7) % 7
        cal.add(Calendar.DAY_OF_MONTH, -startOffset)
        val dowFmt = SimpleDateFormat("EEE", Locale.US).apply { timeZone = istZone }
        val dayFmt = SimpleDateFormat("d", Locale.US).apply { timeZone = istZone }

        val items = ArrayList<CalendarDayItem>(42)
        repeat(42) {
            val key = formatCalendarKey(cal)
            items.add(
                CalendarDayItem(
                    dateKey = key,
                    dayNumber = dayFmt.format(cal.time),
                    dayOfWeekShort = dowFmt.format(cal.time),
                    inCurrentMonth = cal.get(Calendar.MONTH) == targetMonth,
                    hasFootage = key in datesWithFootage,
                    hasGaps = key in datesWithGaps,
                    isFuture = isFutureDateKey(key, todayKey)
                )
            )
            cal.add(Calendar.DAY_OF_MONTH, 1)
        }
        return items
    }

    fun formatSecondsOfDay(secOfDay: Int): String {
        val clamped = secOfDay.coerceIn(0, 86_399)
        val h = clamped / 3600
        val m = (clamped % 3600) / 60
        val s = clamped % 60
        return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
    }

    fun secondOfDayFromEpochSec(epochSec: Long): Int {
        val cal = Calendar.getInstance(istZone).apply { timeInMillis = epochSec * 1000L }
        return cal.get(Calendar.HOUR_OF_DAY) * 3600 +
            cal.get(Calendar.MINUTE) * 60 +
            cal.get(Calendar.SECOND)
    }

    fun buildHourlyBuckets(
        clips: List<ClipLedgerEntity>,
        gaps: List<MissingGapEntity>
    ): List<HourlyBucket> {
        val clipsByHour = clips.groupBy { it.hourOfDay }
        val gapsByHour = gaps.groupBy { RdtProtocol.formatIstHour(it.gapStartMs / 1000L) }
        return (0..23).mapNotNull { h ->
            val hClips = clipsByHour[h].orEmpty().sortedBy { it.rdtStartSec }
            val hGaps = gapsByHour[h].orEmpty().size
            if (hClips.isEmpty() && hGaps == 0) {
                null
            } else {
                HourlyBucket(
                    hour = h,
                    label = String.format(Locale.US, "%02d:00", h),
                    clips = hClips,
                    gapCount = hGaps,
                    representativeClip = hClips.firstOrNull { !it.localPath.isNullOrBlank() } ?: hClips.firstOrNull()
                )
            }
        }
    }

    fun buildLevel2Items(
        clips: List<ClipLedgerEntity>,
        gaps: List<MissingGapEntity>,
        hour: Int
    ): List<GalleryLevel2Item> {
        val hourClips = clips.filter { it.hourOfDay == hour }
            .map { GalleryLevel2Item.ClipItem(it) }
        val hourGaps = gaps.filter { RdtProtocol.formatIstHour(it.gapStartMs / 1000L) == hour }
            .map { GalleryLevel2Item.GapItem(it) }
        return (hourClips + hourGaps).sortedBy { it.sortSec }
    }

    fun formatGapRangeLabel(gap: MissingGapEntity): String {
        val start = RdtProtocol.formatIstHourMinute(gap.gapStartMs / 1000L)
        val end = RdtProtocol.formatIstHourMinute(gap.gapEndMs / 1000L)
        val durSec = ((gap.gapEndMs - gap.gapStartMs) / 1000L).coerceAtLeast(60L)
        return "$start–$end · ${RdtProtocol.formatGapDurationShort(durSec)}"
    }

    fun formatClipSubtitle(clip: ClipLedgerEntity): String {
        val dur = "${clip.durationSec}s"
        val size = if (clip.sizeMb > 0.05f) " • ${"%.1f".format(Locale.US, clip.sizeMb)} MB" else ""
        return "$dur$size"
    }

    private fun parseDateKeyToCalendar(dateKey: String): Calendar {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = istZone }
        val cal = Calendar.getInstance(istZone)
        val parsed = runCatching { fmt.parse(dateKey) }.getOrNull()
        cal.time = parsed ?: Date()
        return cal
    }

    private fun formatCalendarKey(cal: Calendar): String {
        val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply { timeZone = istZone }
        return fmt.format(cal.time)
    }
}
