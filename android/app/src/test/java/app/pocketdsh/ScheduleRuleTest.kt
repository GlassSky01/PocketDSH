package app.pocketdsh

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.time.Instant

class ScheduleRuleTest {
    private fun epoch(text: String) = Instant.parse(text).toEpochMilli()
    private fun rule(parts: String, base: String = "DTSTART:20260101T090000Z") =
        ScheduleRule("$base\nRRULE:FREQ=$parts")

    @Test fun realWallClockAndDaylightSavings() {
        val gap = rule("DAILY;COUNT=2", "DTSTART;TZID=America/New_York:20260307T023000")
        assertEquals(epoch("2026-03-09T06:30:00Z"), gap.next(epoch("2026-03-07T07:30:00Z")))
        assertNull(gap.next(epoch("2026-03-09T06:30:00Z")))
        assertThrows(IllegalArgumentException::class.java) {
            rule("DAILY", "DTSTART;TZID=America/New_York:20260308T023000")
        }
        val repeated = rule("DAILY", "DTSTART;TZID=America/New_York:20261031T013000")
        val first = epoch("2026-11-01T05:30:00Z")
        assertEquals(first, repeated.next(first - 1))
        assertEquals(epoch("2026-11-02T06:30:00Z"), repeated.next(first))
        assertEquals("2026-11-01T01:30:00-04:00", repeated.localTime(first))
        val minutes = rule("MINUTELY", "DTSTART;TZID=America/New_York:20261031T013000")
        val duringOverlap = minutes.resolve(first, epoch("2026-11-01T06:25:00Z"))
        assertEquals(epoch("2026-11-01T05:59:00Z"), duringOverlap.latest)
        assertEquals(epoch("2026-11-01T07:00:00Z"), duringOverlap.next)
    }

    @Test fun lastWeekdayAndOrdinalRulesUseLocalCalendar() {
        val last = rule("MONTHLY;BYDAY=MO,TU,WE,TH,FR;BYSETPOS=-1", "DTSTART;TZID=Asia/Shanghai:20260101T090000")
        val january = epoch("2026-01-30T01:00:00Z")
        assertEquals(january, last.next(0))
        assertEquals(epoch("2026-02-27T01:00:00Z"), last.next(january))
        assertNull(rule("MONTHLY;BYDAY=1MO,TH").next(0))
        assertEquals(epoch("2026-01-05T09:00:00Z"), rule("MONTHLY;BYDAY=1MO,MO").next(0))
        val third = rule("MONTHLY;BYDAY=3TH")
        assertEquals(epoch("2026-01-15T09:00:00Z"), third.next(0))
        val leap = rule("YEARLY;BYMONTH=2;BYMONTHDAY=29")
        assertEquals(epoch("2028-02-29T09:00:00Z"), leap.next(0))
        assertEquals(epoch("2026-12-31T09:00:00Z"), rule("YEARLY;BYYEARDAY=-1").next(0))
        assertEquals(epoch("2026-01-05T09:00:00Z"), rule("YEARLY;BYDAY=MO;BYWEEKNO=2").next(0))
        assertEquals(epoch("2026-01-02T09:00:00Z"), rule("WEEKLY;INTERVAL=2;BYDAY=FR;WKST=SU").next(0))
    }

    @Test fun exhaustionAndMissedRunsAreDeterministic() {
        val now = epoch("2026-01-03T10:30:00Z")
        val first = epoch("2026-01-01T09:00:00Z")
        assertNull(rule("DAILY;COUNT=1").next(first))
        val until = rule("HOURLY;INTERVAL=5;UNTIL=20260102T100000Z")
        assertEquals(ScheduleRule.Window(epoch("2026-01-02T10:00:00Z"), null), until.resolve(first, now))
        assertEquals(ScheduleRule.Window(epoch("2026-01-02T09:00:00Z"), null),
            rule("DAILY;COUNT=2").resolve(first, now))
        val calendar = rule("DAILY;BYHOUR=9,12,16;BYMINUTE=15,30")
        assertEquals(ScheduleRule.Window(epoch("2026-01-03T09:30:00Z"), epoch("2026-01-03T12:15:00Z")),
            calendar.resolve(first, now))
        assertEquals("2026-01-03T10:30:00.000Z", ScheduleRule.utc(now))
    }

    @Test(timeout = 3000) fun seeksInsteadOfEnumeratingAndStopsOnImpossibleDates() {
        val r = rule("MINUTELY", "DTSTART:19000101T000000Z")
        val now = epoch("2026-12-18T02:55:15Z")
        repeat(100) {
            assertEquals(ScheduleRule.Window(epoch("2026-12-18T02:55:00Z"), epoch("2026-12-18T02:56:00Z")),
                r.resolve(0L, now))
        }
        assertNull(rule("YEARLY;BYMONTH=2;BYMONTHDAY=30").next(now))
        assertNull(rule("MINUTELY;INTERVAL=9007199254740991").next(now))
    }

    @Test fun rejectsInvalidAndExcessiveSchedules() {
        for (text in listOf("SECONDLY", "MINUTELY;BYDAY=MO", "DAILY;BYSECOND=1,2", "WEEKLY;BYDAY=1MO",
            "DAILY;INTERVAL=0", "DAILY;COUNT=1001", "WEEKLY;BYDAY=TU,TU", "MONTHLY;BYDAY=0TU",
            "YEARLY;BYDAY=1FR;BYWEEKNO=1", "DAILY;BYSETPOS=1", "DAILY;COUNT=1;UNTIL=20270101T120000Z",
            "DAILY;UNTIL=20260101T120000", "DAILY;BYMONTHDAY=1", "MONTHLY;BYMONTHDAY=32",
            "YEARLY;BYDAY=MO,TU,WE,TH,FR;BYHOUR=0,1,2,3,4,5;BYMINUTE=0,1,2,3,4,5,6,7")) {
            assertThrows(Exception::class.java) { rule(text) }
        }
    }
}
