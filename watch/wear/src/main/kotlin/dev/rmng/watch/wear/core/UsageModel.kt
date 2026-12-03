package dev.rmng.watch.wear.core

import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.TextStyle
import java.util.Locale

/** How full a usage gauge is, for its color: over 90 percent rose, over 70 amber, else blue. */
enum class UsageLevel { OK, HIGH, FULL }

object UsageModel {
    const val WEEK_MS = 7L * 24 * 60 * 60 * 1000

    /**
     * Where an even pace would be now, 0 to 100: the share of the window that has passed.
     * `pacePct` in frontend/app/lib/accountUsage.ts. Null without a parsable reset time.
     */
    fun pacePct(resetsAtIso: String?, windowMs: Long, nowMs: Long): Double? {
        val reset = parse(resetsAtIso) ?: return null
        val elapsed = windowMs - (reset - nowMs)
        return (elapsed.toDouble() / windowMs * 100.0).coerceIn(0.0, 100.0)
    }

    /**
     * The indices of every account but [selected], by 7 day use, highest first. An account with
     * no 7 day reading goes last, and ties keep the summary's order.
     */
    fun othersByUse(d7: List<Double?>, selected: Int): List<Int> =
        d7.indices.filter { it != selected }.sortedWith(compareByDescending<Int> { d7[it] ?: Double.NEGATIVE_INFINITY })

    fun level(pct: Double?): UsageLevel = when {
        pct == null -> UsageLevel.OK
        pct >= 90.0 -> UsageLevel.FULL
        pct >= 70.0 -> UsageLevel.HIGH
        else -> UsageLevel.OK
    }

    /** "resets 18:00" within a day, "resets Fri" within a week, else "resets Dec 9". */
    fun resetsShort(nowMs: Long, iso: String?, zone: ZoneId = ZoneId.systemDefault(), locale: Locale = Locale.getDefault()): String? {
        val at = parse(iso) ?: return null
        if (at <= nowMs) return "resets soon"
        val t = Instant.ofEpochMilli(at).atZone(zone)
        return when {
            at - nowMs < DAY_MS -> "resets %02d:%02d".format(t.hour, t.minute)
            at - nowMs < WEEK_MS -> "resets " + t.dayOfWeek.getDisplayName(TextStyle.SHORT, locale)
            else -> "resets " + t.month.getDisplayName(TextStyle.SHORT, locale) + " " + t.dayOfMonth
        }
    }

    private fun parse(iso: String?): Long? =
        iso?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }

    private const val DAY_MS = 24L * 60 * 60 * 1000
}
