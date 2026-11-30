package xyz.billybishop4.fleet.tv

import java.util.Calendar
import java.util.TimeZone
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class PlayerOverlayTest {
    private var previousZone: TimeZone? = null

    @Before fun useUtc() {
        previousZone = TimeZone.getDefault()
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"))
    }

    @After fun restoreZone() {
        previousZone?.let { TimeZone.setDefault(it) }
    }

    /** Epoch ms for a UTC wall-clock time on 2026-01-01 (plus [dayOffset] days). */
    private fun at(hour: Int, minute: Int, dayOffset: Int = 0): Long {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"), java.util.Locale.US)
        cal.set(2026, Calendar.JANUARY, 1 + dayOffset, hour, minute, 0)
        cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    @Test fun clockAm() {
        assertEquals("9:05 AM", clockText(at(9, 5)))
    }

    @Test fun clockPm() {
        assertEquals("11:48 PM", clockText(at(23, 48)))
    }

    @Test fun clockMidnightIs12Am() {
        assertEquals("12:07 AM", clockText(at(0, 7)))
    }

    @Test fun clockNoonIs12Pm() {
        assertEquals("12:07 PM", clockText(at(12, 7)))
    }

    @Test fun endsAtMatchesReferencePhoto() {
        // 11:48 PM with 49 minutes remaining ends at 12:37 AM.
        val now = at(23, 48)
        assertEquals("Ends at 12:37 AM", endsAtText(now, positionMs = 9 * 60_000L + 14_000L, durationMs = 58 * 60_000L + 17_000L))
    }

    @Test fun endsAtCrossesMidnight() {
        val now = at(23, 50)
        assertEquals("Ends at 12:20 AM", endsAtText(now, positionMs = 0L, durationMs = 30 * 60_000L))
    }

    @Test fun endsAtUnknownDurationIsNull() {
        assertNull(endsAtText(at(10, 0), positionMs = 0L, durationMs = 0L))
        assertNull(endsAtText(at(10, 0), positionMs = 0L, durationMs = -1L))
    }

    @Test fun endsAtFullyWatchedIsNow() {
        val now = at(15, 30)
        assertEquals("Ends at 3:30 PM", endsAtText(now, positionMs = 60_000L, durationMs = 60_000L))
    }

    @Test fun elapsedTotalUnderAnHour() {
        assertEquals("9:14 / 58:17", formatElapsedTotal(9 * 60_000L + 14_000L, 58 * 60_000L + 17_000L))
    }

    @Test fun elapsedTotalHourLong() {
        assertEquals("1:02:03 / 1:58:17", formatElapsedTotal(3_723_000L, 7_097_000L))
    }

    @Test fun elapsedTotalZeroPosition() {
        assertEquals("0:00 / 58:17", formatElapsedTotal(0L, 58 * 60_000L + 17_000L))
    }

    @Test fun episodeLineWithName() {
        assertEquals("S4 E8 • It's Done", episodeLine(Episode("e1", 4, 8, "It's Done")))
    }

    @Test fun episodeLineWithoutNameHasNoSeparator() {
        assertEquals("S4 E8", episodeLine(Episode("e1", 4, 8, "")))
        assertEquals("S4 E8", episodeLine(Episode("e1", 4, 8, "  ")))
    }

    @Test fun episodeLineMovieIsNull() {
        assertNull(episodeLine(null))
    }

    // --- One player UI: the Live seek slot (programme progress / LIVE indicator) ---

    private fun program(startMin: Long, endMin: Long, name: String = "Show") =
        GuideProgram(name, startMin * 60_000L, endMin * 60_000L)

    @Test fun currentProgramFindsTheAiringShow() {
        val programs = listOf(program(0, 30, "Early"), program(30, 60, "Late"))
        assertEquals("Early", currentProgram(programs, 15 * 60_000L)?.name)
        assertEquals("Late", currentProgram(programs, 45 * 60_000L)?.name)
    }

    @Test fun currentProgramStartInclusiveEndExclusive() {
        val programs = listOf(program(0, 30, "Early"), program(30, 60, "Late"))
        assertEquals("Early", currentProgram(programs, 0L)?.name)
        assertEquals("Late", currentProgram(programs, 30 * 60_000L)?.name)
    }

    @Test fun currentProgramGapAndEmptyAreNull() {
        assertNull(currentProgram(listOf(program(0, 30)), 45 * 60_000L))
        assertNull(currentProgram(emptyList(), 0L))
    }

    @Test fun liveSlotWithoutProgramIsIndicator() {
        assertEquals(LiveSlot.LiveIndicator, liveSlot(1_000L, null))
    }

    @Test fun liveSlotDegenerateProgramIsIndicator() {
        assertEquals(LiveSlot.LiveIndicator, liveSlot(1_000L, program(10, 10)))
        assertEquals(LiveSlot.LiveIndicator, liveSlot(1_000L, program(10, 5)))
    }

    @Test fun liveSlotProgressFraction() {
        val slot = liveSlot(15 * 60_000L, program(0, 60))
        assertTrue(slot is LiveSlot.Progress)
        assertEquals(0.25f, (slot as LiveSlot.Progress).fraction, 0.001f)
    }

    @Test fun liveSlotFractionClampsOutsideTheProgram() {
        assertEquals(0f, (liveSlot(-5 * 60_000L, program(0, 60)) as LiveSlot.Progress).fraction, 0.001f)
        assertEquals(1f, (liveSlot(90 * 60_000L, program(0, 60)) as LiveSlot.Progress).fraction, 0.001f)
    }
}
