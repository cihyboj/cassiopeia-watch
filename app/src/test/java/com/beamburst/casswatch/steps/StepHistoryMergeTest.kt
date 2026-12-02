package com.beamburst.casswatch.steps

import com.beamburst.casswatch.ui.time.stepsChartModel
import org.avmedia.gshockapi.model.StepCounterData
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime

class StepHistoryMergeTest {
    private val nov21 = LocalDate.of(2026, 11, 21)

    private fun reading(
        at: LocalDateTime,
        today: Int?,
        daily: List<Int?> = emptyList(),
        byHour: List<Int?> = List(24) { null },
        warnings: List<String> = emptyList(),
        bcd: Int? = null,
    ) = StepCounterData(
        timestamp = at,
        hourlySteps = emptyList(),
        dailyHistory = daily,
        dailyDistances = daily.map { it?.let { s -> s / 2 } },
        currentDaySteps = today,
        distanceMeters = today?.let { it / 2 },
        hourlyByHour = byHour,
        warnings = warnings,
        bcdTotalSteps = bcd,
    )

    @Test
    fun `today uses the total the watch displays`() {
        val h = StepHistoryMerge.merge(StepHistory(), reading(nov21.atTime(13, 55), 1459, bcd = 1457), 1L)
        assertEquals(1457, h.days[nov21]?.steps)
    }

    @Test
    fun `a zero or larger display total falls back to the record total`() {
        val zero = StepHistoryMerge.merge(StepHistory(), reading(nov21.atTime(13, 55), 1459, bcd = 0), 1L)
        assertEquals(1459, zero.days[nov21]?.steps)
        val larger = StepHistoryMerge.merge(StepHistory(), reading(nov21.atTime(13, 55), 1459, bcd = 9000), 1L)
        assertEquals(1459, larger.days[nov21]?.steps)
    }

    @Test
    fun `today and the 7 daily summaries land on their dates`() {
        val h = StepHistoryMerge.merge(StepHistory(), reading(nov21.atTime(15, 7), 4000, listOf(9000, 8000, null)), 1L)
        assertEquals(4000, h.days[nov21]?.steps)
        assertEquals(DaySource.TODAY, h.days[nov21]?.source)
        assertEquals(9000, h.days[nov21.minusDays(1)]?.steps)
        assertEquals(8000, h.days[nov21.minusDays(2)]?.steps)
        assertNull("unknown is not zero", h.days[nov21.minusDays(3)])
    }

    @Test
    fun `a finished day's summary replaces the running total read that day`() {
        val first = StepHistoryMerge.merge(StepHistory(), reading(nov21.atTime(21, 7), 7000), 1L)
        val next = StepHistoryMerge.merge(first, reading(nov21.plusDays(1).atTime(3, 7), 100, listOf(7600)), 2L)
        assertEquals(7600, next.days[nov21]?.steps)
        assertEquals(DaySource.SUMMARY, next.days[nov21]?.source)
        // A later running total never overrides the summary.
        val again = StepHistoryMerge.merge(next, reading(nov21.atTime(23, 0), 7500), 3L)
        assertEquals(7600, again.days[nov21]?.steps)
    }

    @Test
    fun `an older running total does not lower today`() {
        val h1 = StepHistoryMerge.merge(StepHistory(), reading(nov21.atTime(15, 7), 5000), 2L)
        val h2 = StepHistoryMerge.merge(h1, reading(nov21.atTime(9, 7), 1200), 3L)
        assertEquals(5000, h2.days[nov21]?.steps)
        assertEquals(nov21.atTime(15, 7), h2.watchTimestamp)
    }

    @Test
    fun `cached repeats and unavailable records are ignored`() {
        val base = StepHistoryMerge.merge(StepHistory(), reading(nov21.atTime(15, 7), 5000), 2L)
        val cached = reading(nov21.atTime(15, 8), 9999, warnings = listOf("cached: peek transaction still open in this connection"))
        assertSame(base, StepHistoryMerge.merge(base, cached, 3L))
        assertSame(base, StepHistoryMerge.merge(base, StepCounterData.unavailable(), 3L))
    }

    @Test
    fun `hourly slots after the reading's hour are dropped`() {
        val byHour = List(24) { h -> if (h == 8 || h == 23) 100 else null }
        val h = StepHistoryMerge.merge(StepHistory(), reading(nov21.atTime(9, 7), 300, byHour = byHour), 1L)
        assertEquals(100, h.hourly[8])
        assertNull(h.hourly[23])
        assertEquals(nov21, h.hourlyDate)
    }

    @Test
    fun `days older than the limit are pruned`() {
        val old = StepHistory(days = mapOf(nov21.minusDays(500) to DaySteps(1, null, DaySource.SUMMARY, 0L)))
        val h = StepHistoryMerge.merge(old, reading(nov21.atTime(9, 0), 10), 1L)
        assertTrue(h.days.keys.all { it >= nov21.minusDays(StepHistoryMerge.MAX_DAYS) })
    }

    @Test
    fun `json round trip keeps everything`() {
        val h = StepHistoryMerge.withGoal(
            StepHistoryMerge.merge(StepHistory(), reading(nov21.atTime(15, 7), 4000, listOf(9000), List(24) { if (it == 14) 55 else null }), 42L),
            8000, nov21,
        )
        assertEquals(h, StepHistoryJson.decode(StepHistoryJson.encode(h)))
        assertEquals(StepHistory(), StepHistoryJson.decode("not json"))
    }

    @Test
    fun `chart shows the last 7 days and hides stale hourly data`() {
        val h = StepHistoryMerge.merge(StepHistory(), reading(nov21.atTime(15, 7), 4000, listOf(9000)), 1L)
        val sameDay = stepsChartModel(h, nov21)!!
        assertEquals(7, sameDay.week.size)
        assertEquals(nov21 to 4000, sameDay.week.last())
        assertEquals(24, sameDay.hourly.size)
        val nextDay = stepsChartModel(h, nov21.plusDays(1))!!
        assertNull(nextDay.todaySteps)
        assertTrue(nextDay.hourly.isEmpty())
        assertNull(stepsChartModel(StepHistory(), nov21))
    }

    @Test
    fun `a record emptied by a closed transaction never lowers known days or hours`() {
        val byHour = List(24) { h -> if (h == 8) 400 else if (h == 9) 50 else null }
        val first = StepHistoryMerge.merge(StepHistory(), reading(nov21.atTime(9, 30), 900, listOf(7000), byHour), 1L)
        // After the close the watch returns only the newer hour, emptied summaries and zeros.
        val later = List(24) { h -> if (h == 9) 120 else if (h == 8) 0 else null }
        val next = StepHistoryMerge.merge(first, reading(nov21.atTime(9, 55), 970, listOf(0), later), 2L)
        assertEquals(7000, next.days[nov21.minusDays(1)]?.steps)
        assertEquals(970, next.days[nov21]?.steps)
        assertEquals(400, next.hourly[8])
        assertEquals(120, next.hourly[9])
    }

    @Test
    fun `a new day starts a fresh hourly list`() {
        val first = StepHistoryMerge.merge(StepHistory(), reading(nov21.atTime(22, 0), 900, byHour = List(24) { 10 }), 1L)
        val next = StepHistoryMerge.merge(first, reading(nov21.plusDays(1).atTime(1, 30), 20, byHour = List(24) { if (it == 0) 20 else null }), 2L)
        assertEquals(nov21.plusDays(1), next.hourlyDate)
        assertEquals(20, next.hourly[0])
        assertNull(next.hourly[5])
    }

    @Test
    fun `step reminder choice stays pending until the watch shows it`() {
        val day = LocalDate.of(2026, 12, 2)
        val read = StepHistoryMerge.withProfile(StepHistory(), goal = 12345, reminder = false, readOn = day)
        assertEquals(false, StepHistoryMerge.shownReminder(read))

        val wanted = StepHistoryMerge.wantProfile(read, reminder = true, goal = null)
        assertEquals(true, wanted.reminderWanted)
        assertEquals(true, StepHistoryMerge.shownReminder(wanted))

        // A read before the write keeps it pending; the read-back that shows it clears it.
        assertEquals(true, StepHistoryMerge.withProfile(wanted, 12345, false, day).reminderWanted)
        val confirmed = StepHistoryMerge.withProfile(wanted, 12345, true, day)
        assertNull(confirmed.reminderWanted)
        assertEquals(true, confirmed.reminder)

        // Switching back while the ON write is in flight: OFF stays pending past the ON read-back.
        val back = StepHistoryMerge.wantProfile(wanted, reminder = false, goal = null)
        assertEquals(false, back.reminderWanted)
        assertEquals(false, StepHistoryMerge.withProfile(back, 12345, true, day).reminderWanted)
        assertNull(StepHistoryMerge.withProfile(back, 12345, false, day).reminderWanted)
    }

    @Test
    fun `step reminder survives json`() {
        val history = StepHistory(reminder = false, reminderWanted = true)
        val back = StepHistoryJson.decode(StepHistoryJson.encode(history))
        assertEquals(false, back.reminder)
        assertEquals(true, back.reminderWanted)
        assertNull(StepHistoryJson.decode(StepHistoryJson.encode(StepHistory())).reminder)
    }

    @Test
    fun `goal choice stays pending until read back and leaves the reminder alone`() {
        val day = LocalDate.of(2026, 12, 2)
        val read = StepHistoryMerge.withProfile(StepHistory(), goal = 12345, reminder = true, readOn = day)
        val wanted = StepHistoryMerge.wantProfile(read, reminder = null, goal = 8000)
        assertEquals(8000, StepHistoryMerge.shownGoal(wanted))
        assertNull(wanted.reminderWanted)
        assertTrue(wanted.profilePending)
        assertEquals(8000, StepHistoryMerge.withProfile(wanted, 12345, true, day).goalWanted)
        val confirmed = StepHistoryMerge.withProfile(wanted, 8000, true, day)
        assertNull(confirmed.goalWanted)
        assertEquals(8000, confirmed.goal)
        assertEquals(8000, StepHistoryJson.decode(StepHistoryJson.encode(wanted)).goalWanted)
    }
}
