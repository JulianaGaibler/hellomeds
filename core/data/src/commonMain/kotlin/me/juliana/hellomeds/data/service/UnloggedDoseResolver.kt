// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (C) 2026 HelloMeds Contributors

package me.juliana.hellomeds.data.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant
import kotlinx.datetime.TimeZone
import me.juliana.hellomeds.data.dao.MedicationDao
import me.juliana.hellomeds.data.dao.MedicationHistoryDao
import me.juliana.hellomeds.data.dao.ScheduleDao
import me.juliana.hellomeds.data.dao.StockAdjustmentDao
import me.juliana.hellomeds.data.database.entities.Medication
import me.juliana.hellomeds.data.database.entities.MedicationHistory
import me.juliana.hellomeds.data.database.entities.Schedule
import me.juliana.hellomeds.data.interfaces.ScheduleReconciler
import me.juliana.hellomeds.data.model.ProjectedEvent
import me.juliana.hellomeds.data.model.enums.StockAdjustmentType
import me.juliana.hellomeds.data.model.enums.UnloggedDoseAction
import me.juliana.hellomeds.data.preferences.ResolverStateStore
import me.juliana.hellomeds.data.repository.StockTrackingRepository
import me.juliana.hellomeds.data.util.AppLogger
import me.juliana.hellomeds.data.interfaces.DepletionChecker
import me.juliana.hellomeds.data.interfaces.LowStockChecker
import me.juliana.hellomeds.data.util.MissedDoseDetector
import me.juliana.hellomeds.data.util.TimeProvider
import me.juliana.hellomeds.data.util.TransactionRunner

/**
 * Turns scheduled doses the user never logged into history rows, so past days are complete no
 * matter how long the app was closed.
 *
 * A dose resolves 24h after its scheduled time, and only if it has no record at all. A record
 * is identified by schedule and dose date, so running any number of times, in any order, after
 * any schedule or time zone change, never records a dose twice. Which doses may be recorded is
 * decided by the floor and cutoff of their definition, see [ScheduleProjector.autoRecordCandidates].
 *
 * The persisted watermark is the time of the last run. It only bounds the scan, which starts
 * [OVERLAP_MS] before it. Runs walk in [CHUNK_MS] chunks, one transaction per chunk, so a run
 * that is killed resumes where it stopped.
 *
 * A gap of more than [MAX_UNATTENDED_SPAN_MS] since the previous run is not settled on its own,
 * because a device clock set far ahead looks the same as a long absence. The user confirms it
 * with `resolve(confirmed = true)` or drops it with [discardBackfill].
 *
 * Medications set to [UnloggedDoseAction.TAKE] get `AUTO_TAKEN` rows that deduct stock.
 * Doses at or before the latest stock recount or initial stock entry are not deducted,
 * because that entry already reflects them. A refill only adds stock, so it never counts.
 */
class UnloggedDoseResolver(
    private val projector: ScheduleProjector,
    private val scheduleDao: ScheduleDao,
    private val medicationDao: MedicationDao,
    private val historyDao: MedicationHistoryDao,
    private val transactionRunner: TransactionRunner,
    private val timeProvider: TimeProvider,
    private val state: ResolverStateStore,
    private val reconciler: ScheduleReconciler,
    stockTracking: StockTrackingRepository,
    private val stockAdjustmentDao: StockAdjustmentDao,
    private val lowStockNotifier: LowStockChecker,
    private val depletionNotifier: DepletionChecker,
    private val deviceTimeZone: () -> TimeZone = { TimeZone.currentSystemDefault() },
) {
    companion object {
        private const val TAG = "UnloggedDoseResolver"

        /** A dose stays loggable for this long before it is auto-resolved. */
        const val RESOLVE_AFTER_MS: Long = MissedDoseDetector.MAX_LOOKBACK_MS
        const val CHUNK_MS: Long = 30L * 24 * 60 * 60 * 1000L

        /** How far before the watermark a run starts. Longer than [RESOLVE_AFTER_MS]. */
        const val OVERLAP_MS: Long = 2L * 24 * 60 * 60 * 1000L

        /** A gap longer than this since the last run needs the user's confirmation before it is settled. */
        const val MAX_UNATTENDED_SPAN_MS: Long = 30L * 24 * 60 * 60 * 1000L

        private const val DAY_MS: Long = 24L * 60 * 60 * 1000L

        /** Runs covering less than this are routine and do not raise the "while you were away" banner. */
        const val AWAY_SUMMARY_MIN_SPAN_MS: Long = 3L * 24 * 60 * 60 * 1000L
    }

    private val mutex = Mutex()
    private val recorder = DoseRecorder(historyDao, stockTracking)

    /**
     * Resolve every eligible dose since the watermark. Safe to call from any trigger.
     * A gap longer than [MAX_UNATTENDED_SPAN_MS] is left alone and reported through the
     * state store until [confirmed] is true or [discardBackfill] runs.
     */
    suspend fun resolve(confirmed: Boolean = false): ResolveResult = mutex.withLock {
        withContext(Dispatchers.Default) { resolveLocked(timeProvider.nowMillis(), confirmed) }
    }

    /** The user chose not to settle a long gap. Everything before now stays untouched and hidden. */
    suspend fun discardBackfill() = mutex.withLock {
        val now = timeProvider.nowMillis()
        for (schedule in scheduleDao.getAllForProjection()) {
            scheduleDao.update(schedule.withFloorAtLeast(localTime(schedule, now)))
        }
        state.setWatermark(now)
        state.setBackfillPendingDays(null)
    }

    /** Runs [block] while no resolve or other exclusive change can run. */
    suspend fun <R> runExclusive(block: suspend () -> R): R = mutex.withLock { block() }

    private suspend fun localTime(schedule: Schedule, millis: Long): LocalDateTime {
        val medication = medicationDao.getByIdSync(schedule.medicationId)
        val zone = ScheduleTimeZoneResolver.resolve(medication, schedule, deviceTimeZone())
        return Instant.fromEpochMilliseconds(millis).toLocalDateTime(zone)
    }

    /**
     * Versions without dose dates recorded everything up to the watermark, including doses the
     * user then undid by deleting the row. Those must not come back.
     */
    private suspend fun adoptOldWatermark(watermark: Long?) {
        if (state.isDoseDateBaselineSet()) return
        if (watermark != null) {
            for (schedule in scheduleDao.getAllForProjection()) {
                if (schedule.legacyUntil == null) continue
                val cutoff = localTime(schedule, watermark)
                if (schedule.autoFrom?.let { it >= cutoff } != true) {
                    scheduleDao.update(schedule.copy(autoFrom = cutoff))
                }
            }
        }
        state.setDoseDateBaselineSet()
    }

    private suspend fun resolveLocked(now: Long, confirmed: Boolean): ResolveResult {
        val stored = state.getWatermark()
        adoptOldWatermark(stored)
        // A watermark ahead of now means the clock was wrong. Running again is harmless.
        if (stored != null && stored > now) state.setWatermark(now)
        val since = stored?.coerceAtMost(now)
        // The first run is exempt, because it settles the history of an existing install.
        if (since != null && !confirmed && now - since > MAX_UNATTENDED_SPAN_MS) {
            AppLogger.w(TAG, "Gap since $since is too long to settle unattended, asking the user")
            state.setBackfillPendingDays(((now - since) / DAY_MS).toInt())
            return ResolveResult.EMPTY
        }

        val counts = walk(since, now)
        state.setBackfillPendingDays(null)
        return finish(counts, spanMs = since?.let { now - it } ?: counts.earliest?.let { now - it } ?: 0)
    }

    private suspend fun walk(since: Long?, now: Long): Counts {
        val schedules = scheduleDao.getAllForProjection()
        val revisions = scheduleDao.getRevisions()
        val start = since?.minus(OVERLAP_MS)
            ?: (schedules.map { it.startDate } + revisions.map { it.startDate }).minOrNull()?.minus(DAY_MS)
            ?: return Counts()
        val medications = medicationDao.getAllSuspend().associateBy { it.id }
        val zone = deviceTimeZone()

        var counts = Counts()
        var cursor = start
        while (cursor < now) {
            val chunkEnd = minOf(cursor + CHUNK_MS, now)
            val history = historyDao.getForProjection(
                Instant.fromEpochMilliseconds(cursor).toLocalDateTime(TimeZone.UTC).date.minus(2, DateTimeUnit.DAY),
                Instant.fromEpochMilliseconds(chunkEnd).toLocalDateTime(TimeZone.UTC).date.plus(2, DateTimeUnit.DAY),
                cursor - DAY_MS,
                chunkEnd + DAY_MS,
            )
            val due = projector
                .autoRecordCandidates(schedules, revisions, history, medications, cursor, chunkEnd, zone)
                .filter { it.scheduledTime + RESOLVE_AFTER_MS <= now }
            counts += write(due, medications)
            state.setWatermark(chunkEnd)
            cursor = chunkEnd
        }
        return counts
    }

    private suspend fun write(events: List<ProjectedEvent>, medications: Map<Int, Medication>): Counts {
        if (events.isEmpty()) return Counts()
        val stockCutoffs = mutableMapOf<Int, Long>()
        return transactionRunner.run {
            var counts = Counts()
            for (event in events) {
                val medication = medications[event.medicationId] ?: continue
                // A record written since the projection wins.
                if (recorder.find(event) != null) continue
                val take = medication.unloggedDoseAction == UnloggedDoseAction.TAKE
                val deduct = take &&
                    event.scheduledTime > stockCutoffs.getOrPut(event.medicationId) {
                        latestStockBaseline(event.medicationId)
                    }
                recorder.record(
                    event = event,
                    status = if (take) MedicationHistory.STATUS_AUTO_TAKEN else MedicationHistory.STATUS_AUTO_SKIPPED,
                    takenTime = event.scheduledTime.takeIf { take },
                    actualDose = event.dose.takeIf { take },
                    deductStock = deduct,
                )
                counts += Counts(
                    skipped = if (take) 0 else 1,
                    taken = if (take) 1 else 0,
                    medicationIds = setOf(event.medicationId),
                    takenMedicationIds = if (take) setOf(event.medicationId) else emptySet(),
                    earliest = event.scheduledTime,
                )
            }
            counts
        }
    }

    /** Timestamp of the newest stock entry that sets the level directly, or 0 if there is none. */
    private suspend fun latestStockBaseline(medicationId: Int): Long = listOf(
        StockAdjustmentType.INITIAL_STOCK,
        StockAdjustmentType.MANUAL_CORRECTION,
    ).maxOf { type -> stockAdjustmentDao.getLatestByTypeForMedication(medicationId, type.value)?.timestamp ?: 0L }

    /** Low-stock and depletion checks are best effort and run once per medication per run. */
    private suspend fun checkStock(counts: Counts) {
        for (medicationId in counts.takenMedicationIds) {
            try {
                lowStockNotifier.checkAndNotify(medicationId)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Low stock check failed (non-fatal)", e)
            }
            try {
                depletionNotifier.checkAndNotify(medicationId)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Depletion check failed (non-fatal)", e)
            }
        }
    }

    private suspend fun finish(counts: Counts, spanMs: Long): ResolveResult {
        if (counts.written > 0) {
            AppLogger.i(TAG, "Resolved ${counts.skipped} skipped / ${counts.taken} taken over ${spanMs}ms")
            reconciler.reconcile()
        }
        if (spanMs >= AWAY_SUMMARY_MIN_SPAN_MS && counts.written > 0) {
            state.addAwaySummary(counts.skipped, counts.taken)
        }
        checkStock(counts)
        return ResolveResult(counts.skipped, counts.taken, spanMs, counts.medicationIds)
    }

    private data class Counts(
        val skipped: Int = 0,
        val taken: Int = 0,
        val medicationIds: Set<Int> = emptySet(),
        val takenMedicationIds: Set<Int> = emptySet(),
        val earliest: Long? = null,
    ) {
        val written: Int get() = skipped + taken

        operator fun plus(other: Counts) = Counts(
            skipped + other.skipped,
            taken + other.taken,
            medicationIds + other.medicationIds,
            takenMedicationIds + other.takenMedicationIds,
            listOfNotNull(earliest, other.earliest).minOrNull(),
        )
    }
}

/** The schedule with its floor raised to [floor], if it was lower. */
fun Schedule.withFloorAtLeast(floor: LocalDateTime): Schedule =
    if (this.floor?.let { it >= floor } == true) this else copy(floor = floor)

/** Outcome of one resolver run, for logging and the "while you were away" summary. */
data class ResolveResult(
    val skipped: Int,
    val taken: Int,
    /** Span of time this run covered (now - starting watermark). */
    val spanMs: Long,
    val affectedMedicationIds: Set<Int>,
) {
    /** True when history rows were written; the resolver has then already reconciled. */
    val wroteRows: Boolean get() = skipped + taken > 0

    companion object {
        val EMPTY = ResolveResult(0, 0, 0, emptySet())
    }
}
