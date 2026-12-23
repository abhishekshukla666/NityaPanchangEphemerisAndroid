package com.nityapanchangam.ephemeris

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.time.Instant
import java.util.Calendar
import java.util.Date
import java.util.TimeZone

/** A place on another clock than the device's: its days start at its own midnight. Matches iOS. */
class PlaceDayTest {

    private val device = TimeZone.getDefault()
    private val zones = listOf(
        "Asia/Kolkata", "Asia/Kathmandu", "Asia/Dubai", "Europe/London", "America/New_York",
        "America/Los_Angeles", "Pacific/Honolulu", "Australia/Sydney", "Pacific/Auckland",
        "Pacific/Kiritimati", "America/Havana"
    ).map(TimeZone::getTimeZone)

    @Before fun inIndia() = TimeZone.setDefault(TimeZone.getTimeZone("Asia/Kolkata"))

    @After fun restore() {
        TimeZone.setDefault(device)
        PlaceDay.zone = { TimeZone.getDefault() }
    }

    private fun day(y: Int, m: Int, d: Int, hour: Int = 0): Date =
        Calendar.getInstance().apply { clear(); set(y, m - 1, d, hour, 0, 0) }.time

    private fun date(zone: TimeZone, instant: Date): List<Int> = Calendar.getInstance(zone).run {
        time = instant
        listOf(get(Calendar.YEAR), get(Calendar.MONTH) + 1, get(Calendar.DAY_OF_MONTH))
    }

    @Test fun aDayRunsFromThePlacesMidnightToTheNext() {
        for (zone in zones) for (month in 1..12) for (dayOfMonth in 1..28) {
            val hours = PlaceDay.hours(day(2026, month, dayOfMonth, 9), zone)
            val expected = listOf(2026, month, dayOfMonth)
            assertEquals(zone.id, expected, date(zone, hours.start))
            assertEquals(zone.id, expected, date(zone, Date(hours.end.time - 1)))
            assertFalse(zone.id, expected == date(zone, Date(hours.start.time - 1)))
            assertFalse(zone.id, expected == date(zone, hours.end))
        }
    }

    @Test fun anAnchoredDateIsTheSameDayOnBothClocks() {
        for (zone in zones) for (hour in listOf(0, 9, 23)) {
            val anchored = PlaceDay.anchor(day(2026, 12, 1, hour), zone)
            assertEquals(zone.id, listOf(2026, 12, 1), date(TimeZone.getDefault(), anchored))
            assertEquals(zone.id, listOf(2026, 12, 1), date(zone, anchored))
        }
    }

    @Test fun todayIsThePlacesDate() {
        val instant = Date.from(Instant.parse("2026-12-24T02:30:00Z")) // 8 AM in Delhi
        for ((zone, expected) in listOf("Asia/Kolkata" to 24, "America/New_York" to 23, "Pacific/Auckland" to 24)) {
            val day = PlaceDay.day(instant, TimeZone.getTimeZone(zone))
            assertEquals(zone, listOf(2026, 12, expected), date(TimeZone.getDefault(), day))
        }
    }

    @Test fun aPlaceOnTheDevicesClockChangesNothing() {
        val now = Date()
        for (id in listOf("Asia/Kolkata", "Asia/Calcutta")) {
            val zone = TimeZone.getTimeZone(id)
            assertEquals(now, PlaceDay.day(now, zone))
            assertEquals(now, PlaceDay.anchor(now, zone))
        }
        assertEquals(day(2026, 12, 24), PlaceDay.midnight(day(2026, 12, 24, 15)))
    }

    @Test fun theAppsPlaceIsFollowed() {
        PlaceDay.zone = { TimeZone.getTimeZone("America/New_York") }
        val day = day(2026, 12, 24)
        val hours = PlaceDay.hours(day)
        assertEquals(86_400_000L, hours.end.time - hours.start.time)
        assertTrue(PlaceDay.falls(hours.start, day))
        assertFalse(PlaceDay.falls(Date(hours.start.time - 1), day))
        assertFalse(PlaceDay.falls(hours.end, day))
        assertEquals(hours.end, PlaceDay.nextMidnight(hours.start))
        assertTrue(PlaceDay.isToday(day, Date(hours.start.time + 3_600_000)))
        assertEquals(day, PlaceDay.start(Date(hours.start.time + 3_600_000)))
    }
}
