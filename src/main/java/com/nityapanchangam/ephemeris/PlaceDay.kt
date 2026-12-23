package com.nityapanchangam.ephemeris

import java.util.Calendar
import java.util.Date
import java.util.TimeZone

/**
 * Whose midnight a day starts at. The same as the iOS engine's PlaceDay.
 *
 * A caller asks for a day with a Date on the device's own calendar: "the 24th". The panchang of
 * the 24th at a place runs from the 24th's midnight THERE. Cut at the device's midnight instead,
 * the 24th asked for New York on a phone in India began on New York's afternoon of the 23rd, so
 * the day got the 24th's sunrise with the 23rd's sunset, and every muhurat between them was
 * wrong; Auckland got the sunrise of the 25th.
 *
 * So days stay dated on the device's calendar everywhere, as calendars, keys and festivals
 * already are, and only the midnight they start at is the place's. Where the device and the
 * place share a clock, all of this is the device's calendar and changes nothing.
 */
object PlaceDay {

    /** A day at the place, as instants. */
    data class Hours(val start: Date, val end: Date) {
        operator fun contains(instant: Date): Boolean = !instant.before(start) && instant.before(end)
    }

    /**
     * The zone of the place the panchang is for. The app sets it once, at launch, to a function
     * that reads the place it has saved, so everything here, and every repository made by
     * [PanchangRepository.atPlace], follows a change of place. Left alone it is the device's own.
     */
    @Volatile
    var zone: () -> TimeZone = { TimeZone.getDefault() }

    /** The device's calendar on the place's clock: for reading instants, not days. */
    fun calendar(instant: Date = Date()): Calendar = calendar(zone(), instant)

    internal fun calendar(zone: TimeZone, instant: Date): Calendar =
        Calendar.getInstance(zone).apply { time = instant }

    private fun sharesClock(zone: TimeZone): Boolean {
        val device = TimeZone.getDefault()
        return zone.id == device.id || zone.hasSameRules(device)
    }

    // Day to instants

    /** The instant [day], a day on the device's calendar, begins at the place. */
    fun midnight(day: Date): Date = midnight(day, zone())

    internal fun midnight(day: Date, zone: TimeZone): Date {
        val device = Calendar.getInstance().apply { time = day }
        if (sharesClock(zone)) return device.toMidnight().time
        val place = Calendar.getInstance(zone)
        place.clear()
        // Lenient, so where the clocks go forward at midnight itself this is the day's first instant.
        place.set(Calendar.ERA, device.get(Calendar.ERA))
        place.set(device.get(Calendar.YEAR), device.get(Calendar.MONTH), device.get(Calendar.DAY_OF_MONTH))
        return place.firstMidnight()
    }

    /** [day] at the place, from its midnight to the next. */
    fun hours(day: Date): Hours = hours(day, zone())

    internal fun hours(day: Date, zone: TimeZone): Hours =
        Hours(midnight(day, zone), midnight(nextDeviceMidnight(day), zone))

    /**
     * An instant that is [day] on both calendars, so a caller may read the date off it in either
     * zone and get the same one. [day] itself where that already holds.
     */
    fun anchor(day: Date): Date = anchor(day, zone())

    internal fun anchor(day: Date, zone: TimeZone): Date {
        if (sharesClock(zone)) return day
        val there = hours(day, zone)
        if (day in there) return day
        // Clocks are at most a little over a day apart, so the two days all but always overlap.
        val from = maxOf(there.start.time, Calendar.getInstance().apply { time = day }.toMidnight().timeInMillis)
        val to = minOf(there.end.time, nextDeviceMidnight(day).time)
        return if (from < to) Date(from + (to - from) / 2) else day
    }

    // Instant to day

    /**
     * The day it is at the place at [instant], as a date on the device's calendar: in Delhi, on
     * the morning of the 24th, New York's is the 23rd. [instant] itself where the two agree.
     */
    fun day(instant: Date = Date()): Date = day(instant, zone())

    internal fun day(instant: Date, zone: TimeZone): Date {
        if (sharesClock(zone)) return instant
        val there = calendar(zone, instant)
        val device = Calendar.getInstance().apply { time = instant }
        if (there.sameDate(device)) return instant
        device.clear()
        device.set(Calendar.ERA, there.get(Calendar.ERA))
        device.set(there.get(Calendar.YEAR), there.get(Calendar.MONTH), there.get(Calendar.DAY_OF_MONTH))
        return anchor(device.time, zone)
    }

    /** [day], at the device's midnight: the form days are compared and stored in. */
    fun start(instant: Date = Date()): Date =
        Calendar.getInstance().apply { time = day(instant) }.toMidnight().time

    fun isToday(date: Date, now: Date = Date()): Boolean = sameDeviceDay(date, day(now))

    /** Whether [instant] comes on [day] at the place. */
    fun falls(instant: Date, day: Date): Boolean = sameDeviceDay(day(instant), day)

    /** When the place's day changes next. */
    fun nextMidnight(after: Date = Date()): Date =
        calendar(after).toMidnight().apply { add(Calendar.DAY_OF_YEAR, 1) }.firstMidnight()

    private fun sameDeviceDay(a: Date, b: Date): Boolean =
        Calendar.getInstance().apply { time = a }.sameDate(Calendar.getInstance().apply { time = b })

    private fun nextDeviceMidnight(day: Date): Date =
        Calendar.getInstance().apply { time = day }.toMidnight().apply { add(Calendar.DAY_OF_YEAR, 1) }.time

    /** Where the clocks go back to midnight the day has two, and Calendar gives the second. */
    private fun Calendar.firstMidnight(): Date {
        val earlier = (clone() as Calendar).apply { timeInMillis -= timeZone.dstSavings }
        return if (earlier.sameDate(this)) earlier.time else time
    }

    private fun Calendar.toMidnight(): Calendar = apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }

    private fun Calendar.sameDate(other: Calendar): Boolean =
        get(Calendar.ERA) == other.get(Calendar.ERA) &&
            get(Calendar.YEAR) == other.get(Calendar.YEAR) &&
            get(Calendar.DAY_OF_YEAR) == other.get(Calendar.DAY_OF_YEAR)
}
