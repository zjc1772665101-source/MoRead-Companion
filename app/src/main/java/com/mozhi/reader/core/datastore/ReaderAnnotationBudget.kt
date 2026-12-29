package com.mozhi.reader.core.datastore

import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import java.time.LocalDate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.delay

internal val liveDay = longPreferencesKey("companion_live_day")
internal val liveCount = intPreferencesKey("companion_live_count")
internal val bonusKey = stringSetPreferencesKey("companion_annotation_day_boosts")

/** A temporary ceiling for one book against the shared daily counters. No generation permission. */
internal data class ReaderAnnotationBudget(
    val bookId: Long, val day: Long, val used: Int, val cap: Int, val decisions: Boolean
) {
    val remaining get() = (cap - used).coerceAtLeast(0)
    val threshold get() = maxOf(1, minOf(10, cap / 5))
    val maximum get() = if (decisions) 1440 else ProactiveAnnotationLimits.MAX_DAILY
    val suggested get() = minOf(30, maximum - maxOf(used, cap))
    val key get() = "$day:$bookId:$decisions:$cap:${remaining == 0}"
}

internal fun CompanionAutonomySettings.todayCap(bookId: Long, decisions: Boolean,
    day: Long = LocalDate.now().toEpochDay()): Int {
    val daily = annotationLimitsFor(bookId).dailyMax
    val base = if (decisions) minOf(decisionCap, daily.takeIf { it >= 0 } ?: Int.MAX_VALUE) else daily
    if (base == ProactiveAnnotationLimits.UNLIMITED) return base
    val prefix = "$day:$bookId:$decisions:$base:"
    val bonus = dayBoosts.firstOrNull { it.startsWith(prefix) }?.substringAfterLast(':')?.toIntOrNull()
    return maxOf(base, (bonus ?: base).coerceAtMost(if (decisions) 1440 else ProactiveAnnotationLimits.MAX_DAILY))
}

internal fun CompanionAutonomySettings.readerBudget(bookId: Long, day: Long, created: Int, decisionsUsed: Int): ReaderAnnotationBudget? {
    if (!annotationEnabledFor(bookId)) return null
    val rows = listOfNotNull(
        ReaderAnnotationBudget(bookId, day, created, todayCap(bookId, false, day), false),
        if (annotationLiveDecision && annotationDwell && noticeActiveFor(bookId))
            ReaderAnnotationBudget(bookId, day, decisionsUsed, todayCap(bookId, true, day), true) else null
    )
    return rows.filter { it.cap > 0 && it.remaining <= it.threshold && it.suggested > 0 }
        .minByOrNull { it.remaining }
}

internal fun readingDays() = flow {
    while (true) {
        val now = java.time.ZonedDateTime.now()
        emit(now.toLocalDate())
        val midnight = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
        delay(java.time.Duration.between(now, midnight).toMillis().coerceAtLeast(1))
    }
}
