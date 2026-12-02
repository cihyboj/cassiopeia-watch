package com.beamburst.casswatch.steps

import android.content.Context
import com.beamburst.casswatch.data.local.SyncDetails
import com.beamburst.casswatch.utils.SyncHistoryLogger
import com.beamburst.casswatch.data.local.SyncKind
import com.beamburst.casswatch.data.local.SyncTrigger
import com.beamburst.casswatch.data.local.WatchConnectionSession
import com.beamburst.casswatch.pairing.WatchConnectCoordinator
import com.beamburst.casswatch.pairing.WatchConnectionChangedException
import com.beamburst.casswatch.pairing.guardWrites
import com.beamburst.casswatch.utils.AppScopes
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.avmedia.gshockapi.IGShockAPI
import org.avmedia.gshockapi.WatchInfo
import org.avmedia.gshockapi.model.StepCounterData
import timber.log.Timber
import java.time.LocalDate
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Reads the step counter at the end of a connection's work and merges it into [StepHistoryStore].
 *
 * Normal connections peek: the transaction stays open and the watch keeps its records. Firmware
 * auto-syncs close it (`04 11`), because an open transaction keeps the watch waiting ~60 s and it
 * then reports the sync as failed (ERR, seen 2026-11-23). Closing consumes the hourly and daily
 * records on the watch, so the phone's history is the only copy from then on. Runs after the
 * time/alarm results are recorded, so a slow or failed read never affects them.
 */
@Singleton
class StepSyncer @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val store: StepHistoryStore,
    private val syncLogger: SyncHistoryLogger,
    private val api: IGShockAPI,
    private val coordinator: WatchConnectCoordinator,
    private val session: WatchConnectionSession,
) {
    /**
     * Queues a read as separate session work. The session's work mutex is FIFO, so the read
     * runs after the time, alarm and settings work already queued for this connection, and
     * never holds the session while that work waits. Dropped if the connection ends first.
     */
    fun schedule(ready: WatchConnectionSession.Ready, trigger: SyncTrigger, budgetMs: Long, readGoal: Boolean) {
        if (!WatchInfo.hasStepCounter || !StepHistoryStore.isReadingEnabled(context)) return
        AppScopes.io.launch {
            try {
                coordinator.withSession(ready) { check ->
                    read(api.guardWrites(check), ready.address, trigger, budgetMs, readGoal)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: WatchConnectionChangedException) {
                // The link ended before the read could start; nothing to record.
            } catch (e: Exception) {
                Timber.w(e, "Step read could not run")
            }
        }
    }

    /**
     * @param api the session-guarded API of the current connection.
     * @param budgetMs how long the read may take; firmware auto-syncs drop the link ~8-10 s in.
     * @param readGoal also read the step goal (at most once a day).
     * @param closeTransaction end the watch's lifelog transaction after the read. The watch then
     *   drops the hourly and daily records it returned; the raw record is kept for diagnosis.
     *   Pass the unguarded API after checking the session: a guarded call re-checks the session
     *   after the read and would discard records the watch has already let go of.
     */
    suspend fun read(
        api: IGShockAPI,
        address: String,
        trigger: SyncTrigger,
        budgetMs: Long,
        readGoal: Boolean,
        closeTransaction: Boolean = false,
        clock: () -> Long = System::currentTimeMillis,
    ) {
        if (!WatchInfo.hasStepCounter || !StepHistoryStore.isReadingEnabled(context)) return
        if (closeTransaction) {
            readAndClose(api, address, trigger, budgetMs, clock)
            return
        }
        var data: StepCounterData? = null
        var readError: String? = null
        try {
            data = withTimeoutOrNull(budgetMs) { api.getStepCount(peek = true) }
            if (data == null) readError = "Step read timed out after $budgetMs ms"
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (gone: WatchConnectionChangedException) {
            // The watch ended the link (firmware auto-sync lasts ~8-10 s): not a failure.
            Timber.i("Step read skipped: connection ended")
            return
        } catch (e: Exception) {
            Timber.w(e, "Step read failed")
            readError = e.message ?: e::class.java.simpleName
        }
        val actions = persist(address, trigger, data, readError, closed = false, clock = clock, record = !readGoal)
        if (!readGoal) return
        if (actions == null) {
            // The step read failed (already recorded); pending profile changes are still sent.
            if (!store.load(address).profilePending) return
            val reminderActions = mutableListOf<String>()
            val error = syncProfileCatching(api, address, reminderActions, budgetMs, force = false)
            recordResult(address, trigger, success = error == null, error = error, actions = reminderActions)
            return
        }
        val goalError = syncProfileCatching(api, address, actions, budgetMs, force = false)
        recordResult(address, trigger, success = goalError == null, error = goalError, actions = actions)
    }

    /**
     * Chooses the watch's Step Reminder and/or step goal (null = unchanged). Sent now when a
     * normal connection is up, else at the next normal connection; never during a firmware
     * auto-sync, which has no time to spare.
     */
    fun setProfile(address: String, reminder: Boolean?, goal: Int?) {
        if (reminder == null && goal == null) return
        AppScopes.io.launch {
            store.update(address) { StepHistoryMerge.wantProfile(it, reminder, goal) }
            val ready = session.matching(address) ?: return@launch
            if (api.isAutoTimeStarted()) return@launch
            try {
                coordinator.withSession(ready) { check ->
                    // Only known once the connection is initialized; withSession waits for that.
                    if (api.isAutoTimeStarted()) return@withSession
                    if (!store.load(address).profilePending) return@withSession
                    val actions = mutableListOf<String>()
                    val error = syncProfileCatching(api.guardWrites(check), address, actions, NORMAL_CONNECTION_BUDGET_MS, force = true)
                    recordResult(address, SyncTrigger.MANUAL_SEND_SETTINGS, success = error == null, error = error, actions = actions)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: WatchConnectionChangedException) {
                // Stays pending for the next normal connection.
            } catch (e: Exception) {
                Timber.w(e, "Exercise profile change could not be sent")
            }
        }
    }

    /** [syncProfile], returning an error for the sync history instead of throwing. */
    private suspend fun syncProfileCatching(
        api: IGShockAPI,
        address: String,
        actions: MutableList<String>,
        budgetMs: Long,
        force: Boolean,
    ): String? = try {
        syncProfile(api, address, actions, budgetMs, force)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (gone: WatchConnectionChangedException) {
        Timber.i("Exercise profile skipped: connection ended")
        null
    } catch (e: Exception) {
        Timber.w(e, "Exercise profile failed")
        "Exercise profile: ${e.message ?: e::class.java.simpleName}"
    }

    /**
     * Reads the exercise profile (goal and Step Reminder) at most once a day, or when the
     * reminder is unknown or a change is pending, and sends a pending change. The write starts
     * from the profile just read, so the goal, height, weight and other flag bits are kept.
     * @return an error for the sync history, or null.
     */
    private suspend fun syncProfile(
        api: IGShockAPI,
        address: String,
        actions: MutableList<String>,
        budgetMs: Long,
        force: Boolean,
    ): String? {
        val today = LocalDate.now()
        val generation = store.generation(address)
        val history = store.load(address)
        val due = force || history.goalReadOn != today || history.reminder == null || history.profilePending
        if (!due) return null
        val profile = withTimeoutOrNull(budgetMs) { api.getExerciseProfile() }
            ?: return if (history.profilePending) "Exercise profile not read; changes not sent" else null
        store.update(address, generation) { StepHistoryMerge.withProfile(it, profile.stepGoal, profile.stepReminder, today) }
        actions += "Step goal read"
        val pending = store.load(address)
        if (!pending.profilePending) return null
        val reminder = pending.reminderWanted
        val goal = pending.goalWanted
        var next = profile
        if (reminder != null) next = next.withStepReminder(reminder)
        if (goal != null) next = next.copy(stepGoal = goal)
        api.setExerciseProfile(next)
        val back = withTimeoutOrNull(budgetMs) { api.getExerciseProfile() }
            ?: return "Exercise profile sent, not confirmed"
        store.update(address, generation) { StepHistoryMerge.withProfile(it, back.stepGoal, back.stepReminder, today) }
        if ((reminder != null && back.stepReminder != reminder) || (goal != null && back.stepGoal != goal)) {
            return "Exercise profile change not taken by the watch"
        }
        if (reminder != null) actions += if (reminder) "Step Reminder on" else "Step Reminder off"
        if (goal != null) actions += "Step goal set"
        return null
    }

    /**
     * The library sends the close as soon as the whole record has arrived, so from then on the
     * phone holds the only copy. The read and the save therefore run outside the caller's
     * coroutine: cancelling the session (link drop) or the caller's [budgetMs] cannot drop a
     * record the watch has already let go of. The caller only waits for the read itself, at
     * most [budgetMs]: a slower read may finish after the caller's next writes (the time), but
     * holding the time back for it would risk the sync itself; the record is saved either way.
     */
    private suspend fun readAndClose(
        api: IGShockAPI,
        address: String,
        trigger: SyncTrigger,
        budgetMs: Long,
        clock: () -> Long,
    ) {
        val readDone = CompletableDeferred<Unit>()
        val generation = store.generation(address)
        // UNDISPATCHED: the request goes out now, on the connection the caller just checked,
        // not later when a thread is free (by then another watch could be connected).
        AppScopes.io.launch(NonCancellable, start = CoroutineStart.UNDISPATCHED) {
            var data: StepCounterData? = null
            var readError: String? = null
            try {
                // The library ends a pending read when the link drops; this is only a backstop.
                data = withTimeoutOrNull(CLOSING_READ_LIMIT_MS) { api.getStepCount(peek = false) }
                if (data == null) readError = "Step read timed out after $CLOSING_READ_LIMIT_MS ms"
            } catch (gone: WatchConnectionChangedException) {
                Timber.i("Step read skipped: connection ended")
                readDone.complete(Unit)
                return@launch
            } catch (e: Exception) {
                Timber.w(e, "Step read failed")
                readError = e.message ?: e::class.java.simpleName
            }
            readDone.complete(Unit)
            persist(address, trigger, data, readError, closed = true, clock = clock, generation = generation)
        }
        withTimeoutOrNull(budgetMs) { readDone.await() }
    }

    /**
     * Merges a reading into the store. Returns the history actions when the reading was usable
     * and [record] is false (the caller records after adding to them), else records and
     * returns null for a failure.
     */
    private suspend fun persist(
        address: String,
        trigger: SyncTrigger,
        data: StepCounterData?,
        readError: String?,
        closed: Boolean,
        clock: () -> Long,
        record: Boolean = true,
        generation: Long? = null,
    ): MutableList<String>? {
        val actions = mutableListOf<String>()
        var error = readError
        try {
            if (closed && data?.raw != null) {
                // The library closes the transaction as soon as the whole record has arrived.
                actions += "Transaction closed"
                store.saveRaw(address, data.raw!!, clock(), generation)
            }
            when {
                data == null -> Unit
                !StepHistoryMerge.isUsable(data) -> {
                    // Warnings can quote step counts; sync history is backed up, so log them only.
                    Timber.w("Step record unusable: %s", data.warnings)
                    error = "Step record unusable"
                }
                else -> {
                    store.update(address, generation) { StepHistoryMerge.merge(it, data, clock()) }
                    // Sync history is in Android backup; step counts stay in the step store only.
                    actions += "Step history updated"
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            Timber.w(e, "Step history not saved")
            error = e.message ?: "Step history not saved"
        }
        if (error != null) {
            recordResult(address, trigger, success = false, error = error, actions = actions)
            return null
        }
        if (record) recordResult(address, trigger, success = true, error = null, actions = actions)
        return actions
    }

    private suspend fun recordResult(
        address: String,
        trigger: SyncTrigger,
        success: Boolean,
        error: String?,
        actions: List<String>,
    ) {
        syncLogger.record(
            address = address,
            trigger = trigger,
            kinds = setOf(SyncKind.STEPS),
            success = success,
            errorMessage = error,
            details = SyncDetails(
                alarmHashes = null,
                eventCount = null,
                hourlySignalTarget = null,
                timeMs = null,
                actions = actions.ifEmpty { null },
            ),
        )
    }

    companion object {
        /** Backstop for a closing read that outlives its caller's budget. */
        private const val CLOSING_READ_LIMIT_MS = 30_000L

        /** Firmware auto-sync: whatever is left of the ~8-10 s link after the time write. */
        const val AUTO_SYNC_BUDGET_MS = 3_000L
        const val NORMAL_CONNECTION_BUDGET_MS = 8_000L
    }
}
