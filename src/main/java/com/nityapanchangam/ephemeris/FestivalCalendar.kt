package com.nityapanchangam.ephemeris

import com.nityapanchangam.ephemeris.models.EkadashiDating
import com.nityapanchangam.ephemeris.models.FestivalRegion
import com.nityapanchangam.ephemeris.models.FestivalRule
import com.nityapanchangam.ephemeris.models.HinduFestival
import com.nityapanchangam.ephemeris.models.ObservationTime
import com.nityapanchangam.ephemeris.models.Paksha
import com.nityapanchangam.ephemeris.models.allFestivalRules
import com.nityapanchangam.ephemeris.models.allStaticFestivalRules
import java.util.Calendar
import java.util.Date
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.roundToInt

/** Where festivals are dated: a place, and the clock its days are cut by. */
internal data class FestivalPlace(val latitude: Double, val longitude: Double, val zone: TimeZone) {
    companion object {
        /**
         * Ujjain, the traditional meridian of Indian panchangs, for the whole of India: a festival
         * there is one nationally agreed day, the way a printed calendar gives it, and does not
         * shift between Mumbai and Guwahati.
         */
        val INDIA = FestivalPlace(23.1765, 75.7885, TimeZone.getTimeZone("Asia/Kolkata"))

        /** The place festivals are dated at for a reader there: India's one reference inside India,
         *  the reader's own place everywhere else. */
        fun forReader(latitude: Double, longitude: Double, zone: TimeZone): FestivalPlace =
            if (zone.id == "Asia/Kolkata" || zone.id == "Asia/Calcutta" || zone.id == "IST") INDIA
            else FestivalPlace(latitude, longitude, zone)
    }
}

/** What festival dating asks of the ephemeris. An interface so the dating can be tested on the JVM,
 *  where the native library cannot run. */
internal interface FestivalSky {
    fun julianDay(instant: Date): Double
    fun tithi(jd: Double): Int
    fun purnimantaMonth(jd: Double): Int
    fun isAdhikMaas(jd: Double): Boolean
    fun karana(jd: Double): Int
    /** [sunrise, sunset] next after [jd]; 0 where there is none. */
    fun sunTimes(jd: Double, latitude: Double, longitude: Double): DoubleArray
    fun sunLongitude(jd: Double): Double
}

/**
 * Which day each festival is kept on, at one place. The same as the iOS engine's FestivalCalendar.
 *
 * A festival is a tithi of a lunar month, kept on the day whose sunrise, midday, dusk or midnight
 * holds that tithi. The tithi is the same instant everywhere; the sunrise is not, so the day can
 * differ from one place to another, and a published panchang for New York does not always give
 * India's dates.
 *
 * The scan goes tithi by tithi, not day by day. Each tithi is met once, where it begins, with every
 * day it touches, and one of those days is chosen. A day-by-day scan asks each day "is this it?"
 * and loses the festival when every day says no: that is how India had no Rishi Panchami in 2027
 * and no Dhanteras in 2029. Here some day is always chosen.
 *
 * Days are counted from the first one asked for: day 0 is that one, day -1 the day before.
 */
internal class FestivalCalendar(
    private val sky: FestivalSky,
    private val place: FestivalPlace,
    private val ekadashis: EkadashiDating,
    startDate: Date,
    endDate: Date,
) {
    private class Sun(val rise: Double, val set: Double)
    private class Found(val order: Int, val festival: HinduFestival)

    /** Days are dated on the device's calendar and cut by the place's clock -- see [PlaceDay]. */
    private val first: Date = midnight(startDate)
    private val count: Int = index(endDate) + 1

    private val starts = HashMap<Int, Double>()
    private val suns = HashMap<Int, Sun>()
    private val tithis = HashMap<Int, Int>()
    private val found = mutableListOf<Found>()

    fun festivals(): List<HinduFestival> {
        // From a few days before: a tithi that begins on the last of a month is kept, if it is kept
        // in the next month, by a scan that saw it begin.
        for (day in -4 until count) addFestivalsOfTithis(day)
        for (day in 0 until count) {
            addWeekdayFestivals(day)
            addFixedFestivals(day)
        }
        if (count > 0) addSolarFestivals()
        return found.sortedWith(compareBy({ it.festival.date }, { it.order })).map { it.festival }
    }

    private fun add(festival: HinduFestival, order: Int, day: Int) {
        if (day in 0 until count) found.add(Found(order, festival))
    }

    // Days

    private fun midnight(date: Date): Date = Calendar.getInstance().apply {
        time = date
        set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
    }.time

    private fun date(day: Int): Date =
        Calendar.getInstance().apply { time = first; add(Calendar.DAY_OF_YEAR, day) }.time

    /** Rounded, since a day the clocks change on is an hour short or long. */
    private fun index(date: Date): Int = ((midnight(date).time - first.time) / 86_400_000.0).roundToInt()

    /** The day an instant falls on at the place. */
    private fun indexAt(jd: Double): Int =
        index(PlaceDay.day(Date(((jd - 2_440_587.5) * 86_400_000).toLong()), place.zone))

    /** Midnight at the place, as a Julian day. */
    private fun start(day: Int): Double =
        starts.getOrPut(day) { sky.julianDay(PlaceDay.midnight(date(day), place.zone)) }

    private fun sun(day: Int): Sun = suns.getOrPut(day) {
        val start = start(day)
        var times = sky.sunTimes(start, place.latitude, place.longitude)
        // Six o'clock where the sun does not rise that day, so that a scan still has a morning.
        val rises = times[0] > start && times[0] < start + 1.05
        val rise = if (rises) times[0] else start + 0.25
        // A northern midsummer's sunset can come after midnight, and the first one after midnight
        // is then yesterday's.
        if (rises && times[1] < rise) times = sky.sunTimes(rise, place.latitude, place.longitude)
        Sun(rise, if (times[1] > rise && times[1] < rise + 1) times[1] else rise + 0.5)
    }

    /** The tithi at sunrise. */
    private fun tithi(day: Int): Int = tithis.getOrPut(day) { sky.tithi(sun(day).rise) }

    // Tithis

    /** Every festival whose tithi begins between this day's sunrise and the next. */
    private fun addFestivalsOfTithis(day: Int) {
        val before = tithi(day)
        // One, usually; none before a vriddhi's second sunrise; two across a kshaya tithi.
        val begun = (tithi(day + 1) - before + 30) % 30
        if (begun !in 1..3) return
        for (step in 1..begun) {
            val tithi = (before - 1 + step) % 30 + 1
            val isEkadashi = tithi == 11 || tithi == 26
            val rules = RULES[tithi].orEmpty()
            if (rules.isEmpty() && !isEkadashi && tithi != 30) continue

            val within = instantIn(step, day)
            val month = sky.purnimantaMonth(within)
            val isAdhik = sky.isAdhikMaas(within)
            if (month !in 1..12) continue

            // The days the tithi touches: the one it begins on, and each whose sunrise holds it.
            val days = mutableListOf(day)
            while (days.size < 4 && tithi(day + days.size) == tithi) days.add(day + days.size)

            for ((order, rule) in rules) {
                if (rule.lunarMonth != month || !keeps(rule, isAdhik, within)) continue
                if (isEkadashi) {
                    addEkadashi(rule.name, rule, order, tithi, days)
                } else {
                    val kept = dayFor(rule, days)
                    add(HinduFestival(rule.name, date(kept), rule.emoji, rule.hasIcon, rule.regions), order, kept)
                }
            }
            // An Adhik month's two Ekadashis are kept too, under the names that belong to no month:
            // Padmini in the Shukla paksha, Parama in the Krishna. No rule in the table can reach
            // them, since every rule skips an Adhik month.
            if (isEkadashi && isAdhik) {
                val paksha = if (tithi == 26) Paksha.SHUKLA else Paksha.KRISHNA
                addEkadashi(PanchaangHelper.ekadashiName(month, paksha, isAdhik = true), null, 1000, tithi, days)
            }
            if (tithi == 30 && month == 12 && !isAdhik) addHoli(days)
        }
    }

    /**
     * An instant well inside the [step]th tithi to begin after this day's sunrise.
     *
     * Nine hours or so past its beginning, never near either end: months turn at the new and full
     * moons, which are the ends of a tithi, and read within minutes of one the month can come out
     * as its neighbour. Vat Savitri had no day in Auckland in 2026 for that reason, its Amavasya
     * read three-quarters of an hour before an Adhik month began. No tithi is shorter than nineteen hours.
     */
    private fun instantIn(step: Int, day: Int): Double {
        val before = tithi(day)
        var low = sun(day).rise
        var high = sun(day + 1).rise
        while (high - low > 15.0 / 1440.0) {
            val middle = (low + high) / 2
            if ((sky.tithi(middle) - before + 30) % 30 < step) low = middle else high = middle
        }
        return high + 0.4
    }

    /**
     * An Adhik month keeps no festivals but its own Ekadashis: they wait for the month proper. A
     * rule marked [FestivalRule.prefersAdhikMonth] is the reverse, kept in the Adhik month when
     * there is one, and so not again a lunation later.
     */
    private fun keeps(rule: FestivalRule, isAdhik: Boolean, jd: Double): Boolean =
        if (!rule.prefersAdhikMonth) !isAdhik else isAdhik || !sky.isAdhikMaas(jd - 29.530_588_853)

    // Which of a tithi's days

    /**
     * The day [rule] is kept on, of the days its tithi touches.
     *
     * When no day holds the tithi at the rule's own hour, it is the day whose sunrise holds it, and
     * for a tithi that reaches no sunrise either, the day it runs on.
     */
    private fun dayFor(rule: FestivalRule, days: List<Int>): Int {
        val tithi = rule.tithiNumber
        val udaya = if (days.size > 1) days[1] else days[0]
        return when (rule.observationTime) {
            ObservationTime.SUNRISE -> udaya
            ObservationTime.MIDNIGHT -> days.firstOrNull { sky.tithi(start(it + 1) - 1.0 / 1440.0) == tithi } ?: udaya
            ObservationTime.MADHYAHNA -> dayOfDaylight(2.0, tithi, days) ?: udaya
            ObservationTime.APARAHNA -> dayOfDaylight(3.0, tithi, days) ?: udaya
            ObservationTime.PRADOSH_KAAL -> longest(days) { minutesOf(tithi, sun(it).set, pradoshEnd(it)) } ?: udaya
        }
    }

    /**
     * The first day whose middle of the [part]th fifth of daylight (from 0) holds the tithi -- the
     * third fifth is Madhyahna, the fourth Aparahna -- or else the day that holds the most of it in
     * that fifth.
     */
    private fun dayOfDaylight(part: Double, tithi: Int, days: List<Int>): Int? {
        fun fifth(day: Int, parts: Double): Double =
            sun(day).let { it.rise + max(it.set - it.rise, 1.0 / 1440.0) * parts / 5.0 }
        return days.firstOrNull { sky.tithi(fifth(it, part + 0.5)) == tithi }
            ?: longest(days) { minutesOf(tithi, fifth(it, part), fifth(it, part + 1)) }
    }

    /** Pradosh Kaal runs from sunset for a fifth of the night. */
    private fun pradoshEnd(day: Int): Double =
        sun(day).set.let { it + max(sun(day + 1).rise - it, 1.0 / 1440.0) / 5.0 }

    /** The day with the most minutes, the earlier of two that tie. Null when none has any. */
    private inline fun longest(days: List<Int>, minutes: (Int) -> Int): Int? {
        var best: Int? = null
        var most = 0
        for (day in days) {
            val held = minutes(day)
            if (held > most) { best = day; most = held }
        }
        return best
    }

    /** Minutes of [tithi] between two instants a few hours apart. A tithi is far longer than that,
     *  so at most one boundary falls inside: read the ends, and bisect only if they differ. */
    private fun minutesOf(tithi: Int, start: Double, end: Double): Int {
        val atStart = sky.tithi(start)
        val atEnd = sky.tithi(end)
        if (atStart == atEnd) return if (atStart == tithi) ((end - start) * 1440).roundToInt() else 0
        if (atStart != tithi && atEnd != tithi) return 0
        var low = start
        var high = end
        while (high - low > 1.0 / 1440.0) {
            val middle = (low + high) / 2
            if (sky.tithi(middle) == atStart) low = middle else high = middle
        }
        val boundary = (low + high) / 2
        return max(0, ((if (atStart == tithi) boundary - start else end - boundary) * 1440).roundToInt())
    }

    // Ekadashi

    /** One festival where both traditions keep the same day, or one was asked for; two, each tagged,
     *  where they part -- see [EkadashiDay]. */
    private fun addEkadashi(name: String, rule: FestivalRule?, order: Int, tithi: Int, days: List<Int>) {
        val isKshaya = days.size == 1
        val from = if (isKshaya) days[0] else days[1]
        val kept = if (isKshaya) EkadashiDay.kshayaDays(ekadashis) else EkadashiDay.days(
            tithi, ekadashis,
            sunriseTithi = { tithi(from + it) },
            arunodayaTithi = { sky.tithi(sun(from + it).rise - ARUNODAYA) },
        )
        for ((offset, tradition) in kept) {
            val day = from + offset
            add(HinduFestival(name, date(day), rule?.emoji ?: "🛕", rule?.hasIcon ?: false,
                              rule?.regions ?: FestivalRegion.ALL, tradition), order, day)
        }
    }

    // Holika Dahan and Holi

    /**
     * Holika Dahan is lit in Pradosh Kaal while Phalguna Purnima runs, but not in Bhadra. If Bhadra
     * ends before midnight the fire is lit later that night. If it runs past midnight the fire waits
     * for the next evening -- provided Purnima lasts three and a half of the next day's four
     * quarters. If it does not, the first night keeps it, Bhadra or no Bhadra. Holi is the day
     * after, whichever that is.
     *
     * The second condition is why 2026 and 2027 differ in India. Bhadra runs past midnight in both;
     * Purnima ends at 17:07 the next day in 2026, late enough to wait for, and at 16:14 in 2027,
     * which is not. Mumbai's longer day tips even 2026 the other way, as published.
     */
    private fun addHoli(purnima: List<Int>) {
        val evening = purnima.firstOrNull { sky.tithi(sun(it).set + (pradoshEnd(it) - sun(it).set) / 2) == 30 }
            ?: longest(purnima) { minutesOf(30, sun(it).set, pradoshEnd(it)) }
            ?: if (purnima.size > 1) purnima[1] else purnima[0]
        val next = sun(evening + 1)
        val waits = bhadraRunsPastMidnight(evening) && sky.tithi(next.rise + (next.set - next.rise) * 3.5 / 4) == 30
        val dahan = if (waits) evening + 1 else evening
        add(HinduFestival("Holika Dahan", date(dahan), "🔥", false), 3000, dahan)
        add(HinduFestival("Holi", date(dahan + 1), "holi", true), 3001, dahan + 1)
    }

    /** Whether a Bhadra touching this evening's Pradosh Kaal is still running at midnight. */
    private fun bhadraRunsPastMidnight(day: Int): Boolean {
        val step = 15.0 / 1440.0
        val midnight = start(day + 1)
        val end = pradoshEnd(day)
        var time = sun(day).set
        while (time <= end && !isBhadra(time)) time += step
        if (time > end) return false
        while (isBhadra(time)) {
            if (time >= midnight) return true
            time += step
        }
        return time >= midnight
    }

    private fun isBhadra(jd: Double): Boolean = PanchaangHelper.isVishti(sky.karana(jd))

    // Weekdays and fixed dates

    /** Varalakshmi Vratam is the last Friday up to Shravana Purnima, the full moon itself included.
     *  Two Fridays can fall in the rule's tithis, and it is the later one. */
    private fun addWeekdayFestivals(day: Int) {
        for ((order, rule) in WEEKDAY_RULES) {
            val weekday = Calendar.getInstance().apply { time = date(day) }.get(Calendar.DAY_OF_WEEK)
            if (weekday != rule.weekday || !matches(rule, day) || matches(rule, day + 7)) continue
            add(HinduFestival(rule.name, date(day), rule.emoji, rule.hasIcon, rule.regions), order, day)
        }
    }

    private fun matches(rule: FestivalRule, day: Int): Boolean = rule.matches(tithi(day)) &&
        sky.purnimantaMonth(sun(day).rise) == rule.lunarMonth && !sky.isAdhikMaas(sun(day).rise)

    private fun addFixedFestivals(day: Int) {
        val date = date(day)
        val calendar = Calendar.getInstance().apply { time = date }
        for (rule in allStaticFestivalRules) {
            if (rule.month == calendar.get(Calendar.MONTH) + 1 && rule.day == calendar.get(Calendar.DAY_OF_MONTH)) {
                add(HinduFestival(rule.name, date, rule.emoji, rule.hasIcon), 2000, day)
            }
        }
    }

    // The sun's own festivals

    /** Festivals no tithi can express: the solar ingresses, under two conventions, and one Gregorian
     *  computus. */
    private fun addSolarFestivals() {
        fun keep(name: String, day: Int, emoji: String, regions: Int = FestivalRegion.ALL) =
            add(HinduFestival(name, date(day), emoji, false, regions), 4000, day)
        fun year(date: Date) = Calendar.getInstance().apply { time = date }.get(Calendar.YEAR)

        for (year in year(first)..year(date(count - 1))) {
            val makarSankranti = dayDeferringPastSunset(solarIngress(year, Calendar.JANUARY, 10, 270.0))
            keep("Makar Sankranti", makarSankranti, "🌾")
            // Lohri is the last night of Poh, the eve of Maghi, so it follows the Sankranti rather
            // than sitting on a fixed 13 January. The static date is wrong in the two-in-five years
            // the Sankranti falls on the 15th. Taken from the observed Sankranti, not the ingress
            // day, which is what settles 2023: the ingress was on the 14th at 20:45 IST, after
            // sunset, so Maghi moved to the 15th and Lohri with it.
            keep("Lohri", makarSankranti - 1, "🔥")
            // The Telugu Sankranti is three days, its outer two the middle one's eve and morrow.
            keep("Bhogi", makarSankranti - 1, "🔥", FestivalRegion.TELUGU)
            keep("Kanuma", makarSankranti + 1, "🐄", FestivalRegion.TELUGU)
            // Karka opens Dakshinayana, and Tula the second half of the ritual year.
            keep("Karka Sankranti", hinduDay(solarIngress(year, Calendar.JULY, 12, 90.0)), "🌧️")
            keep("Tula Sankranti", hinduDay(solarIngress(year, Calendar.OCTOBER, 13, 180.0)), "🍂")
            keep("Vishwakarma Puja", dayDeferringPastSunset(solarIngress(year, Calendar.SEPTEMBER, 12, 150.0)), "🛠️")
            val mesha = hinduDay(solarIngress(year, Calendar.APRIL, 8, 0.0))
            keep("Baisakhi", mesha, "🌾")
            keep("Solar New Year", mesha, "☀️")
            keep("Good Friday", index(goodFriday(year)), "✝️")
        }
    }

    /** The instant the Sun reaches [longitude] sidereally, bisected inside a ten-day window opening
     *  on [month]/[day], across which the longitude rises monotonically. */
    private fun solarIngress(year: Int, month: Int, day: Int, longitude: Double): Double {
        var low = sky.julianDay(Calendar.getInstance().apply { clear(); set(year, month, day) }.time)
        var high = sky.julianDay(Calendar.getInstance().apply { clear(); set(year, month, day + 10) }.time)
        while (high - low > 1.0 / 86_400.0) {
            val middle = (low + high) / 2.0
            // Wrapped, or for Mesha, whose longitude is 0, the Sun at 359 would read as past it.
            var delta = sky.sunLongitude(middle) - longitude
            if (delta < -180.0) delta += 360.0
            if (delta > 180.0) delta -= 360.0
            if (delta < 0.0) low = middle else high = middle
        }
        return (low + high) / 2.0
    }

    /**
     * Makar Sankranti and Vishwakarma Puja: the ingress day, or the next when the Sankranti
     * itself falls after sunset, its punya kaal needing daylight.
     *
     * Reproduces Makar Sankranti 2024 15 Jan, 2025 14, 2026 14, 2027 15, 2028 15, 2029 14,
     * 2030 14, 2031 15, and Vishwakarma Puja on 17 September through 2023-2027.
     */
    private fun dayDeferringPastSunset(ingress: Double): Int =
        indexAt(ingress).let { if (ingress > sun(it).set) it + 1 else it }

    /**
     * Baisakhi and the solar new year: the *Hindu* day holding the ingress, which runs sunrise
     * to sunrise rather than midnight to midnight.
     *
     * Deliberately not the rule above. Mesha Sankranti fell at 03:21 on 14 Apr 2025 and
     * Baisakhi was kept on the 13th, because 03:21 still belongs to the day that began at the
     * 13th's sunrise. Reproduces 2023 14 Apr, 2024 13 Apr, 2025 13 Apr, where deferring past
     * sunset instead would miss both 2024 and 2025.
     */
    private fun hinduDay(ingress: Double): Int =
        indexAt(ingress).let { if (ingress < sun(it).rise) it - 1 else it }

    /**
     * Good Friday — the Friday before Easter, by the Gregorian computus.
     *
     * Neither solar nor lunar in this calendar's sense: Easter is the first Sunday after the
     * ecclesiastical full moon on or after 21 March, computed from tables rather than from an
     * ephemeris, so it cannot come from a tithi rule. Gives 2023 7 Apr, 2024 29 Mar,
     * 2025 18 Apr, 2026 3 Apr, 2027 26 Mar.
     */
    private fun goodFriday(year: Int): Date {
        val a = year % 19
        val b = year / 100
        val c = year % 100
        val d = b / 4
        val e = b % 4
        val f = (b + 8) / 25
        val g = (b - f + 1) / 3
        val h = (19 * a + b - d - g + 15) % 30
        val i = c / 4
        val k = c % 4
        val l = (32 + 2 * e + 2 * i - h - k) % 7
        val m = (a + 11 * h + 22 * l) / 451
        val month = (h + l - 7 * m + 114) / 31        // 3 = March, 4 = April
        val day = ((h + l - 7 * m + 114) % 31) + 1
        return Calendar.getInstance().apply {
            clear()
            set(year, month - 1, day)
            add(Calendar.DAY_OF_YEAR, -2)             // Easter Sunday -> Good Friday
        }.time
    }

    private companion object {
        /** Four ghatis before sunrise, as a fraction of a day. */
        const val ARUNODAYA = 96.0 / 1440.0

        /** The rules by tithi, each with its place in the table, which orders a day's festivals. */
        val RULES: Map<Int, List<Pair<Int, FestivalRule>>> = allFestivalRules
            .mapIndexed { order, rule -> order to rule }
            .filter { it.second.tithiUpperBound == null }
            .groupBy { it.second.tithiNumber }

        val WEEKDAY_RULES = allFestivalRules
            .mapIndexed { order, rule -> order to rule }
            .filter { it.second.tithiUpperBound != null }
    }
}
