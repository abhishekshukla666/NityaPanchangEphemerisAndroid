package com.nityapanchangam.ephemeris

import android.content.Context
import com.nityapanchangam.ephemeris.models.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.*
import kotlin.math.abs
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

/**
 * One solar-derived festival: a day no tithi rule can express, because it is fixed by the
 * Sun's ingress rather than by the Moon. Replaces the Triple this list used to hold, which
 * had no room for the region.
 */
private data class SolarDay(
    val name: String,
    val date: Date,
    val emoji: String,
    val regions: Int = FestivalRegion.ALL
)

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

        // Pradosh Kaal (Diwali, Holika Dahan) and Aparahna (Dussehra) windows are computed
        // from real sunrise/sunset, but for a fixed reference point — Ujjain, the traditional
        // reference meridian for Indian panchangs — rather than the user's live location.
        // These dates are meant to be one nationally-agreed day, the way a printed calendar
        // publishes them, not something that shifts with the viewer's GPS the way a personal
        // Muhurat rightly does.
        /** A few years of days; cleared wholesale rather than evicted, this being a cache
         *  of a pure function whose cost is one ephemeris call to refill. */
        private const val MAX_SUNRISE_CACHE = 2000

        /** Four ghatis, as a fraction of a day. */
        private const val ARUNODAYA_GHATIS = 96.0 / 1440.0

        private const val REFERENCE_LATITUDE = 23.1765
        private const val REFERENCE_LONGITUDE = 75.7885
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
        val calendar = Calendar.getInstance()
        val festivals = mutableListOf<HinduFestival>()
        val seen = mutableSetOf<String>()
        var current = getStartOfDay(startDate)

        val end = getStartOfDay(endDate)

        while (current.time <= end.time) {
            val calYear = Calendar.getInstance().apply { time = current }.get(Calendar.YEAR)
            val dayStartJD = dateToJD(current)

            // 1. Always compute the sunrise metrics — every rule needs them, either as its own
            //    anchor or as the proximity check below.
            val jdSunrise = referenceSunriseJD(current)
            val tithiSunrise = wrapper.calculateTithiNumberForJulianDay(jdSunrise)
            val monthSunrise = wrapper.calculatePurnimantaMonthForJulianDay(jdSunrise)
            val isAdhikSunrise = wrapper.calculateIsPurnimantaAdhikMaasForJulianDay(jdSunrise)

            // 2. One lazy cache per non-sunrise instant, filled the first time a rule that day
            //    actually needs it. Most days no rule does, so most days pay nothing.
            var midnight: DayAnchor? = null
            var pradosh: DayAnchor? = null
            var aparahna: DayAnchor? = null
            var madhyahna: DayAnchor? = null

            for (rule in allFestivalRules) {
                // Proximity short-circuit shared by every non-sunrise instant: if the sunrise
                // tithi is nowhere near the rule's target, the real instant — all within about
                // a day of sunrise — cannot be either. The >= 28 arm handles the wrap from
                // Amavasya back to Pratipada.
                fun nearSunrise(): Boolean {
                    // A ranged rule is near sunrise if ANY tithi in its range is — measuring
                    // only from the lower bound would discard a week-wide rule five days
                    // before it was due to fire.
                    val upper = rule.tithiUpperBound ?: rule.tithiNumber
                    if (rule.tithiUpperBound != null) {
                        return (rule.tithiNumber..upper).any { target ->
                            val d = abs(tithiSunrise - target)
                            d <= 2 || d >= 28
                        }
                    }
                    val diff = abs(tithiSunrise - rule.tithiNumber)
                    return diff <= 2 || diff >= 28
                }

                val anchor: DayAnchor = when (rule.observationTime) {
                    ObservationTime.SUNRISE ->
                        DayAnchor(tithiSunrise, monthSunrise, isAdhikSunrise)

                    ObservationTime.MIDNIGHT -> {
                        if (!nearSunrise()) continue
                        if (midnight == null) {
                            midnight = anchorAt(dayStartJD + (23.0 * 60 + 59) / 1440.0)
                        }
                        val night = midnight
                        if (night.tithi == rule.tithiNumber) {
                            night
                        } else {
                            // A tithi is sampled once a night and averages under twenty-four
                            // hours, so a short one can begin after one midnight and end
                            // before the next — reaching no night at all. Ashwina Purnima
                            // does exactly that in 2041, running from before sunrise on 9 Oct
                            // to before that evening, which would drop Sharad Purnima from
                            // the year entirely. The same shape as a kshaya tithi under a
                            // sunrise rule, which kshayaFallbackFestivals cannot rescue here
                            // because it is scoped to sunrise rules.
                            //
                            // The fall-back day is the one holding the tithi at sunrise, which
                            // is also what the tradition prescribes when no night qualifies:
                            // the first of the two candidate days. Reached only once both
                            // neighbouring nights have been ruled out, so it can never claim a
                            // day the night reading has already given to another — and a tithi
                            // running at this sunrise but not at this midnight has ended
                            // during the day, so it cannot reach the following midnight
                            // either. It therefore only ever adds a festival that would
                            // otherwise be missing.
                            if (tithiSunrise != rule.tithiNumber) continue
                            val previousNight =
                                anchorAt(dayStartJD - 1.0 + (23.0 * 60 + 59) / 1440.0)
                            if (previousNight.tithi == rule.tithiNumber) continue
                            DayAnchor(tithiSunrise, monthSunrise, isAdhikSunrise)
                        }
                    }

                    ObservationTime.PRADOSH_KAAL -> {
                        if (!nearSunrise()) continue
                        // Overlap with the window, not a reading at its midpoint. Diwali 2027
                        // is the case that forces this: Amavasya covers 17:51-19:07 on 29 Oct
                        // and the midpoint sample sits at 19:07, the very minute it ends, so
                        // no day matched and Diwali vanished from that year.
                        val own = pradoshOverlapOfTithi(dayStartJD, rule.tithiNumber)
                        if (own == 0) continue
                        // A tithi normally reaches two consecutive windows; the festival
                        // belongs to whichever holds more of it. Only the next day is needed:
                        // the scan runs forward and `seen` keeps the first match of the year,
                        // so losing to the next day here is what lets that day win instead.
                        if (own < pradoshOverlapOfTithi(dayStartJD + 1.0, rule.tithiNumber)) continue
                        anchorAtTithiInPradosh(dayStartJD, rule.tithiNumber)
                    }

                    ObservationTime.MADHYAHNA -> {
                        if (!nearSunrise()) continue
                        if (madhyahna == null) {
                            val sun = wrapper.calculateSunTimes(dayStartJD, REFERENCE_LATITUDE, REFERENCE_LONGITUDE)
                            val sunriseRefJD = sun[0].takeIf { it > 2_400_000 } ?: jdSunrise
                            val sunsetRefJD = sun[1].takeIf { it > 2_400_000 } ?: (sunriseRefJD + 0.5)
                            // Third of five equal divisions of daylight, at its midpoint.
                            val dayLen = max(sunsetRefJD - sunriseRefJD, 1.0 / 1440.0)
                            madhyahna = anchorAt(sunriseRefJD + dayLen * 2.5 / 5.0)
                        }
                        madhyahna
                    }

                    ObservationTime.APARAHNA -> {
                        if (!nearSunrise()) continue
                        if (aparahna == null) {
                            val sun = wrapper.calculateSunTimes(dayStartJD, REFERENCE_LATITUDE, REFERENCE_LONGITUDE)
                            val sunriseRefJD = sun[0].takeIf { it > 2_400_000 } ?: jdSunrise
                            val sunsetRefJD = sun[1].takeIf { it > 2_400_000 } ?: (sunriseRefJD + 0.5)
                            // Aparahna is the FOURTH of five equal divisions of daylight
                            // (Pratahkal, Sangava, Madhyahna, Aparahna, Sayahna), sampled at
                            // its midpoint -- 3.5/5, not 2.5/5, which was Madhyahna's.
                            val dayLen = max(sunsetRefJD - sunriseRefJD, 1.0 / 1440.0)
                            aparahna = anchorAt(sunriseRefJD + dayLen * 3.5 / 5.0)
                        }
                        aparahna
                    }
                } ?: continue

                if (anchor.isAdhik || anchor.month !in 1..12) continue

                // A rule defined by weekday — Varalakshmi Vratam is the Friday before
                // Shravana Purnima — only fires on that weekday.
                val wantedWeekday = rule.weekday
                if (wantedWeekday != null) {
                    val dow = Calendar.getInstance().apply { time = current }.get(Calendar.DAY_OF_WEEK)
                    if (dow != wantedWeekday) continue
                }

                if (rule.lunarMonth == anchor.month && rule.matches(anchor.tithi)) {
                    // Which day the vrat is kept on. Everything but an Ekadashi keeps the
                    // first sunrise its tithi touches, which is what `seen` already gives it; an
                    // Ekadashi follows its own rules, and the two traditions' -- see EkadashiDay.
                    // An Ekadashi is keyed by its lunation, not the calendar year: Saphala and
                    // Pausha Putrada can each fall twice in one year -- 7 January and 26
                    // December 2024 -- and a name-and-year key dropped the second.
                    val isEkadashi = rule.resolvesForward && rule.tithiUpperBound == null &&
                        rule.observationTime == ObservationTime.SUNRISE
                    val key = if (rule.resolvesForward) "${rule.name}-L${EkadashiDay.lunation(jdSunrise)}"
                              else "${rule.name}-$calYear"
                    if (seen.add(key)) {
                        val days = if (isEkadashi) ekadashiDays(current, rule.tithiNumber, ekadashis)
                                   else listOf(current to null)
                        for ((observed, tradition) in days) {
                            festivals.add(
                                HinduFestival(rule.name, observed, rule.emoji, rule.hasIcon, rule.regions, tradition)
                            )
                        }
                    }
                }
            }

            // An Adhik month's Ekadashis, which no rule in the table above can reach. Every
            // rule matches on a month NUMBER, and an Adhik month repeats the ordinary month's
            // — so a rule firing here would spend the year's Nirjala a month early and leave
            // the real one unnamed. The `anchor.isAdhik` guard exists to stop exactly that,
            // and takes the Ekadashis with it.
            //
            // They are not skipped observances. Both of an Adhik month's Ekadashis are kept, under
            // the two names that belong to no month -- Padmini in the Shukla paksha, Parama in the
            // Krishna. Without this
            // the calendar, the festival ribbon and the share text showed nothing at all for
            // a whole month, roughly once every thirty-three.
            if (isAdhikSunrise && (tithiSunrise == 11 || tithiSunrise == 26)) {
                val name = PanchaangHelper.ekadashiName(
                    monthSunrise, if (tithiSunrise == 26) Paksha.SHUKLA else Paksha.KRISHNA, isAdhik = true)
                // Keyed on the tithi as well as the lunation: an Adhik month's two Ekadashis sit
                // inside one lunation.
                val adhikKey = "$name-$tithiSunrise-L${EkadashiDay.lunation(jdSunrise)}"
                if (seen.add(adhikKey)) {
                    // Dated by the same rules as every other Ekadashi.
                    for ((observed, tradition) in ekadashiDays(current, tithiSunrise, ekadashis)) {
                        festivals.add(HinduFestival(name, observed, "🛕", false, tradition = tradition))
                    }
                }
            }

            // Static rules
            val cal = Calendar.getInstance().apply { time = current }
            val gMonth = cal.get(Calendar.MONTH) + 1
            val gDay = cal.get(Calendar.DAY_OF_MONTH)
            for (rule in allStaticFestivalRules) {
                if (rule.month == gMonth && rule.day == gDay) {
                    val key = "${rule.name}-$calYear"
                    if (seen.add(key)) {
                        festivals.add(HinduFestival(rule.name, current, rule.emoji, rule.hasIcon))
                    }
                }
            }

            calendar.time = current
            calendar.add(Calendar.DAY_OF_YEAR, 1)
            current = calendar.time
        }

        festivals.addAll(kshayaFallbackFestivals(startDate, endDate, ekadashis, seen))
        festivals.addAll(holiFestivals(startDate, endDate, seen))

        // Festivals that no tithi rule can express: two solar ingresses under different
        // conventions, and one Gregorian computus.
        val firstYear = Calendar.getInstance().apply { time = startDate }.get(Calendar.YEAR)
        val lastYear = Calendar.getInstance().apply { time = endDate }.get(Calendar.YEAR)
        for (year in firstYear..lastYear) {
            val mesha = solarIngressJD(year, Calendar.APRIL, 8, 0.0)
            val makarSankranti = sankrantiDeferringPastSunset(
                solarIngressJD(year, Calendar.JANUARY, 10, 270.0))
            val computed = listOf(
                SolarDay("Makar Sankranti", makarSankranti, "🌾"),
                // Lohri is the last night of Poh — the eve of Maghi — so it follows Makar
                // Sankranti rather than sitting on a fixed 13 January. It was modelled as a
                // static date, which is right in most years and wrong in the two-in-five where
                // the Sankranti lands on the 15th: 2023 and 2024 were both kept on 14 January,
                // and the next are 2027, 2028, 2031, 2032, 2035. Derived from the observed
                // Sankranti, deferral included, which is what discriminates 2023: the ingress
                // was on the 14th at 20:45, after sunset, so Maghi moved to the 15th and Lohri
                // with it.
                SolarDay("Lohri", Calendar.getInstance().apply {
                    time = makarSankranti
                    add(Calendar.DAY_OF_YEAR, -1)
                }.time, "🔥"),
                // The Telugu Sankranti is three days, and the outer two are taken from the
                // middle one for the same reason Lohri is: they are defined as its eve and
                // its morrow, not as fixed dates, so they follow it into the years it falls
                // on the 15th.
                SolarDay("Bhogi", Calendar.getInstance().apply {
                    time = makarSankranti
                    add(Calendar.DAY_OF_YEAR, -1)
                }.time, "🔥", FestivalRegion.TELUGU),
                SolarDay("Kanuma", Calendar.getInstance().apply {
                    time = makarSankranti
                    add(Calendar.DAY_OF_YEAR, 1)
                }.time, "🐄", FestivalRegion.TELUGU),
                // The other two cardinal ingresses. Karka opens Dakshinayana and Tula opens
                // the second half of the ritual year; both are seasonal markers kept across
                // regions rather than a single region's day.
                SolarDay("Karka Sankranti",
                    sankrantiByHinduDay(solarIngressJD(year, Calendar.JULY, 12, 90.0)), "🌧️"),
                SolarDay("Tula Sankranti",
                    sankrantiByHinduDay(solarIngressJD(year, Calendar.OCTOBER, 13, 180.0)), "🍂"),
                SolarDay("Vishwakarma Puja", sankrantiDeferringPastSunset(
                    solarIngressJD(year, Calendar.SEPTEMBER, 12, 150.0)), "🛠️"),
                SolarDay("Baisakhi", sankrantiByHinduDay(mesha), "🌾"),
                SolarDay("Solar New Year", sankrantiByHinduDay(mesha), "☀️"),
                SolarDay("Good Friday", goodFriday(year), "✝️")
            )
            for ((name, date, emoji, regions) in computed) {
                if (date >= getStartOfDay(startDate) && date <= getStartOfDay(endDate) &&
                    seen.add("$name-$year")
                ) {
                    festivals.add(HinduFestival(name, date, emoji, false, regions))
                }
            }
        }
        festivals.sortedBy { it.date }
    }

    /** Tithi, Purnimanta month and Adhik flag as they stand at one instant. */

    /**
     * Holika Dahan and Holi, which the festival table cannot express.
     *
     * Holika Dahan is lit in Pradosh Kaal on the day Phalguna Purnima prevails there, but
     * Bhadra must be avoided. If Bhadra ends before midnight the bonfire is lit later that
     * same night; if it runs past midnight the observance defers to the next day. Holi is
     * then simply the day after, whichever day that turned out to be — which is why it is not
     * a fixed tithi either: in 2024 and 2025 it fell on the Purnima sunrise day, in 2023 and
     * 2026 on Chaitra Krishna Pratipada.
     *
     * Verified against the ephemeris for 2023-2026, where the Bhadra end time discriminates
     * the deferred years from the rest exactly:
     *
     *   2023  Bhadra ends 05:17 next morning  -> deferred  -> 7 Mar
     *   2024  Bhadra ends 23:14 same night    -> same day  -> 24 Mar
     *   2025  Bhadra ends 23:28 same night    -> same day  -> 13 Mar
     *   2026  Bhadra ends 05:29 next morning  -> deferred  -> 3 Mar
     *
     * Dated at the Ujjain reference like the other Pradosh and Aparahna rules, since these
     * are nationally agreed dates rather than personal observances.
     */
    private fun holiFestivals(startDate: Date, endDate: Date, seen: MutableSet<String>): List<HinduFestival> {
        val out = mutableListOf<HinduFestival>()
        // A day either side: Holika Dahan can defer forward out of the window, and Holi is a
        // further day on, so the Purnima that produces them may sit just before the start.
        val cursor = Calendar.getInstance().apply {
            time = getStartOfDay(startDate); add(Calendar.DAY_OF_YEAR, -2)
        }
        val scanEnd = Calendar.getInstance().apply {
            time = getStartOfDay(endDate); add(Calendar.DAY_OF_YEAR, 2)
        }.time

        while (cursor.time.time <= scanEnd.time) {
            val dayStart = getStartOfDay(cursor.time)
            val jdDayStart = dateToJD(dayStart)
            val sun = wrapper.calculateSunTimes(jdDayStart, REFERENCE_LATITUDE, REFERENCE_LONGITUDE)
            val sunsetJD = sun[1].takeIf { it > 2_400_000 }
            val nextSunriseJD = sunriseJDOf(jdDayStart + 1.0, REFERENCE_LATITUDE, REFERENCE_LONGITUDE)

            if (sunsetJD != null && nextSunriseJD != null) {
                val nightLen = max(nextSunriseJD - sunsetJD, 1.0 / 1440.0)
                val pradoshJD = sunsetJD + nightLen / 10.0
                val anchor = anchorAt(pradoshJD)

                // Phalguna Purnima at Pradosh: the one day a year this can fire.
                if (anchor.tithi == 30 && anchor.month == 12 && !anchor.isAdhik) {
                    val bhadraEnds = bhadraEndAfter(sunsetJD, sunsetJD + nightLen / 5.0)
                    val nextMidnight = Calendar.getInstance().apply {
                        time = dayStart; add(Calendar.DAY_OF_YEAR, 1)
                    }.time
                    val defer = bhadraEnds != null && !bhadraEnds.before(nextMidnight)

                    val dahan = if (defer) nextMidnight else dayStart
                    val holi = Calendar.getInstance().apply {
                        time = dahan; add(Calendar.DAY_OF_YEAR, 1)
                    }.time
                    val year = Calendar.getInstance().apply { time = dahan }.get(Calendar.YEAR)

                    if (seen.add("Holika Dahan-$year")) {
                        out.add(HinduFestival("Holika Dahan", dahan, "🔥", false))
                    }
                    if (seen.add("Holi-$year")) {
                        out.add(HinduFestival("Holi", holi, "holi", true))
                    }
                }
            }
            cursor.add(Calendar.DAY_OF_YEAR, 1)
        }
        return out.filter { it.date >= getStartOfDay(startDate) && it.date <= getStartOfDay(endDate) }
    }

    /**
     * End of the Bhadra window overlapping [windowStart]..[windowEnd], or null when none does.
     *
     * Only the end matters here: whether it lands before or after midnight is what decides
     * the deferral, and a Bhadra that never touches Pradosh cannot block the bonfire at all.
     */
    private fun bhadraEndAfter(windowStart: Double, windowEnd: Double): Date? {
        val step = 15.0 / 1440.0
        var t = windowStart
        var found = false
        while (t <= windowEnd) {
            if (isVishti(t)) { found = true; break }
            t += step
        }
        if (!found) return null
        // Walk to the end of this karana. Bounded: a karana runs well under a day.
        var end = t
        while (isVishti(end) && end < t + 1.0) end += step
        return jdToDate(end)
    }

    private fun isVishti(jd: Double): Boolean {
        val k = wrapper.calculateKaranaForJulianDay(jd)
        return k in 2..57 && (k - 2) % 7 == 6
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


    /**
     * Minutes of [tithi] falling inside the Pradosh Kaal window of the day starting at
     * [jdDayStart], at the Ujjain reference the other festival anchors use.
     *
     * Classified from the two window ends and bisected only when a boundary is inside — see
     * [trayodashiMinutesInPradosh], which does the same for Pradosh Vrat at the caller's own
     * location. A tithi is far longer than this window, so at most one boundary can fall in it.
     */
    private fun pradoshOverlapOfTithi(jdDayStart: Double, tithi: Int): Int {
        val sun = wrapper.calculateSunTimes(jdDayStart, REFERENCE_LATITUDE, REFERENCE_LONGITUDE)
        val sunsetJD = sun[1].takeIf { it > 2_400_000 } ?: return 0
        val nextSunriseJD = sunriseJDOf(jdDayStart + 1.0, REFERENCE_LATITUDE, REFERENCE_LONGITUDE)
            ?: return 0

        val nightLen = max(nextSunriseJD - sunsetJD, 1.0 / 1440.0)
        val windowEnd = sunsetJD + nightLen / 5.0
        val windowMinutes = ((windowEnd - sunsetJD) * 1440.0).roundToInt()
        if (windowMinutes <= 0) return 0

        val atStart = wrapper.calculateTithiNumberForJulianDay(sunsetJD)
        val atEnd = wrapper.calculateTithiNumberForJulianDay(windowEnd)
        if (atStart == atEnd) return if (atStart == tithi) windowMinutes else 0
        if (atStart != tithi && atEnd != tithi) return 0

        var lo = sunsetJD
        var hi = windowEnd
        while (hi - lo > 1.0 / 1440.0) {
            val mid = (lo + hi) / 2.0
            if (wrapper.calculateTithiNumberForJulianDay(mid) == atStart) lo = mid else hi = mid
        }
        val boundary = (lo + hi) / 2.0
        val held = if (atStart == tithi) boundary - sunsetJD else windowEnd - boundary
        return max(0.0, held * 1440.0).roundToInt()
    }

    /**
     * The anchor to match a Pradosh festival against, read where [tithi] actually sits inside
     * the window rather than at a fixed point — so the lunar month travels with the tithi that
     * qualified, not with whatever happens to occupy the midpoint.
     */
    private fun anchorAtTithiInPradosh(jdDayStart: Double, tithi: Int): DayAnchor {
        val sun = wrapper.calculateSunTimes(jdDayStart, REFERENCE_LATITUDE, REFERENCE_LONGITUDE)
        val sunsetJD = sun[1].takeIf { it > 2_400_000 } ?: return anchorAt(jdDayStart)
        val nextSunriseJD = sunriseJDOf(jdDayStart + 1.0, REFERENCE_LATITUDE, REFERENCE_LONGITUDE)
            ?: (sunsetJD + 0.5)
        val windowEnd = sunsetJD + max(nextSunriseJD - sunsetJD, 1.0 / 1440.0) / 5.0
        val at = if (wrapper.calculateTithiNumberForJulianDay(sunsetJD) == tithi) sunsetJD else windowEnd
        return anchorAt(at)
    }


    /**
     * Makar Sankranti — the Sun's entry into sidereal Makara (Capricorn).
     *
     * Solar, not lunar, and not the fixed 14 January it used to be modelled as: precession
     * moves the ingress about a day per century, and the observance falls on the next day
     * whenever the Sankranti itself lands after sunset, since its punya kaal must be in
     * daylight. That is what makes 2027 the 15th while 2025 and 2026 are the 14th.
     *
     * Verified against the ephemeris for 2024-2031, which reproduces every published date:
     * 2024 15 Jan, 2025 14, 2026 14, 2027 15, 2028 15, 2029 14, 2030 14, 2031 15.
     */
    /**
     * The instant the Sun reaches [targetLongitude] sidereally, bisected inside a ten-day
     * window opening on [month]/[day]. The longitude rises monotonically across it.
     */
    private fun solarIngressJD(year: Int, month: Int, day: Int, targetLongitude: Double): Double {
        var lo = dateToJD(Calendar.getInstance().apply { clear(); set(year, month, day) }.time)
        var hi = dateToJD(Calendar.getInstance().apply { clear(); set(year, month, day + 10) }.time)
        while (hi - lo > 1.0 / 86400.0) {
            val mid = (lo + hi) / 2.0
            // [id, longitude, rashi, degree] per planet, the Sun first.
            var delta = wrapper.calculatePlanetPositionsForJulianDay(mid)[1] - targetLongitude
            if (delta < -180.0) delta += 360.0
            if (delta > 180.0) delta -= 360.0
            if (delta < 0.0) lo = mid else hi = mid
        }
        return (lo + hi) / 2.0
    }

    /**
     * Makar Sankranti and Vishwakarma Puja: the ingress day, or the next when the Sankranti
     * itself falls after sunset, its punya kaal needing daylight.
     *
     * Reproduces Makar Sankranti 2024 15 Jan, 2025 14, 2026 14, 2027 15, 2028 15, 2029 14,
     * 2030 14, 2031 15, and Vishwakarma Puja on 17 September through 2023-2027.
     */
    private fun sankrantiDeferringPastSunset(ingressJD: Double): Date {
        val ingressDayStart = getStartOfDay(jdToDate(ingressJD))
        val sunsetJD = sunsetJDOf(dateToJD(ingressDayStart), REFERENCE_LATITUDE, REFERENCE_LONGITUDE)
        return if (sunsetJD != null && ingressJD > sunsetJD) {
            Calendar.getInstance().apply { time = ingressDayStart; add(Calendar.DAY_OF_YEAR, 1) }.time
        } else {
            ingressDayStart
        }
    }

    /**
     * Baisakhi and the solar new year: the *Hindu* day holding the ingress, which runs sunrise
     * to sunrise rather than midnight to midnight.
     *
     * Deliberately not the rule above. Mesha Sankranti fell at 03:21 on 14 Apr 2025 and
     * Baisakhi was kept on the 13th, because 03:21 still belongs to the day that began at the
     * 13th's sunrise. Reproduces 2023 14 Apr, 2024 13 Apr, 2025 13 Apr, where deferring past
     * sunset instead would miss both 2024 and 2025.
     */
    private fun sankrantiByHinduDay(ingressJD: Double): Date {
        val clockDayStart = getStartOfDay(jdToDate(ingressJD))
        val sunriseJD = sunriseJDOf(dateToJD(clockDayStart), REFERENCE_LATITUDE, REFERENCE_LONGITUDE)
        return if (sunriseJD != null && ingressJD < sunriseJD) {
            Calendar.getInstance().apply { time = clockDayStart; add(Calendar.DAY_OF_YEAR, -1) }.time
        } else {
            clockDayStart
        }
    }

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


    /** The day or days from [udaya], the Ekadashi's first sunrise, it is kept on -- see [EkadashiDay]. */
    private fun ekadashiDays(udaya: Date, tithi: Int, ekadashis: EkadashiDating): List<Pair<Date, EkadashiTradition?>> =
        EkadashiDay.days(
            tithi, ekadashis,
            sunriseTithi = { k -> wrapper.calculateTithiNumberForJulianDay(referenceSunriseJD(addDays(udaya, k))) },
            arunodayaTithi = { k ->
                wrapper.calculateTithiNumberForJulianDay(referenceSunriseJD(addDays(udaya, k)) - ARUNODAYA_GHATIS)
            },
        ).map { (k, tradition) -> addDays(udaya, k) to tradition }

    private fun addDays(date: Date, days: Int): Date =
        if (days == 0) date else Calendar.getInstance().apply { time = date; add(Calendar.DAY_OF_YEAR, days) }.time

    /**
     * Sunrise at the Ujjain reference for the day starting at [dayStart] — the instant every
     * Udaya Tithi festival rule is matched against.
     *
     * This was 06:00 local standing in for sunrise. Real sunrise at Ujjain runs from about
     * 05:40 in June to 07:10 in January, so the proxy sat up to an hour early and read any
     * tithi ending inside that gap as still current. Magha Shukla Panchami ends at 06:5x on
     * 3 Feb 2025: the proxy saw Panchami and dated Basant Panchami and Saraswati Puja to the
     * 3rd, when the tithi reaches no sunrise at all and belongs — through the kshaya
     * fallback — to the 2nd, as published.
     *
     * Falls back to the old proxy only where sunrise genuinely does not occur, matching
     * fetchDailySummaries: a scan must still yield a row above the Arctic circle.
     */
    private fun referenceSunriseJD(dayStart: Date): Double {
        val jd = dateToJD(dayStart)
        // Memoised because this replaced a free constant, and both the festival scan and the
        // kshaya fallback walk the same days — so a month's festivals asked for sunrise twice
        // per day. Safe to hold across calls: the reference location is fixed, so a given
        // day's sunrise never changes. Bounded, since a wide scan would otherwise grow it
        // without limit.
        referenceSunriseCache[jd]?.let { return it }

        val sunriseJD = sunriseJDOf(
            jd, REFERENCE_LATITUDE, REFERENCE_LONGITUDE
        ) ?: 0.0
        val resolved = if (sunriseJD > 2_400_000) sunriseJD else jd + (6.0 / 24.0)

        if (referenceSunriseCache.size >= MAX_SUNRISE_CACHE) referenceSunriseCache.clear()
        referenceSunriseCache[jd] = resolved
        return resolved
    }

    /** Guarded by the same serialisation every ephemeris call already goes through. */
    private val referenceSunriseCache = HashMap<Double, Double>()



    /** Sunrise for this day, or null where the sun does not rise. Sun-only: see the native. */
    private fun sunriseJDOf(jd: Double, latitude: Double, longitude: Double): Double? =
        wrapper.calculateSunTimes(jd, latitude, longitude)[0].takeIf { it > 2_400_000 }

    /** Sunset for this day, or null where the sun does not set. */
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

    private fun sunsetJDOf(jd: Double, latitude: Double, longitude: Double): Double? =
        wrapper.calculateSunTimes(jd, latitude, longitude)[1].takeIf { it > 2_400_000 }

    private data class DayAnchor(val tithi: Int, val month: Int, val isAdhik: Boolean)

    private fun anchorAt(jd: Double): DayAnchor = DayAnchor(
        wrapper.calculateTithiNumberForJulianDay(jd),
        wrapper.calculatePurnimantaMonthForJulianDay(jd),
        wrapper.calculateIsPurnimantaAdhikMaasForJulianDay(jd)
    )

    /**
     * A tithi is "kshaya" (lost) when it starts after one sunrise and ends before the next — it
     * never touches ANY sunrise, so the loop above, which only asks "what tithi is it AT
     * sunrise", never finds it and a festival pinned to that tithi silently never fires.
     *
     * The exact start/end times are not needed: a kshaya tithi is by definition contained in
     * exactly one sunrise-to-next-sunrise window — the window whose sunrise tithi is followed,
     * at the very next sunrise, by a number more than one higher. That gap identifies both
     * which tithi was skipped and which day held it, with no tie-break required.
     *
     * Scoped to SUNRISE rules only, as on iOS. Midnight, Pradosh and Aparahna rules have their
     * own anchor instants and would need their own gap tracking to fix correctly.
     */
    private fun kshayaFallbackFestivals(
        startDate: Date,
        endDate: Date,
        ekadashis: EkadashiDating,
        seen: MutableSet<String>,
    ): List<HinduFestival> {
        val windowStart = getStartOfDay(startDate)
        val windowEnd = getStartOfDay(endDate)

        // One extra day each side, so a kshaya tithi sitting at the window's edge is still
        // caught: the pair that reveals it may straddle the boundary even though the day it
        // belongs to is inside.
        val cursor = Calendar.getInstance().apply {
            time = windowStart
            add(Calendar.DAY_OF_YEAR, -1)
        }
        val scanEnd = Calendar.getInstance().apply {
            time = windowEnd
            add(Calendar.DAY_OF_YEAR, 1)
        }.time

        val fallback = mutableListOf<HinduFestival>()
        var previous: Triple<Date, DayAnchor, Int>? = null   // date, anchor, calendar year

        while (cursor.time.time <= scanEnd.time) {
            val dayStart = getStartOfDay(cursor.time)
            val anchor = anchorAt(referenceSunriseJD(dayStart))
            val year = Calendar.getInstance().apply { time = dayStart }.get(Calendar.YEAR)

            val prev = previous
            if (prev != null && !prev.second.isAdhik && !anchor.isAdhik &&
                prev.first.time >= windowStart.time && prev.first.time <= windowEnd.time
            ) {
                // Tithis skipped between the two sunrises. A real kshaya skips one, very rarely
                // two; anything larger (29, from a same-tithi repeat on a vriddhi day) is not a
                // kshaya and must not be treated as one.
                val gap = (((anchor.tithi - prev.second.tithi - 1) % 30) + 30) % 30
                if (gap in 1..2) {
                    for (offset in 1..gap) {
                        val skipped = ((prev.second.tithi - 1 + offset) % 30) + 1
                        // Tithi 1 always opens the new lunar month, so a skipped Pratipada
                        // belongs to the day AFTER the gap, not before.
                        val skippedMonth = if (skipped == 1) anchor.month else prev.second.month
                        if (skippedMonth !in 1..12) continue

                        for (rule in allFestivalRules) {
                            if (rule.observationTime != ObservationTime.SUNRISE) continue
                            if (rule.tithiNumber != skipped || rule.lunarMonth != skippedMonth) continue
                            val key = if (rule.resolvesForward)
                                "${rule.name}-L${EkadashiDay.lunation(referenceSunriseJD(prev.first))}"
                                else "${rule.name}-${prev.third}"
                            val days = if (rule.resolvesForward)
                                EkadashiDay.kshayaDays(ekadashis).map { (k, t) -> addDays(prev.first, k) to t }
                                else listOf(prev.first to null)
                            if (seen.add(key)) {
                                // regions must be carried here too. Without it a festival
                                // whose tithi is kshaya that year came back as ALL and showed
                                // for every reader — Datta Jayanti does exactly that in 2026,
                                // when the Margashirsha Purnima is skipped.
                                for ((date, tradition) in days) {
                                    fallback.add(HinduFestival(rule.name, date, rule.emoji,
                                                               rule.hasIcon, rule.regions, tradition))
                                }
                            }
                        }
                    }
                }
            }

            previous = Triple(dayStart, anchor, year)
            cursor.add(Calendar.DAY_OF_YEAR, 1)
        }
        return fallback
    }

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
