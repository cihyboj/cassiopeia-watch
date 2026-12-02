package com.beamburst.casswatch.pairing

import com.beamburst.casswatch.pairing.PresenceRearmSchedule.EXACT_LEAD_MS
import com.beamburst.casswatch.pairing.PresenceRearmSchedule.INEXACT_LEAD_MS
import com.beamburst.casswatch.pairing.PresenceRearmSchedule.PERIOD_MS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PresenceRearmScheduleTest {
    private val now = 1_000_000_000L
    private val minute = 60_000L
    private val hours6 = 6 * 60 * minute

    @Test
    fun `no pre-sync alarm when no sync is known`() {
        assertNull(PresenceRearmSchedule.beforeSyncAt(now, emptyList(), exact = true))
    }

    @Test
    fun `just before the sync, however far away`() {
        val sync = now + 65 * minute
        assertEquals(sync - EXACT_LEAD_MS, PresenceRearmSchedule.beforeSyncAt(now, listOf(sync, sync + hours6), exact = true))
        assertEquals(sync - INEXACT_LEAD_MS, PresenceRearmSchedule.beforeSyncAt(now, listOf(sync, sync + hours6), exact = false))
    }

    @Test
    fun `earliest of several watches`() {
        val syncs = listOf(now + 50 * minute, now + 20 * minute)
        assertEquals(now + 20 * minute - EXACT_LEAD_MS, PresenceRearmSchedule.beforeSyncAt(now, syncs, exact = true))
    }

    @Test
    fun `a sync whose lead time has passed gives way to the next one`() {
        // The re-arm ran 3 min before the sync; the next pre-sync alarm is for the sync after.
        val sync = now + 2 * minute
        assertEquals(
            sync + hours6 - EXACT_LEAD_MS,
            PresenceRearmSchedule.beforeSyncAt(now, listOf(sync, sync + hours6), exact = true),
        )
    }

    @Test
    fun `a pending hourly alarm is kept, a lost one is not`() {
        assertTrue(PresenceRearmSchedule.keepPeriodic(now, now + 10 * minute))
        assertTrue(PresenceRearmSchedule.keepPeriodic(now, now + 10_000L)) // due in seconds
        assertTrue(PresenceRearmSchedule.keepPeriodic(now, now - 5 * minute)) // delayed by Doze
        assertFalse(PresenceRearmSchedule.keepPeriodic(now, null))
        assertFalse(PresenceRearmSchedule.keepPeriodic(now, now - 30 * minute)) // lost
        assertFalse(PresenceRearmSchedule.keepPeriodic(now, now + PERIOD_MS + minute)) // clock moved back
    }

    @Test
    fun `a pending pre-sync alarm is kept unless an earlier one is needed`() {
        val sync = now + 30 * minute
        assertTrue(PresenceRearmSchedule.keepBeforeSync(now, now + 10_000L, sync + hours6)) // imminent
        assertTrue(PresenceRearmSchedule.keepBeforeSync(now, sync, null))
        assertFalse(PresenceRearmSchedule.keepBeforeSync(now, sync, sync - 20 * minute)) // sync moved earlier
        assertFalse(PresenceRearmSchedule.keepBeforeSync(now, now - 30 * minute, sync)) // lost
        assertFalse(PresenceRearmSchedule.keepBeforeSync(now, null, sync))
    }
}
