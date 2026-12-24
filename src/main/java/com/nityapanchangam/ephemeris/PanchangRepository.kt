package com.nityapanchangam.ephemeris

import android.content.Context
import com.nityapanchangam.ephemeris.models.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.*
import kotlin.math.max
import kotlin.math.roundToInt
import com.nityapanchangam.ephemeris.PanchaangHelper.localized
import com.nityapanchangam.ephemeris.PanchaangHelper.localizedFormat

/**
 * Panchang computations backed by the Swiss Ephemeris C library.
 *
 * Thread-safety: Swiss Ephemeris keeps ALL of its state — open ephemeris file handles,
 * segment caches, the sidereal/ayanamsha mode — in one process-global struct (`swed`) that
 * is not reentrant. Because the heavy work here runs on [Dispatchers.Default], which is a
 * *multi-threaded* pool, two concurrent calls (say several calendar months loading at once
 * while the user flings the month pager) would otherwise race on that shared state: one call
 * can free a segment buffer another is mid-read of, yielding wrong values, empty results, or
 * a native crash inside `get_new_segment`.
 *
 * Every entry point therefore funnels through [ephemerisMutex], which is deliberately
 * `companion`-scoped rather than per-instance: giving each repository its own lock would not
 * help, since the state being guarded is global to the process, and apps routinely build a
 * repository per screen/worker. This mirrors the iOS package, which serializes on a single
 * shared queue for exactly the same reason.
 *
 * None of the public methods call one another, so the non-reentrant mutex cannot self-deadlock.
 */

class PanchangRepository internal constructor(
    private val context: Context,
    private val wrapper: SwissEphWrapper,
    /** The zone the day of a latitude and longitude is cut in -- see [PlaceDay]. Read at each
     *  calculation, not kept: the place can change while a repository lives. */
    private val placeZone: () -> TimeZone
) {

    /** Keeps to the device's clock: a caller with a place of its own must not have its days cut
     *  by another's. */
    constructor(context: Context, wrapper: SwissEphWrapper) :
        this(context, wrapper, { TimeZone.getDefault() })

    companion object {
        /** For the place the app has set in [PlaceDay.zone], whose clock need not be the device's. */
        fun atPlace(context: Context, wrapper: SwissEphWrapper): PanchangRepository =
            PanchangRepository(context, wrapper) { PlaceDay.zone() }

        private val ephemerisMutex = Mutex()
    }

    /**
     * Runs [block] on the computation dispatcher with exclusive access to the ephemeris.
     * The lock is taken before dispatching so callers waiting their turn simply suspend
     * rather than occupying a pool thread.
     */
    private suspend fun <T> ephemerisCall(block: suspend () -> T): T =
        ephemerisMutex.withLock { withContext(Dispatchers.Default) { block() } }

    suspend fun fetchPanchang(date: Date, latitude: Double, longitude: Double): PanchangDay = ephemerisCall {
        val zone = placeZone()
        val dayStart = PlaceDay.midnight(date, zone)
        val jdDayStart = dateToJD(dayStart)

        // Sunrise must be computed first
        val sunData = wrapper.calculateSunriseSunset(jdDayStart, latitude, longitude)
        val sunriseJD = sunData["sunriseJD"] ?: 0.0
        val sunsetJD = sunData["sunsetJD"] ?: 0.0
        val moonriseJD = sunData["moonriseJD"] ?: 0.0
        val moonsetJD = sunData["moonsetJD"] ?: 0.0

        val moonrise = if (moonriseJD > 2400000) jdToDate(moonriseJD) else null
        val moonset = if (moonsetJD > 2400000) jdToDate(moonsetJD) else null

        val refJD = if (sunriseJD > 2400000) sunriseJD else jdDayStart
        val raw = wrapper.calculateTithiForJulianDay(refJD)

        val tithiEndJD = raw["tithiEndJD"] ?: 0.0
        val tithiNum = (raw["tithiNumber"] ?: 1.0).toInt()
        val nakshatraNum = (raw["nakshatraNumber"] ?: 1.0).toInt()
        val yogaNum = (raw["yogaNumber"] ?: 1.0).toInt()
        val karanaNum = (raw["karanaNumber"] ?: 1.0).toInt()

        val tithiEnd = jdToDate(tithiEndJD)
        val nakshatraEnd = jdToDate(wrapper.calculateNakshatraEndTimeForJulianDay(refJD))
        val yogaEnd = jdToDate(wrapper.calculateYogaEndTimeForJulianDay(refJD))

        val rashiNum = wrapper.calculateMoonRashiForJulianDay(refJD)
        val moonRashi = "${PanchaangHelper.getRashiSymbol(rashiNum)} ${PanchaangHelper.getMoonRashiName(context, rashiNum)}"

        val isAdhik = wrapper.calculateIsPurnimantaAdhikMaasForJulianDay(refJD)
        val monthNum = wrapper.calculatePurnimantaMonthForJulianDay(refJD)
        val monthName = PanchaangHelper.getLunarMonthName(context, monthNum, isAdhik)

        // Amanta -- a display-only parallel to the Purnimanta name above. Everything that
        // matches on a month (festivals, Ekadashi, Samvat, Ritu) keeps using monthNum, so
        // which of the two the user reads cannot move a date.
        val amantaIsAdhik = wrapper.calculateIsAdhikMaasForJulianDay(refJD)
        val amantaMonthName = PanchaangHelper.getLunarMonthName(
            context, wrapper.calculateAmantaMonthForJulianDay(refJD), amantaIsAdhik
        )

        val weekday = PlaceDay.calendar(zone, dayStart).get(Calendar.DAY_OF_WEEK)
        val mData = wrapper.calculateMuhurats(sunriseJD, sunsetJD, weekday)

        fun jdTime(key: String): Date = jdToDate(mData[key] ?: 0.0)

        // Abhijit is not kept on a Wednesday, when Drik Panchang lists none: the midday muhurta
        // is held to turn malefic on that weekday. Left out, so every caller that looks it up
        // by id finds no Abhijit that day. Amrit Kaal ("2") and Varjyam ("9") come from the
        // nakshatra, further down, once the next sunrise is known.
        val baseMuhurats = listOfNotNull(
            Muhurat("1", context.localized("muhurat_brahma", "Brahma Muhurat"), jdTime("brahmaStart"), jdTime("brahmaEnd"), MuhuratType.AUSPICIOUS),
            if (weekday == Calendar.WEDNESDAY) null
            else Muhurat("3", context.localized("muhurat_abhijit", "Abhijit Muhurat"), jdTime("abhijitStart"), jdTime("abhijitEnd"), MuhuratType.AUSPICIOUS),
            Muhurat("4", context.localized("muhurat_vijaya", "Vijaya Muhurat"), jdTime("vijayaStart"), jdTime("vijayaEnd"), MuhuratType.AUSPICIOUS),
            Muhurat("5", context.localized("muhurat_godhuli", "Godhuli Muhurat"), jdTime("godhuliStart"), jdTime("godhuliEnd"), MuhuratType.NEUTRAL),
            Muhurat("6", context.localized("muhurat_rahu", "Rahu Kaal"), jdTime("rahuStart"), jdTime("rahuEnd"), MuhuratType.INAUSPICIOUS),
            Muhurat("7", context.localized("muhurat_yamaganda", "Yamaganda"), jdTime("yamaStart"), jdTime("yamaEnd"), MuhuratType.INAUSPICIOUS),
            Muhurat("8", context.localized("muhurat_gulik", "Gulik Kaal"), jdTime("gulikStart"), jdTime("gulikEnd"), MuhuratType.NEUTRAL)
        )

        val rawPlanets = wrapper.calculatePlanetPositionsForJulianDay(refJD)
        val planetPositions = PanchaangHelper.buildPlanetPositions(context, rawPlanets)

        // Uranus, Neptune and Pluto, kept apart from the nine. Three more ephemeris calls on a
        // path that already makes dozens.
        val rawOuter = wrapper.calculateOuterPlanetPositionsForJulianDay(refJD)
        val outerPlanetPositions = PanchaangHelper.buildPlanetPositions(context, rawOuter)

        val sunRashiNum = planetPositions.find { it.id == 0 }?.rashiNumber ?: 1
        val isUttarayana = sunRashiNum <= 3 || sunRashiNum >= 10
        val vedaAyana = if (isUttarayana) context.localized("ayana_uttarayana", "Uttarayana") else context.localized("ayana_dakshinayana", "Dakshinayana")

        val raviYoga = listOf(
            listOf(3, 12, 21), // Sun
            listOf(4, 13, 22), // Mon
            listOf(5, 14, 23), // Tue
            listOf(9, 18, 27), // Wed
            listOf(7, 16, 25), // Thu
            listOf(2, 11, 20), // Fri
            listOf(8, 17, 26)  // Sat
        )[weekday - 1].contains(nakshatraNum)

        val chaughariyaNames = listOf(
            context.localized("chaugh_udveg", "Udveg"),
            context.localized("chaugh_char", "Char"),
            context.localized("chaugh_labh", "Labh"),
            context.localized("chaugh_amrit", "Amrit"),
            context.localized("chaugh_kaal", "Kaal"),
            context.localized("chaugh_shubh", "Shubh"),
            context.localized("chaugh_rog", "Rog")
        )
        val chaughariyaTypes = listOf(MuhuratType.INAUSPICIOUS, MuhuratType.NEUTRAL, MuhuratType.AUSPICIOUS, MuhuratType.AUSPICIOUS, MuhuratType.INAUSPICIOUS, MuhuratType.AUSPICIOUS, MuhuratType.INAUSPICIOUS)

        val dayIdx = listOf(0, 3, 6, 2, 5, 1, 4)[weekday - 1]
        val daySegLen = (sunsetJD - sunriseJD) / 8.0
        val chaughariya = (0 until 8).map { i ->
            val nameIdx = (dayIdx + i) % 7
            Muhurat("$i", chaughariyaNames[nameIdx], jdToDate(sunriseJD + i * daySegLen), jdToDate(sunriseJD + (i + 1) * daySegLen), chaughariyaTypes[nameIdx])
        }

        val nextDayStart = PlaceDay.hours(date, zone).end
        val nextSunriseJD = sunriseJDOf(dateToJD(nextDayStart), latitude, longitude) ?: (sunriseJD + 1.0)

        // Pradosh Vrat. Reuses nextSunriseJD above to close tonight's window; the two
        // neighbouring days are only fetched when tonight actually holds some Trayodashi,
        // which is a handful of days a month rather than every call to this hot path.
        val ownPradoshOverlap = trayodashiMinutesInPradosh(sunsetJD, nextSunriseJD)
        val isPradoshVratDay = ownPradoshOverlap > 0 && isPradoshDay(
            own = ownPradoshOverlap,
            previous = pradoshOverlapOn(jdDayStart - 1.0, latitude, longitude),
            next = pradoshOverlapOn(jdDayStart + 1.0, latitude, longitude)
        )

        // Amrit Kaal and Varjyam, from the nakshatras this day touches: none, one or two of
        // each, some after midnight.
        val muhurats = (baseMuhurats + nakshatraWindows(sunriseJD, nextSunriseJD)).sortedBy { it.startTime }

        val nightSegLen = max(nextSunriseJD - sunsetJD, 1.0 / 1440.0) / 8.0
        val nightOrder = nightChaughariyaOrder(weekday)
        val nightChaughariya = (0 until 8).map { i ->
            val nameIdx = nightOrder[i]
            Muhurat("$i", chaughariyaNames[nameIdx], jdToDate(sunsetJD + i * nightSegLen), jdToDate(sunsetJD + (i + 1) * nightSegLen), chaughariyaTypes[nameIdx])
        }

        val horas = computeHoras(sunriseJD, sunsetJD, nextSunriseJD, weekday)
        val lagnas = computeLagnas(sunriseJD, sunsetJD, nextSunriseJD, latitude, longitude)

        // The day's limbs as periods, so a caller can show what is running now beside the
        // Udaya reading that names the day.
        val nakshatraPeriods = limbPeriods(sunriseJD, nextSunriseJD,
            valueAt = { wrapper.calculateNakshatraForJulianDay(it) },
            endFrom = { wrapper.calculateNakshatraEndTimeForJulianDay(it) },
            name = { PanchaangHelper.getNakshatraName(context, it) })
        val yogaPeriods = limbPeriods(sunriseJD, nextSunriseJD,
            valueAt = { wrapper.calculateYogaForJulianDay(it) },
            endFrom = { wrapper.calculateYogaEndTimeForJulianDay(it) },
            name = { PanchaangHelper.getYogaName(context, it) })
        val karanaPeriods = limbPeriods(sunriseJD, nextSunriseJD,
            valueAt = { wrapper.calculateKaranaForJulianDay(it) },
            endFrom = { wrapper.calculateKaranaEndTimeForJulianDay(it) },
            name = { PanchaangHelper.getKaranaName(context, it) })
        // The Moon's sign. Named with its symbol so it matches moonRashi, which is what every
        // caller already knows how to draw.
        val rashiPeriods = limbPeriods(sunriseJD, nextSunriseJD,
            valueAt = { wrapper.calculateMoonRashiForJulianDay(it) },
            endFrom = { wrapper.calculateMoonRashiEndTimeForJulianDay(it) },
            name = { "${PanchaangHelper.getRashiSymbol(it)} ${PanchaangHelper.getMoonRashiName(context, it)}" })

        PanchangDay(
            date = PlaceDay.anchor(date, zone),
            lunarMonth = monthName,
            amantaMonth = amantaMonthName,
            isPradoshVrat = isPradoshVratDay,
            lunarMonthNumber = monthNum,
            isAdhikMaas = isAdhik,
            sunrise = jdToDate(sunriseJD),
            sunset = jdToDate(sunsetJD),
            // Computed well above for the Pradosh window and the night segments;
            // it simply never left this function before.
            nextSunrise = jdToDate(nextSunriseJD),
            moonrise = moonrise,
            moonset = moonset,
            tithi = Tithi(PanchaangHelper.getTithiName(context, tithiNum), tithiEnd, if (tithiNum <= 15) Paksha.KRISHNA else Paksha.SHUKLA),
            tithiNumber = tithiNum,
            nakshatra = Nakshatra(PanchaangHelper.getNakshatraName(context, nakshatraNum), nakshatraEnd),
            nakshatraNumber = nakshatraNum,
            yoga = MinorLimb(PanchaangHelper.getYogaName(context, yogaNum), yogaEnd),
            // The Udaya karana's end, which had no value to give before the day's karanas were
            // walked. The same period by construction: both start at sunrise.
            karana = MinorLimb(PanchaangHelper.getKaranaName(context, karanaNum), karanaPeriods.firstOrNull()?.endTime),
            vara = PanchaangHelper.getVaraName(context, date),
            moonRashi = moonRashi,
            moonRashiNumber = rashiNum,
            muhurats = muhurats,
            chaughariya = chaughariya,
            nightChaughariya = nightChaughariya,
            planetPositions = planetPositions,
            vedaAyana = vedaAyana,
            isUttarayana = isUttarayana,
            raviYoga = raviYoga,
            horas = horas,
            lagnas = lagnas,
            bhadraKaal = computeBhadraKaal(sunriseJD, nextSunriseJD),
            panchakKaal = computePanchakKaal(sunriseJD, nextSunriseJD),
            gandaMoolaKaal = computeGandaMoolaKaal(sunriseJD, nextSunriseJD),
            nakshatras = nakshatraPeriods,
            yogas = yogaPeriods,
            karanas = karanaPeriods,
            rashis = rashiPeriods,
            outerPlanets = outerPlanetPositions
        )
    }

    /**
     * Amrit Kaal and Varjyam for the panchang day: every one that begins between this sunrise
     * and the next, as Drik Panchang lists them. One that began before sunrise belongs to the
     * day before. The nakshatra running at sunrise is taken from its true start, since its
     * windows sit at fractions of the whole nakshatra. The same as the iOS engine.
     */
    private fun nakshatraWindows(sunriseJD: Double, nextSunriseJD: Double): List<Muhurat> {
        val out = mutableListOf<Muhurat>()
        var startJD = wrapper.calculateNakshatraStartTimeForJulianDay(sunriseJD)
        var insideJD = sunriseJD
        // Up to three nakshatras can touch one day; bounded so a search that fails to advance
        // cannot spin.
        repeat(4) {
            if (startJD >= nextSunriseJD) return out
            val number = wrapper.calculateNakshatraForJulianDay(insideJD)
            val endJD = wrapper.calculateNakshatraEndTimeForJulianDay(insideJD)
            if (endJD <= startJD) return out
            fun add(id: String, name: String, type: MuhuratType, windows: List<Pair<Double, Double>>) {
                windows.filter { it.first >= sunriseJD && it.first < nextSunriseJD }.forEach {
                    out += Muhurat(id, name, jdToDate(it.first), jdToDate(it.second), type)
                }
            }
            add("2", context.localized("muhurat_amrit", "Amrit Kaal"), MuhuratType.AUSPICIOUS,
                NakshatraWindows.amrit(number, startJD, endJD))
            add("9", context.localized("muhurat_varjyam", "Varjyam"), MuhuratType.INAUSPICIOUS,
                NakshatraWindows.varjyam(number, startJD, endJD))
            startJD = endJD
            insideJD = endJD + 1.0 / 1440.0
        }
        return out
    }

    /**
     * Scans the calendar day (sunrise to next sunrise) for a Vishti (Bhadra) karana window —
     * the classically inauspicious half-tithi period most people meet through the "don't tie a
     * Rakhi during Bhadra" rule.
     *
     * A karana already under way at sunrise is walked backward to its true start rather than
     * clipped to sunrise: a warning needs an accurate start time to be useful, not just "some
     * time before now". The window is reported whole, never trimmed to the panchang day that
     * found it.
     */
    /**
     * The Ganda Moola window touching this panchang day, if any.
     *
     * The same treatment Panchak gets, for the same reason: this is the Moon in one of six
     * nakshatras, which is a period, and reading the nakshatra AT SUNRISE says nothing on a day
     * where one of them begins in the evening. Jyeshtha begins at 19:53 on 17 September 2026 and
     * the row was silent all evening.
     *
     * Consecutive Ganda Moola nakshatras are merged into one window. Three pairs are adjacent —
     * Ashlesha into Magha, Jyeshtha into Mula, and Revati into Ashwini across the wrap — and a
     * reader in the middle of that stretch is under one continuous caution, not two that happen
     * to touch. Never more than two in a row, because no third Ganda Moola nakshatra follows any
     * pair.
     */
    private fun computeGandaMoolaKaal(sunriseJD: Double, nextSunriseJD: Double): Muhurat? {
        fun isGandaMoola(jd: Double) =
            PanchaangHelper.isGandaMoola(wrapper.calculateNakshatraForJulianDay(jd))

        val insideJD: Double
        if (isGandaMoola(sunriseJD)) {
            insideJD = sunriseJD
        } else {
            // Up to two more nakshatras can begin before the next sunrise.
            var probeJD = wrapper.calculateNakshatraEndTimeForJulianDay(sunriseJD)
            var found: Double? = null
            repeat(2) {
                if (found == null && probeJD < nextSunriseJD) {
                    if (isGandaMoola(probeJD)) {
                        found = probeJD
                    } else {
                        probeJD = wrapper.calculateNakshatraEndTimeForJulianDay(probeJD)
                    }
                }
            }
            insideJD = found ?: return null
        }

        var startJD = wrapper.calculateNakshatraStartTimeForJulianDay(insideJD)
        if (isGandaMoola(startJD - 0.001)) {
            startJD = wrapper.calculateNakshatraStartTimeForJulianDay(startJD - 0.001)
        }
        var endJD = wrapper.calculateNakshatraEndTimeForJulianDay(insideJD)
        if (isGandaMoola(endJD + 0.001)) {
            endJD = wrapper.calculateNakshatraEndTimeForJulianDay(endJD + 0.001)
        }

        return Muhurat(
            id = "ganda_moola",
            name = context.localized("ganda_moola", "Ganda Moola"),
            startTime = jdToDate(startJD),
            endTime = jdToDate(endJD),
            type = MuhuratType.INAUSPICIOUS
        )
    }

    /**
     * The Panchak window touching this panchang day, if any.
     *
     * A period, not a day flag, for the reason the Bhadra window is one: Panchak is the Moon's
     * passage through Kumbha and Meena, and it begins when the Moon crosses 300 degrees — 21:57
     * on 23 September 2026, long after that day's sunrise. Asking "which sign is the Moon in at
     * sunrise" answers no on the 23rd and leaves the advisory silent through an evening that is
     * already Panchak, while the Quick Lookup card, which reasons about the period, says the
     * 23rd. The two disagreed on screen.
     *
     * Reported whole — the Moon's entry into Kumbha to its exit from Meena, about four and a
     * half days — so every day it touches shows the same start and end rather than its own
     * slice of it.
     */
    private fun computePanchakKaal(sunriseJD: Double, nextSunriseJD: Double): Muhurat? {
        fun isPanchak(jd: Double) =
            PanchaangHelper.isPanchak(wrapper.calculateMoonRashiForJulianDay(jd))

        // Either the day opens inside Panchak, or the Moon enters Kumbha before the next
        // sunrise. Those are the only two ways it can touch this day: the Moon takes over two
        // days to cross one sign, so it cannot enter and leave within a single day.
        val insideJD: Double
        if (isPanchak(sunriseJD)) {
            insideJD = sunriseJD
        } else {
            val nextSignJD = wrapper.calculateMoonRashiEndTimeForJulianDay(sunriseJD)
            if (nextSignJD >= nextSunriseJD || !isPanchak(nextSignJD)) return null
            insideJD = nextSignJD
        }

        // Back to the entry into Kumbha, then forward to the exit from Meena. At most two hops
        // each way, since the window is exactly two signs.
        var startJD = wrapper.calculateMoonRashiStartTimeForJulianDay(insideJD)
        if (isPanchak(startJD - 0.001)) {
            startJD = wrapper.calculateMoonRashiStartTimeForJulianDay(startJD - 0.001)
        }
        var endJD = wrapper.calculateMoonRashiEndTimeForJulianDay(insideJD)
        if (isPanchak(endJD + 0.001)) {
            endJD = wrapper.calculateMoonRashiEndTimeForJulianDay(endJD + 0.001)
        }

        return Muhurat(
            id = "panchak",
            name = context.localized("panchak", "Panchak"),
            startTime = jdToDate(startJD),
            endTime = jdToDate(endJD),
            type = MuhuratType.INAUSPICIOUS
        )
    }

    private fun computeBhadraKaal(sunriseJD: Double, nextSunriseJD: Double): Muhurat? {
        var searchJD = sunriseJD

        while (searchJD < nextSunriseJD) {
            val karanaNum = wrapper.calculateKaranaForJulianDay(searchJD)
            val endJD = wrapper.calculateKaranaEndTimeForJulianDay(searchJD)
            // Vishti sits at index 6 of the 7-karana movable cycle (numbers 2-57). The four
            // fixed karanas (1 and 58-60) can never match, which the range check enforces.
            val isVishti = karanaNum in 2..57 && (karanaNum - 2) % 7 == 6

            if (isVishti) {
                // The true boundary, by the same bisection the end uses. The old
                // fifteen-minute backward walk stopped on a grid anchored to the sunrise the
                // scan began at, so consecutive days reported starts thirteen minutes apart
                // for one Bhadra.
                val startJD = wrapper.calculateKaranaStartTimeForJulianDay(searchJD)
                return Muhurat(
                    id = "bhadra",
                    name = context.localized("bhadra_kaal", "Bhadra Kaal"),
                    startTime = jdToDate(startJD),
                    // The karana's own end, never the next sunrise. Clipping it announced a
                    // Bhadra running to 15:27 as ending at 06:09 on the previous day's card —
                    // telling a reader the period they must not begin anything in is over when
                    // it has nine hours left.
                    endTime = jdToDate(endJD),
                    type = MuhuratType.INAUSPICIOUS
                )
            }
            searchJD = endJD
        }
        return null
    }

    suspend fun fetchMonthTithis(
        year: Int,
        month: Int,
        latitude: Double,
        longitude: Double
    ): Map<Int, MonthDayTithis> = ephemerisCall {
        // The month is asked for by number, so the whole of it can be read on the place's clock.
        val calendar = Calendar.getInstance(placeZone())
        calendar.set(year, month - 1, 1, 0, 0, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        val daysInMonth = calendar.getActualMaximum(Calendar.DAY_OF_MONTH)

        // Sunrise and sunset gathered once for the whole span this scan needs: the day before
        // the month, every day of it, and two after. Both the Pradosh overlap and the kshaya
        // check read the FOLLOWING day, and the month's first and last days are judged against
        // neighbours outside it.
        //
        // Indexed 1..daysInMonth for the month itself, so index 0 is the day before and
        // daysInMonth+1/+2 the days after. The overlap pass used to re-derive these per day
        // through pradoshOverlapOn, which fetched sunrise and sunset twice more for every day
        // the arrays already held -- about 98 ephemeris calls a month where 34 suffice, on a
        // scan the calendar reruns on every month change.
        val span = daysInMonth + 3
        val sunrises = DoubleArray(span)
        val sunsets = DoubleArray(span)
        for (i in 0 until span) {
            val c = (calendar.clone() as Calendar).apply { add(Calendar.DAY_OF_MONTH, i - 1) }
            val jd = dateToJD(c.time)
            val sun = wrapper.calculateSunTimes(jd, latitude, longitude)
            // Sunrise legitimately does not exist on some polar days; fall back to the day
            // itself so the scan still yields a row rather than dropping the date.
            sunrises[i] = sun[0].takeIf { it > 2_400_000 } ?: jd
            sunsets[i] = sun[1].takeIf { it > 2_400_000 } ?: (jd + 0.5)
        }

        // Overlap for every day plus the two the month's edges compare against, read straight
        // off the arrays above rather than fetched again.
        val overlap = IntArray(daysInMonth + 3)
        for (i in 0..daysInMonth + 1) {
            overlap[i + 1] = trayodashiMinutesInPradosh(sunsets[i], sunrises[i + 1])
        }

        val results = mutableMapOf<Int, MonthDayTithis>()
        for (day in 1..daysInMonth) {
            val tithi = wrapper.calculateTithiNumberForJulianDay(sunrises[day])
            // Tithis skipped between this sunrise and the next belong to this day, which held
            // them. Only a gap of one or two is a real kshaya; anything wider is a vriddhi
            // artefact -- the same bound the festival fallback uses. Where two are lost at
            // once, the one the calendar can actually draw wins.
            val nextTithi = wrapper.calculateTithiNumberForJulianDay(sunrises[day + 1])
            val gap = (((nextTithi - tithi - 1) % 30) + 30) % 30
            val skipped = if (gap in 1..2) (1..gap).map { ((tithi - 1 + it) % 30) + 1 } else emptyList()

            // Only the days a Krishna Chaturthi could touch pay for a moonrise.
            val dayStartJD = dateToJD((calendar.clone() as Calendar)
                .apply { add(Calendar.DAY_OF_MONTH, day - 1) }.time)
            val isSankashti = tithi in 3..5 &&
                isSankashtiDay(dayStartJD, tithi, latitude, longitude)

            results[day] = MonthDayTithis(
                sunriseTithi = tithi,
                lostTithi = skipped.firstOrNull { it == 15 || it == 30 } ?: skipped.firstOrNull() ?: 0,
                isPradoshVrat = isPradoshDay(overlap[day + 1], overlap[day], overlap[day + 2]),
                isSankashtiChaturthi = isSankashti,
                // The Purnimanta predicate, matching PanchangDay.isAdhikMaas rather than the
                // Amanta call sitting under a near-identical name. The two agree on every day
                // between 2000 and 2060, so this is about what the field means, not what it
                // returns. On the sunrise already gathered above: one wrapper call a day, no
                // new sun calculation.
                isAdhikMaas = wrapper.calculateIsPurnimantaAdhikMaasForJulianDay(sunrises[day])
            )
        }
        results
    }

    /**
     * Every day in the range reduced to the limbs a date-scan needs, evaluated at each day's
     * own sunrise — the same reference instant fetchPanchang and the festival scan use, so a
     * tithi reported here is the tithi those agree the day carries.
     *
     * One ephemerisCall for the whole range rather than one per day: the lock is uncontended
     * for the duration either way, and taking it 400 times would add 400 dispatches for no gain.
     */
    suspend fun fetchDailySummaries(
        startDate: Date,
        endDate: Date,
        latitude: Double,
        longitude: Double
    ): List<DailyPanchangSummary> = ephemerisCall {
        val results = mutableListOf<DailyPanchangSummary>()
        val zone = placeZone()
        val cursor = Calendar.getInstance().apply { time = getStartOfDay(startDate) }
        val end = getStartOfDay(endDate).time

        while (cursor.time.time <= end) {
            // `day` dates the row; the day itself begins at the place's midnight.
            val day = cursor.time
            val jdDayStart = dateToJD(PlaceDay.midnight(day, zone))
            val sunriseJD = sunriseJDOf(jdDayStart, latitude, longitude) ?: 0.0
            // Falls back to 6am local when sunrise cannot be resolved — above the Arctic circle
            // it legitimately does not exist on some days, and the scan must still produce a row.
            val refJD = if (sunriseJD > 2400000) sunriseJD else jdDayStart + (6.0 / 24.0)

            // Pradosh Vrat, decided at the caller's own location rather than the fixed
            // Ujjain reference the festival rules use: a vrat is kept where the observer is.
            val ownOverlap = pradoshOverlapOn(jdDayStart, latitude, longitude)
            val isPradoshVratDay = ownOverlap > 0 && isPradoshDay(
                own = ownOverlap,
                previous = pradoshOverlapOn(jdDayStart - 1.0, latitude, longitude),
                next = pradoshOverlapOn(jdDayStart + 1.0, latitude, longitude)
            )

            val sunriseTithi = wrapper.calculateTithiNumberForJulianDay(refJD)
            // Only the days a Krishna Chaturthi could touch pay for a moonrise.
            val isSankashti = sunriseTithi in 3..5 &&
                isSankashtiDay(jdDayStart, sunriseTithi, latitude, longitude)

            results.add(
                DailyPanchangSummary(
                    date = day,
                    tithiNumber = sunriseTithi,
                    nakshatraNumber = wrapper.calculateNakshatraForJulianDay(refJD),
                    moonRashiNumber = wrapper.calculateMoonRashiForJulianDay(refJD),
                    lunarMonth = wrapper.calculatePurnimantaMonthForJulianDay(refJD),
                    isAdhikMaas = wrapper.calculateIsPurnimantaAdhikMaasForJulianDay(refJD),
                    isPradoshVrat = isPradoshVratDay,
                    isSankashtiChaturthi = isSankashti,
                    // Two readings, not a scan: the karana at this sunrise and at the next
                    // bound every karana the day touches — see PanchaangHelper.isVishti.
                    hasBhadra = PanchaangHelper.isVishti(
                        wrapper.calculateKaranaForJulianDay(refJD),
                        wrapper.calculateKaranaForJulianDay(refJD + 1.0)
                    ),
                    amantaMonth = wrapper.calculateAmantaMonthForJulianDay(refJD),
                    isAmantaAdhikMaas = wrapper.calculateIsAdhikMaasForJulianDay(refJD)
                )
            )
            cursor.add(Calendar.DAY_OF_YEAR, 1)
        }
        results
    }

    suspend fun fetchFestivals(
        startDate: Date,
        endDate: Date,
        latitude: Double,
        longitude: Double,
        tradition: EkadashiTradition = EkadashiTradition.DEFAULT
    ): List<HinduFestival> =
        fetchFestivals(startDate, endDate, latitude, longitude, EkadashiDating.Tradition(tradition))

    /** The same, with an Ekadashi the two traditions date apart on both its days -- see [EkadashiDating]. */
    suspend fun fetchFestivals(
        startDate: Date,
        endDate: Date,
        latitude: Double,
        longitude: Double,
        ekadashis: EkadashiDating,
    ): List<HinduFestival> = ephemerisCall {
        val place = FestivalPlace.forReader(latitude, longitude, placeZone())
        FestivalCalendar(festivalSky, place, ekadashis, startDate, endDate).festivals()
    }

    private val festivalSky = object : FestivalSky {
        override fun julianDay(instant: Date) = dateToJD(instant)
        override fun tithi(jd: Double) = wrapper.calculateTithiNumberForJulianDay(jd)
        override fun purnimantaMonth(jd: Double) = wrapper.calculatePurnimantaMonthForJulianDay(jd)
        override fun isAdhikMaas(jd: Double) = wrapper.calculateIsPurnimantaAdhikMaasForJulianDay(jd)
        override fun karana(jd: Double) = wrapper.calculateKaranaForJulianDay(jd)
        override fun sunTimes(jd: Double, latitude: Double, longitude: Double) =
            wrapper.calculateSunTimes(jd, latitude, longitude)
        // [id, longitude, rashi, degree] per planet, the Sun first.
        override fun sunLongitude(jd: Double) = wrapper.calculatePlanetPositionsForJulianDay(jd)[1]
    }

    /**
     * Minutes of Trayodashi falling inside this day's Pradosh Kaal window.
     *
     * Pradosh Vrat is kept on the day Trayodashi *prevails during* Pradosh Kaal, which is an
     * overlap, not a reading at an instant. Sampling one point inside the window — the
     * midpoint, as this used to — silently misses a Trayodashi that covers only part of it.
     * On 1 Mar 2026 Trayodashi ran 28 Feb 20:44 to 1 Mar 19:10 while the midpoint sample sat
     * at 19:44, so it was missed on both days and the vrat disappeared from that fortnight.
     */
    private fun trayodashiMinutesInPradosh(sunsetJD: Double, nextSunriseJD: Double): Int {
        val nightLen = max(nextSunriseJD - sunsetJD, 1.0 / 1440.0)
        val windowEnd = sunsetJD + nightLen / 5.0
        val windowMinutes = ((windowEnd - sunsetJD) * 1440.0).roundToInt()
        if (windowMinutes <= 0) return 0

        fun isTrayodashi(tithi: Int) = tithi == 13 || tithi == 28

        val atStart = wrapper.calculateTithiNumberForJulianDay(sunsetJD)
        val atEnd = wrapper.calculateTithiNumberForJulianDay(windowEnd)

        // A tithi runs 19-26 hours and this window is a fifth of one night, so at most one
        // tithi boundary can fall inside it. The two end readings therefore classify the
        // whole window: agreeing ends mean that one tithi fills it, and neither end being
        // Trayodashi means none of it is. Checking the ends first is what keeps this cheap —
        // it settles the ~26 days a month with no Trayodashi near dusk in two ephemeris
        // calls rather than one per minute, on a scan the calendar reruns every month change.
        if (atStart == atEnd) return if (isTrayodashi(atStart)) windowMinutes else 0
        if (!isTrayodashi(atStart) && !isTrayodashi(atEnd)) return 0

        // Exactly one boundary inside: bisect to it in ~8 calls instead of sampling all ~144
        // minutes. Also more precise than the sampling it replaces, not merely faster.
        var lo = sunsetJD
        var hi = windowEnd
        while (hi - lo > 1.0 / 1440.0) {
            val mid = (lo + hi) / 2.0
            if (wrapper.calculateTithiNumberForJulianDay(mid) == atStart) lo = mid else hi = mid
        }
        val boundary = (lo + hi) / 2.0
        val held = if (isTrayodashi(atStart)) boundary - sunsetJD else windowEnd - boundary
        return max(0.0, held * 1440.0).roundToInt()
    }

    /** [trayodashiMinutesInPradosh] for the day starting at [jdDayStart]. */
    private fun pradoshOverlapOn(jdDayStart: Double, latitude: Double, longitude: Double): Int {
        val sunsetJD = sunsetJDOf(jdDayStart, latitude, longitude)
            ?: return 0
        val nextSunriseJD = sunriseJDOf(jdDayStart + 1.0, latitude, longitude)
            ?: return 0
        return trayodashiMinutesInPradosh(sunsetJD, nextSunriseJD)
    }

    /**
     * Whether this is the day to keep Pradosh Vrat.
     *
     * A Trayodashi usually touches two consecutive Pradosh windows; the vrat belongs to the
     * one holding more of it, ties going to the later day. Checked across 2020-2043 this
     * selects exactly one day per Trayodashi — 593 for 593 — so unlike a point sample it can
     * neither lose a fortnight nor claim two days for one vrat.
     */
    private fun isPradoshDay(own: Int, previous: Int, next: Int): Boolean =
        own > 0 && own >= previous && own > next


    /** Sunrise for this day, or null where the sun does not rise. Sun-only: see the native. */
    private fun sunriseJDOf(jd: Double, latitude: Double, longitude: Double): Double? =
        wrapper.calculateSunTimes(jd, latitude, longitude)[0].takeIf { it > 2_400_000 }

    /**
     * Whether Chaturthi is the tithi running at this day's moonrise.
     *
     * Moonrise is the expensive half of a rise/set search — about 60% of it, which is why
     * every other caller here uses the sun-only [SwissEphWrapper.calculateSunTimes] — so this
     * is asked only of the two or three days a month that can possibly qualify.
     */
    private fun chaturthiAtMoonrise(jdDayStart: Double, latitude: Double, longitude: Double): Boolean {
        val times = wrapper.calculateSunriseSunset(jdDayStart, latitude, longitude)
        val moonriseJD = times["moonriseJD"] ?: 0.0
        if (moonriseJD <= 2_400_000) return false
        return wrapper.calculateTithiNumberForJulianDay(moonriseJD) == 4
    }

    /**
     * Whether Sankashti Chaturthi is kept on this day.
     *
     * Dated by the tithi at moonrise, not at sunrise: the fast is broken on sighting the moon,
     * so the day that matters is the one whose moonrise falls inside Chaturthi. The two
     * readings are not interchangeable — measured across 2026 at Ujjain they disagree in most
     * months, and a sunrise reading loses January entirely, where Chaturthi began after
     * sunrise on the 6th and ended before sunrise on the 7th and so reached no sunrise at all.
     *
     * A long Chaturthi can catch two consecutive moonrises. The tie goes to the day that also
     * holds it at sunrise, so the fast is kept over a day that is Chaturthi throughout rather
     * than one it only reaches by evening. That tie-break is reasoned rather than sourced —
     * unlike Ekadashi's Dashami-viddha rule, which the tradition states outright — so it is
     * worth checking against a published panchang.
     *
     * A short Chaturthi can catch *no* moonrise, which is the mirror of that and the reason
     * for the fallback below. Moonrise runs about an hour later each night while a tithi
     * averages under twenty-four hours, so a Chaturthi that begins just after one evening's
     * moonrise can end just before the next — reaching neither. 24 Feb 2027 is such a day at
     * Ujjain: the 23rd's moonrise at 20:59 still holds Tritiya, the 24th's at 21:58 already
     * holds Panchami, and Chaturthi ran between them. A moonrise test alone then selects no
     * day at all and the vrat disappears from that month, exactly the way a sunrise test loses
     * a kshaya tithi. It happens six times over 2026-2031.
     *
     * The day it falls back to is the one holding Chaturthi at sunrise — the day a devotee
     * actually fasts, breaking it at that evening's moonrise even though the tithi has just
     * ended. Reached only when both neighbouring moonrises have been ruled out, so it can
     * never claim a day the moonrise rule has already given to another.
     */
    private fun isSankashtiDay(
        jdDayStart: Double,
        sunriseTithi: Int,
        latitude: Double,
        longitude: Double
    ): Boolean {
        if (!chaturthiAtMoonrise(jdDayStart, latitude, longitude)) {
            // Chaturthi holds this sunrise but reached no moonrise on either side of it.
            return sunriseTithi == 4 &&
                !chaturthiAtMoonrise(jdDayStart - 1.0, latitude, longitude)
        }
        if (sunriseTithi == 4) return true
        return !chaturthiAtMoonrise(jdDayStart + 1.0, latitude, longitude)
    }

    /** Sunset for this day, or null where the sun does not set. */
    private fun sunsetJDOf(jd: Double, latitude: Double, longitude: Double): Double? =
        wrapper.calculateSunTimes(jd, latitude, longitude)[1].takeIf { it > 2_400_000 }

    /**
     * When each of the twelve bodies next changes sign, searching forward from [date] — the
     * nine, and then Uranus, Neptune and Pluto.
     *
     * Omits a graha whose crossing is not found inside the search window rather than reporting
     * the window's own end as an answer.
     *
     * Deliberately not part of [fetchPanchang]. It costs about as much again as a whole
     * panchang day, and needs no location at all — a sign change is the same instant
     * everywhere.
     *
     * The destination sign is read a minute past the crossing rather than computed as "one
     * more than the current one": a retrograde graha leaves through the boundary behind it, so
     * the sign it lands in is one *less* — and at the boundary between Meena and Mesha either
     * direction wraps.
     */
    suspend fun fetchRashiChanges(date: Date): List<RashiChange> = ephemerisCall {
        val jd = dateToJD(date)
        (0..11).mapNotNull { planet ->
            val changeJD = wrapper.calculateRashiChangeJDForJulianDay(planet, jd)
            if (changeJD <= 0.0) return@mapNotNull null
            val justAfter = wrapper.calculatePlanetLongitudeForJulianDay(planet, changeJD + 1.0 / 1440.0)
            RashiChange(
                planetId = planet,
                date = jdToDate(changeJD),
                toRashi = (justAfter / 30.0).toInt() + 1
            )
        }
    }

    /**
     * Where the grahas are at one instant, rather than at a day's sunrise.
     *
     * [fetchPanchang] reads every position at sunrise, because every panchang limb is read
     * there -- the tithi, the nakshatra and the yoga are the *day's*, and a panchang day begins
     * at sunrise. That is right for the limbs and wrong for a card that says where the planets
     * ARE: Mars entered Karka at 16:35 on 18 September 2026 and a sunrise reading went on
     * saying Mithun until the following dawn, a quarter of a degree short of the boundary it
     * had already crossed.
     *
     * Needs no location. A graha's longitude is the same from everywhere; only the rising sign
     * and the day's limbs depend on where you stand.
     */
    suspend fun fetchPlanetPositions(date: Date): PlanetSnapshot = ephemerisCall {
        val jd = dateToJD(date)
        PlanetSnapshot(
            navagraha = PanchaangHelper.buildPlanetPositions(
                context, wrapper.calculatePlanetPositionsForJulianDay(jd)),
            outer = PanchaangHelper.buildPlanetPositions(
                context, wrapper.calculateOuterPlanetPositionsForJulianDay(jd))
        )
    }

    /**
     * Declination (kranti) for the seven classical grahas at [date], keyed by planet id,
     * north positive.
     *
     * Separate from [fetchPlanetPositions] because it costs a second ephemeris pass per graha
     * and only Ayana Bala wants it — a birth chart asks once, where a panchang day would have
     * paid for it daily.
     */
    suspend fun fetchDeclinations(date: Date): Map<Int, Double> = ephemerisCall {
        wrapper.calculateDeclinationsForJulianDay(dateToJD(date))
            .mapIndexed { id, value -> id to value }
            .toMap()
    }

    suspend fun fetchBirthChart(date: Date, latitude: Double, longitude: Double): BirthChart = ephemerisCall {
        val jd = dateToJD(date)

        val nakshatraNum = wrapper.calculateNakshatraForJulianDay(jd)
        val rashiNum = wrapper.calculateMoonRashiForJulianDay(jd)
        val lagnaLongitude = wrapper.calculateAscendantAtJD(jd, latitude, longitude)
        val lagnaRashi = (lagnaLongitude / 30.0).toInt() + 1

        val rawPlanets = wrapper.calculatePlanetPositionsForJulianDay(jd)
        val planetPositions = PanchaangHelper.buildPlanetPositions(context, rawPlanets)
        val moonLongitude = planetPositions.find { it.id == 1 }?.longitude ?: 0.0
        val marsRashi = planetPositions.find { it.id == 2 }?.rashiNumber ?: 1

        // Pada: each nakshatra spans 13°20' (13.3333°), split into 4 padas of 3°20' each.
        val nakshatraSpan = 360.0 / 27.0
        val offsetInNakshatra = moonLongitude % nakshatraSpan
        val pada = (offsetInNakshatra / (nakshatraSpan / 4.0)).toInt() + 1

        BirthChart(
            nakshatra = nakshatraNum,
            pada = pada.coerceIn(1, 4),
            rashi = rashiNum,
            moonLongitude = moonLongitude,
            marsRashi = marsRashi,
            lagnaRashi = lagnaRashi.coerceIn(1, 12),
            lagnaLongitude = lagnaLongitude,
            planetPositions = planetPositions
        )
    }

    private fun getStartOfDay(date: Date): Date {
        val calendar = Calendar.getInstance()
        calendar.time = date
        calendar.set(Calendar.HOUR_OF_DAY, 0)
        calendar.set(Calendar.MINUTE, 0)
        calendar.set(Calendar.SECOND, 0)
        calendar.set(Calendar.MILLISECOND, 0)
        return calendar.time
    }

    /**
     * Every period of one limb touching a panchang day, sunrise to next sunrise.
     *
     * Walks by taking each period's end as the next one's start, which is only sound because
     * the end-time searches now land just past the crossing rather than on it — a boundary
     * instant that still read as the old value would leave this stepping on the spot. See
     * refineCrossing in native-lib.cpp.
     *
     * The first period's start is clipped to sunrise. The limb itself usually began the
     * previous evening, but the panchang day starts at sunrise and finding the true start
     * would cost a second scan backwards for a time no caller shows. Bounded at eight so a
     * limb that somehow fails to advance cannot spin, since this runs inside the ephemeris
     * queue.
     */
    private fun limbPeriods(
        sunriseJD: Double,
        nextSunriseJD: Double,
        valueAt: (Double) -> Int,
        endFrom: (Double) -> Double,
        name: (Int) -> String
    ): List<LimbPeriod> {
        val periods = mutableListOf<LimbPeriod>()
        var startJD = sunriseJD
        while (startJD < nextSunriseJD && periods.size < 8) {
            val endJD = endFrom(startJD)
            if (endJD <= startJD) break
            periods.add(
                LimbPeriod(
                    id = periods.size,
                    name = name(valueAt(startJD)),
                    number = valueAt(startJD),
                    startTime = jdToDate(startJD),
                    endTime = jdToDate(endJD)
                )
            )
            startJD = endJD
        }
        return periods
    }

    private fun computeHoras(sunriseJD: Double, sunsetJD: Double, nextSunriseJD: Double, weekday: Int): List<HoraInfo> {
        // Chaldean order, held as planet *indices* rather than English literals so the name
        // can be resolved through the same localized `planet_N` lookup the Graha Sthiti grid
        // already uses. Hardcoding the names here was why the Hora widget, live tile, Wear
        // card and notifications all stayed English while the rest of the app switched to
        // Hindi. The moon's symbol stays ☽ (the crescent this screen has always drawn),
        // deliberately not PanchaangHelper's ☾, so the Hora rows don't change appearance.
        val chaldean = listOf(
            Triple(6, "♄", MuhuratType.INAUSPICIOUS), // Saturn
            Triple(4, "♃", MuhuratType.AUSPICIOUS),   // Jupiter
            Triple(2, "♂", MuhuratType.INAUSPICIOUS), // Mars
            Triple(0, "☉", MuhuratType.NEUTRAL),      // Sun
            Triple(5, "♀", MuhuratType.AUSPICIOUS),   // Venus
            Triple(3, "☿", MuhuratType.AUSPICIOUS),   // Mercury
            Triple(1, "☽", MuhuratType.AUSPICIOUS)    // Moon
        )
        val names = chaldean.map { PanchaangHelper.getPlanetName(context, it.first) }
        val startIndices = listOf(3, 6, 2, 5, 1, 4, 0) // Sunday to Saturday
        val startIdx = startIndices[weekday - 1]
        val dayLen = (sunsetJD - sunriseJD) / 12.0
        val nightLen = max(nextSunriseJD - sunsetJD, 1.0 / 1440.0) / 12.0
        val result = mutableListOf<HoraInfo>()
        for (i in 0 until 12) {
            val slot = (startIdx + i) % 7
            val p = chaldean[slot]
            result.add(HoraInfo(i, names[slot], p.second, jdToDate(sunriseJD + i * dayLen), jdToDate(sunriseJD + (i + 1) * dayLen), true, p.third))
        }
        for (i in 0 until 12) {
            val slot = (startIdx + 12 + i) % 7
            val p = chaldean[slot]
            result.add(HoraInfo(12 + i, names[slot], p.second, jdToDate(sunsetJD + i * nightLen), jdToDate(sunsetJD + (i + 1) * nightLen), false, p.third))
        }
        return result
    }

    private fun computeLagnas(sunriseJD: Double, sunsetJD: Double, nextSunriseJD: Double, latitude: Double, longitude: Double): List<LagnaPeriod> {
        val step = 15.0 / 1440.0
        val lagnas = mutableListOf<LagnaPeriod>()
        val firstAsc = wrapper.calculateAscendantAtJD(sunriseJD, latitude, longitude)
        var prevRashi = (firstAsc / 30.0).toInt() + 1
        var periodStart = sunriseJD
        var currentJD = sunriseJD + step

        while (currentJD <= nextSunriseJD) {
            val asc = wrapper.calculateAscendantAtJD(currentJD, latitude, longitude)
            val rashi = (asc / 30.0).toInt() + 1
            if (rashi != prevRashi) {
                val boundary = findLagnaTransition(currentJD - step, currentJD, prevRashi, latitude, longitude)
                lagnas.add(LagnaPeriod(lagnas.size, prevRashi, PanchaangHelper.getMoonRashiName(context, prevRashi), PanchaangHelper.getRashiSymbol(prevRashi), periodStart < sunsetJD, jdToDate(periodStart), jdToDate(boundary)))
                periodStart = boundary
                prevRashi = rashi
            }
            currentJD += step
        }
        lagnas.add(LagnaPeriod(lagnas.size, prevRashi, PanchaangHelper.getMoonRashiName(context, prevRashi), PanchaangHelper.getRashiSymbol(prevRashi), periodStart < sunsetJD, jdToDate(periodStart), jdToDate(nextSunriseJD)))
        return lagnas
    }

    private fun findLagnaTransition(startJD: Double, endJD: Double, prevRashi: Int, latitude: Double, longitude: Double): Double {
        var lo = startJD
        var hi = endJD
        repeat(12) {
            val mid = (lo + hi) / 2.0
            val asc = wrapper.calculateAscendantAtJD(mid, latitude, longitude)
            val rashi = (asc / 30.0).toInt() + 1
            if (rashi != prevRashi) hi = mid else lo = mid
        }
        return (lo + hi) / 2.0
    }

    private fun jdToDate(jd: Double): Date {
        return Date(((jd - 2440587.5) * 86400000).toLong())
    }

    private fun dateToJD(date: Date): Double {
        val calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        calendar.time = date
        val year = calendar.get(Calendar.YEAR)
        val month = calendar.get(Calendar.MONTH) + 1
        val day = calendar.get(Calendar.DAY_OF_MONTH)
        val hour = calendar.get(Calendar.HOUR_OF_DAY)
        val minute = calendar.get(Calendar.MINUTE)
        val second = calendar.get(Calendar.SECOND)
        val hourDecimal = hour + minute / 60.0 + second / 3600.0
        return wrapper.getJulianDayUTC(year, month, day, hourDecimal)
    }

    suspend fun fetchGrahans(startDate: Date, endDate: Date, latitude: Double, longitude: Double): List<Grahan> = ephemerisCall {
        if (endDate <= startDate) return@ephemerisCall emptyList<Grahan>()
        val startJD = dateToJD(startDate)
        val endJD = dateToJD(endDate)

        val found = mutableListOf<Grahan>()
        val maxIterations = 200

        // Solar
        var cursor = startJD
        for (i in 0 until maxIterations) {
            val raw = wrapper.nextSolarEclipseVisible(cursor, latitude, longitude, endJD - cursor) ?: break
            val peakJD = raw["maxJD"] ?: 0.0
            if (peakJD <= cursor) break
            
            found.add(solarGrahan(raw, peakJD))
            cursor = peakJD + 1.0
            if (cursor >= endJD) break
        }

        // Lunar
        cursor = startJD
        for (i in 0 until maxIterations) {
            val raw = wrapper.nextLunarEclipseVisible(cursor, latitude, longitude, endJD - cursor) ?: break
            val peakJD = raw["maxJD"] ?: 0.0
            if (peakJD <= cursor) break
            
            found.add(lunarGrahan(raw, peakJD))
            cursor = peakJD + 1.0
            if (cursor >= endJD) break
        }

        found.sortedBy { it.peak }
    }

    private fun solarGrahan(raw: Map<String, Double>, peakJD: Double): Grahan {
        val isTotal = (raw["isTotal"] ?: 0.0) != 0.0
        val isAnnular = (raw["isAnnular"] ?: 0.0) != 0.0
        val extent = when {
            isTotal -> GrahanExtent.TOTAL
            isAnnular -> GrahanExtent.ANNULAR
            else -> GrahanExtent.PARTIAL
        }

        val first = raw["firstContactJD"] ?: 0.0
        val fourth = raw["fourthContactJD"] ?: 0.0
        val second = raw["secondContactJD"] ?: 0.0
        val third = raw["thirdContactJD"] ?: 0.0

        return Grahan(
            kind = GrahanKind.SOLAR,
            extent = extent,
            peak = jdToDate(peakJD),
            begins = jdToDate(if (first > 0) first else peakJD),
            ends = jdToDate(if (fourth > 0) fourth else peakJD),
            totalityBegins = if (second > 0) jdToDate(second) else null,
            totalityEnds = if (third > 0) jdToDate(third) else null,
            magnitude = raw["magnitude"] ?: 0.0
        )
    }

    private fun lunarGrahan(raw: Map<String, Double>, peakJD: Double): Grahan {
        val isTotal = (raw["isTotal"] ?: 0.0) != 0.0
        val isPartial = (raw["isPartial"] ?: 0.0) != 0.0
        val extent = when {
            isTotal -> GrahanExtent.TOTAL
            isPartial -> GrahanExtent.PARTIAL
            else -> GrahanExtent.PENUMBRAL
        }

        val tStart = raw["totalBeginJD"] ?: 0.0
        val tEnd = raw["totalEndJD"] ?: 0.0
        val pStart = raw["penumbralBeginJD"] ?: 0.0
        val pEnd = raw["penumbralEndJD"] ?: 0.0
        val parStart = raw["partialBeginJD"] ?: 0.0
        val parEnd = raw["partialEndJD"] ?: 0.0

        val begins = if (pStart > 0) pStart else (if (parStart > 0) parStart else peakJD)
        val ends = if (pEnd > 0) pEnd else (if (parEnd > 0) parEnd else peakJD)

        val umbral = raw["umbralMagnitude"] ?: 0.0
        val penumbral = raw["penumbralMagnitude"] ?: 0.0

        return Grahan(
            kind = GrahanKind.LUNAR,
            extent = extent,
            peak = jdToDate(peakJD),
            begins = jdToDate(begins),
            ends = jdToDate(ends),
            totalityBegins = if (tStart > 0) jdToDate(tStart) else null,
            totalityEnds = if (tEnd > 0) jdToDate(tEnd) else null,
            magnitude = if (umbral > 0) umbral else penumbral
        )
    }
}

/**
 * Indices into the Choghadiya names (Udveg, Char, Labh, Amrit, Kaal, Shubh, Rog) for the eight
 * periods of a night, for a weekday 1 (Sunday) to 7.
 *
 * The night does not run in the day's order. Each period is the one five places on -- two back --
 * so a Sunday night reads Shubh, Amrit, Char, Rog, Kaal, Labh, Udveg, Shubh. Stepping one at a
 * time, as the day does, put Rog and Kaal where Labh and Amrit belong. Matches iOS.
 */
internal fun nightChaughariyaOrder(weekday: Int): List<Int> {
    val start = listOf(5, 1, 4, 0, 3, 6, 2)[weekday - 1]
    return (0 until 8).map { i -> (start + 5 * i) % 7 }
}
