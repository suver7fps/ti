package app.ti

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

class ReminderTest {
    private val msk = ZoneId.of("Europe/Moscow")
    private fun at(s: String, zone: ZoneId = msk) = java.time.LocalDateTime.parse(s).atZone(zone)
    private fun day(t: ZonedDateTime) = Days.of(t.toInstant().toEpochMilli(), t.zone)

    @Test fun laterToday() = assertEquals(at("2027-01-01T21:00"), Days.next(at("2027-01-01T18:30"), 21 * 60))

    @Test fun tomorrowOncePassed() = assertEquals(at("2027-01-01T21:00"), Days.next(at("2026-12-31T21:30"), 21 * 60))

    @Test fun theAlarmItselfMovesToTomorrow() = assertEquals(at("2027-01-02T21:00"), Days.next(at("2027-01-01T21:00"), 21 * 60))

    @Test fun clockTimeSurvivesDaylightSaving() {
        val berlin = ZoneId.of("Europe/Berlin")
        assertEquals(at("2027-03-28T21:00", berlin), Days.next(at("2027-03-27T21:00", berlin), 21 * 60))
    }

    @Test fun shotAfterMidnightBelongsToTheEveningBefore() {
        assertEquals(day(at("2027-01-01T21:00")), day(at("2027-01-02T00:42")))
        assertNotEquals(day(at("2027-01-02T21:00")), day(at("2027-01-02T00:42")))
    }
}
