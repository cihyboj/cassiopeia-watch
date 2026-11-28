package com.beamburst.casswatch.pairing

import android.app.AlarmManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import com.beamburst.casswatch.data.local.AutoSyncSchedule
import com.beamburst.casswatch.data.local.WatchSettingsCache
import com.beamburst.casswatch.ui.alarms.canScheduleExactAlarms
import com.beamburst.casswatch.utils.AppScopes
import com.beamburst.casswatch.utils.LocalDataStorage
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Keeps watch detection alive without a foreground service.
 *
 * Turning Bluetooth off drops every BLE scan, including the app's fallback PendingIntent scan
 * and (seen on Samsung, 2026-11-27) CDM's own presence scan; nothing re-registers them when
 * Bluetooth comes back, so every auto-sync is missed until the app is opened. An alarm re-arms
 * both every hour and a few minutes before each auto-sync the watch will start; while the
 * process runs, Bluetooth turning on re-arms them at once.
 */
object PresenceRearm {
    private const val REQUEST_CODE = 0x5E1A
    private const val BT_ON_SETTLE_MS = 2_000L

    @Volatile
    private var stateReceiverRegistered = false

    @EntryPoint
    @InstallIn(SingletonComponent::class)
    interface RearmEntryPoint {
        fun deviceAssociationManager(): DeviceAssociationManager
    }

    /** Registers the Bluetooth-on listener for this process. Safe to call more than once. */
    fun registerStateListener(context: Context) {
        if (stateReceiverRegistered) return
        stateReceiverRegistered = true
        ContextCompat.registerReceiver(
            context.applicationContext,
            object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    if (state != BluetoothAdapter.STATE_ON) return
                    val app = context.applicationContext
                    AppScopes.io.launch {
                        // Let the stack finish starting before registering scans.
                        delay(BT_ON_SETTLE_MS)
                        rearmNow(app, "Bluetooth turned on")
                    }
                }
            },
            IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED),
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
    }

    /** Re-registers detection and waits for it (bounded), then schedules the next check. */
    suspend fun rearmNow(context: Context, reason: String) {
        try {
            val manager = EntryPointAccessors.fromApplication(context, RearmEntryPoint::class.java)
                .deviceAssociationManager()
            withTimeoutOrNull(REARM_TIMEOUT_MS) { manager.rearm(reason).join() }
                ?: Timber.w("Presence re-arm did not finish in %d ms", REARM_TIMEOUT_MS)
        } catch (e: Exception) {
            Timber.e(e, "Presence re-arm failed")
        } finally {
            schedule(context)
        }
    }

    /**
     * Sets two alarms: an inexact hourly check, and one just before the next auto-sync a watch
     * will start (exact when allowed), so the pre-sync check never depends on the hourly one.
     * [keepEarlier]: a process start keeps an hourly alarm that is still pending, so frequent
     * process starts cannot keep pushing it out.
     */
    fun schedule(context: Context, now: Long = System.currentTimeMillis(), keepEarlier: Boolean = false) {
        val alarms = context.getSystemService(AlarmManager::class.java)
        val exact = canScheduleExactAlarms(context)
        val zone = ZoneId.systemDefault()
        val syncs = LocalDataStorage.getDeviceAddresses(context).flatMap { address ->
            upcomingAutoSyncs(context, address, now, zone)
        }
        val beforeSync = PresenceRearmSchedule.beforeSyncAt(now, syncs, exact)
        val syncPending = pendingIntent(context, REQUEST_BEFORE_SYNC)
        val scheduledBeforeSync = LocalDataStorage.get(context, KEY_BEFORE_SYNC_AT, null)?.toLongOrNull()
        if (keepEarlier && PresenceRearmSchedule.keepBeforeSync(now, scheduledBeforeSync, beforeSync)) {
            // Still pending and not later than needed: replacing it could skip an imminent sync.
        } else if (beforeSync == null) {
            alarms.cancel(syncPending)
            LocalDataStorage.delete(context, KEY_BEFORE_SYNC_AT)
        } else {
            try {
                if (exact) {
                    alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, beforeSync, syncPending)
                } else {
                    alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, beforeSync, syncPending)
                }
            } catch (e: SecurityException) {
                Timber.w(e, "Exact alarm refused; pre-sync re-arm falls back to an inexact alarm")
                val inexact = PresenceRearmSchedule.beforeSyncAt(now, syncs, exact = false)
                if (inexact != null) alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, inexact, syncPending)
            }
            LocalDataStorage.put(context, KEY_BEFORE_SYNC_AT, beforeSync.toString())
        }

        val scheduled = LocalDataStorage.get(context, KEY_PERIODIC_AT, null)?.toLongOrNull()
        val periodic = now + PresenceRearmSchedule.PERIOD_MS
        if (!keepEarlier || !PresenceRearmSchedule.keepPeriodic(now, scheduled)) {
            alarms.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, periodic, pendingIntent(context, REQUEST_PERIODIC))
            LocalDataStorage.put(context, KEY_PERIODIC_AT, periodic.toString())
        }
        Timber.d(
            "Presence re-arm: before sync %s, hourly %s",
            beforeSync?.let { Instant.ofEpochMilli(it) },
            if (keepEarlier && PresenceRearmSchedule.keepPeriodic(now, scheduled)) "kept" else Instant.ofEpochMilli(periodic),
        )
    }

    private fun pendingIntent(context: Context, requestCode: Int): PendingIntent = PendingIntent.getBroadcast(
        context, requestCode, Intent(context, PresenceRearmReceiver::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    /**
     * The next two auto-syncs the watch will start, from what is on the watch; empty when auto
     * sync is off or unknown. Two, so a sync whose lead time has passed is replaced by the next.
     */
    private fun upcomingAutoSyncs(context: Context, address: String, now: Long, zone: ZoneId): List<Long> {
        val settings = WatchSettingsCache.loadOnWatch(context, address) ?: return emptyList()
        if (!settings.timeAdjustment) return emptyList()
        val hour = if (AutoSyncSchedule.supportsHour(LocalDataStorage.getDeviceName(context, address))) {
            settings.adjustmentTimeHour
        } else {
            0
        }
        val first = AutoSyncSchedule.next(
            LocalDateTime.ofInstant(Instant.ofEpochMilli(now), zone), hour, settings.adjustmentTimeMinutes,
        )
        val second = AutoSyncSchedule.next(first, hour, settings.adjustmentTimeMinutes)
        return listOf(first, second).map { it.atZone(zone).toInstant().toEpochMilli() }
    }

    private const val REQUEST_PERIODIC = 0x5E1A
    private const val REQUEST_BEFORE_SYNC = 0x5E1B
    private const val REARM_TIMEOUT_MS = 8_000L
    private const val KEY_PERIODIC_AT = "PresenceRearmScheduledAt"
    private const val KEY_BEFORE_SYNC_AT = "PresenceRearmBeforeSyncAt"
}

/** Pure timing of the re-arm alarms. */
object PresenceRearmSchedule {
    const val PERIOD_MS = 60 * 60_000L

    /** With an exact alarm the re-arm lands just before the sync; inexact ones can drift ~10 min in Doze. */
    const val EXACT_LEAD_MS = 3 * 60_000L
    const val INEXACT_LEAD_MS = 12 * 60_000L

    /** Pre-sync alarms closer than this are skipped (the current run has just re-armed). */
    const val MIN_DELAY_MS = 30_000L

    /** An hourly alarm this late is taken as lost (Doze delays allow-while-idle alarms less). */
    const val OVERDUE_GRACE_MS = 20 * 60_000L

    /** The pre-sync re-arm time: the earliest sync minus the lead that is not about to pass. */
    fun beforeSyncAt(now: Long, syncs: List<Long>, exact: Boolean): Long? {
        val lead = if (exact) EXACT_LEAD_MS else INEXACT_LEAD_MS
        return syncs.map { it - lead }.filter { it >= now + MIN_DELAY_MS }.minOrNull()
    }

    /**
     * True when the pre-sync alarm set for [scheduledAt] is still pending and fires no later
     * than the one [computed] now (an earlier sync time replaces it).
     */
    fun keepBeforeSync(now: Long, scheduledAt: Long?, computed: Long?): Boolean =
        scheduledAt != null && scheduledAt > now - OVERDUE_GRACE_MS && (computed == null || scheduledAt <= computed)

    /** True when the hourly alarm set for [scheduledAt] is still pending (due soon or slightly late). */
    fun keepPeriodic(now: Long, scheduledAt: Long?): Boolean =
        scheduledAt != null && scheduledAt > now - OVERDUE_GRACE_MS && scheduledAt <= now + PERIOD_MS
}

class PresenceRearmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        val app = context.applicationContext
        AppScopes.io.launch {
            try {
                PresenceRearm.rearmNow(app, "Scheduled check")
            } finally {
                pending.finish()
            }
        }
    }
}
