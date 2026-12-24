package com.nityapanchangam.ephemeris

import com.nityapanchangam.ephemeris.models.EkadashiDating
import com.nityapanchangam.ephemeris.models.EkadashiTradition
import com.nityapanchangam.ephemeris.models.HinduFestival
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Calendar
import java.util.Date
import java.util.GregorianCalendar
import java.util.TimeZone
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.round
import kotlin.math.sin

/**
 * Festivals dated where the reader is: the published calendars iOS's FestivalPlaceTests holds the
 * same rules to.
 *
 * The ephemeris is native code and cannot run on the JVM, so the tithis are recorded, in
 * tithis-2025-2027.txt, and the sun is worked out here, good to a minute or two.
 */
class FestivalCalendarTest {

    private class City(
        val name: String, zone: String, val latitude: Double, val longitude: Double,
        /** Month and day in 2025, 2026 and 2027; "-" where the published calendar follows another
         *  rule for that festival than this engine does. */
        val published: Map<String, String> = emptyMap(),
    ) {
        val zone: TimeZone = TimeZone.getTimeZone(zone)
    }

    private object RecordedSky : FestivalSky {
        private class Tithi(val start: Double, val half: Double, val number: Int, val month: Int, val isAdhik: Boolean)

        private val tithis = javaClass.getResourceAsStream("/tithis-2025-2027.txt")!!.bufferedReader().readLines()
            .filterNot { it.startsWith("#") }
            .map { line -> line.split(" ").let { Tithi(it[0].toDouble(), it[1].toDouble(), it[2].toInt(), it[3].toInt(), it[4] == "1") } }
        private val begins = tithis.map { it.start }

        private fun at(jd: Double): Tithi {
            val i = begins.binarySearch(jd)
            val index = if (i >= 0) i else -i - 2
            check(index in 0 until tithis.lastIndex) { "$jd is outside the recorded tithis" }
            return tithis[index]
        }

        override fun julianDay(instant: Date) = instant.time / 86_400_000.0 + 2_440_587.5
        override fun tithi(jd: Double) = at(jd).number
        override fun purnimantaMonth(jd: Double) = at(jd).month
        override fun isAdhikMaas(jd: Double) = at(jd).isAdhik
        /** Counted from the new moon, where tithi 16 begins, two to a tithi. */
        override fun karana(jd: Double) = at(jd).let { (it.number + 14) % 30 * 2 + if (jd < it.half) 1 else 2 }

        private fun meanLongitude(d: Double) = 280.459 + 0.985_647_36 * d
        private fun trueLongitude(d: Double): Double {
            val g = Math.toRadians(357.529 + 0.985_600_28 * d)
            return meanLongitude(d) + 1.915 * sin(g) + 0.020 * sin(2 * g)
        }

        /** Less the Lahiri ayanamsha. */
        override fun sunLongitude(jd: Double): Double {
            val d = jd - 2_451_545.0
            return (((trueLongitude(d) - 23.853 - 0.000_038_25 * d) % 360) + 360) % 360
        }

        override fun sunTimes(jd: Double, latitude: Double, longitude: Double): DoubleArray =
            doubleArrayOf(next(jd, latitude, longitude, -1), next(jd, latitude, longitude, 1))

        private fun next(after: Double, latitude: Double, longitude: Double, side: Int): Double {
            var noon = floor(after) - longitude / 360 - 1
            while (true) {
                var time = noon
                repeat(3) {
                    val d = time - 2_451_545.0
                    val sun = Math.toRadians(trueLongitude(d))
                    val tilt = Math.toRadians(23.439 - 0.000_000_36 * d)
                    val ascension = Math.toDegrees(atan2(cos(tilt) * sin(sun), cos(sun)))
                    var equation = (meanLongitude(d) - ascension) % 360
                    equation -= 360 * round(equation / 360)
                    val declination = asin(sin(tilt) * sin(sun))
                    val phi = Math.toRadians(latitude)
                    val hour = (sin(Math.toRadians(-0.833)) - sin(phi) * sin(declination)) / (cos(phi) * cos(declination))
                    if (hour !in -1.0..1.0) return 0.0
                    time = noon + (side * Math.toDegrees(acos(hour)) - equation) / 360
                }
                if (time > after) return time
                noon += 1
            }
        }
    }

    private val deviceZone: TimeZone = TimeZone.getDefault()

    @After
    fun restoreZone() = TimeZone.setDefault(deviceZone)

    private fun date(year: Int, month: Int, day: Int): Date = GregorianCalendar(year, month - 1, day).time

    private fun festivals(city: City, from: Date = date(2025, 1, 1), to: Date = date(2027, 12, 31)): List<HinduFestival> =
        FestivalCalendar(RecordedSky, FestivalPlace.forReader(city.latitude, city.longitude, city.zone),
                         EkadashiDating.Both, from, to).festivals()

    private fun text(date: Date): String = Calendar.getInstance().apply { time = date }.let {
        "%04d-%02d-%02d".format(it.get(Calendar.YEAR), it.get(Calendar.MONTH) + 1, it.get(Calendar.DAY_OF_MONTH))
    }

    private fun rows(festivals: List<HinduFestival>) = festivals.map { "${text(it.date)} ${it.name} ${it.tradition ?: ""}" }.sorted()

    /** Drik Panchang's Hindu calendar for each city. */
    private val cities = listOf(
        City("New York", "America/New_York", 40.7128, -74.006, mapOf(
            "Holika Dahan" to "03-13 03-02 03-21",
            "Holi" to "03-14 03-03 03-22",
            "Navratri (Chaitra)" to "03-29 03-19 04-07",
            "Hanuman Jayanti" to "04-12 04-01 04-20",
            "Akshaya Tritiya" to "04-29 04-19 05-08",
            "Vat Savitri Vrat" to "05-26 05-16 06-04",
            "Raksha Bandhan" to "08-08 08-27 08-16",
            "Krishna Janmashtami" to "08-16 09-04 -",
            "Ganesh Chaturthi" to "08-26 09-14 09-03",
            "Navratri" to "09-22 10-11 09-30",
            "Durga Ashtami" to "09-30 10-18 10-07",
            "Dussehra" to "- 10-20 10-09",
            "Karwa Chauth" to "10-09 10-28 10-18",
            "Dhanteras" to "10-18 11-06 10-26",
            "Diwali" to "10-20 11-08 10-28",
            "Chhath Puja" to "10-27 11-15 11-04",
            "Tulsi Vivah" to "11-02 11-21 11-10",
        )),
        City("Los Angeles", "America/Los_Angeles", 34.05, -118.24, mapOf(
            "Holika Dahan" to "03-13 03-02 03-21",
            "Holi" to "03-14 03-03 03-22",
            "Navratri (Chaitra)" to "03-29 03-19 04-07",
            "Hanuman Jayanti" to "04-12 04-01 04-20",
            "Akshaya Tritiya" to "04-29 04-19 05-08",
            "Vat Savitri Vrat" to "05-26 05-16 06-04",
            "Raksha Bandhan" to "08-08 08-27 08-16",
            "Krishna Janmashtami" to "08-16 09-04 08-25",
            "Ganesh Chaturthi" to "08-26 09-14 09-03",
            "Navratri" to "09-22 10-11 09-30",
            "Durga Ashtami" to "09-29 10-18 10-07",
            "Dussehra" to "10-01 10-20 10-09",
            "Karwa Chauth" to "10-09 10-28 10-18",
            "Dhanteras" to "10-18 11-06 10-26",
            "Diwali" to "10-20 11-08 10-28",
            "Chhath Puja" to "10-27 11-15 11-03",
            "Tulsi Vivah" to "11-02 11-21 11-10",
        )),
        City("London", "Europe/London", 51.51, -0.13, mapOf(
            "Holika Dahan" to "03-13 03-02 03-21",
            "Holi" to "03-14 03-03 03-22",
            "Navratri (Chaitra)" to "03-30 03-19 04-07",
            "Hanuman Jayanti" to "04-12 04-01 04-20",
            "Akshaya Tritiya" to "- 04-19 05-08",
            "Vat Savitri Vrat" to "05-26 05-16 06-04",
            "Raksha Bandhan" to "08-09 08-27 -",
            "Krishna Janmashtami" to "08-16 09-04 -",
            "Ganesh Chaturthi" to "08-26 09-14 09-03",
            "Navratri" to "09-22 10-11 09-30",
            "Durga Ashtami" to "09-30 10-18 10-07",
            "Dussehra" to "- 10-20 10-09",
            "Karwa Chauth" to "10-09 10-29 10-18",
            "Dhanteras" to "10-18 11-06 10-27",
            "Diwali" to "10-20 11-08 10-28",
            "Chhath Puja" to "10-27 11-15 11-04",
            "Tulsi Vivah" to "11-02 11-21 11-10",
        )),
        City("Dubai", "Asia/Dubai", 25.2, 55.27, mapOf(
            "Holika Dahan" to "03-13 03-02 03-21",
            "Holi" to "03-14 03-03 03-22",
            "Navratri (Chaitra)" to "03-30 03-19 04-07",
            "Hanuman Jayanti" to "04-12 04-01 04-20",
            "Akshaya Tritiya" to "04-30 04-19 05-08",
            "Vat Savitri Vrat" to "05-26 05-16 06-04",
            "Raksha Bandhan" to "08-09 - 08-17",
            "Krishna Janmashtami" to "08-16 - -",
            "Ganesh Chaturthi" to "08-27 09-14 09-03",
            "Navratri" to "09-22 10-11 09-30",
            "Durga Ashtami" to "09-30 10-19 10-07",
            "Dussehra" to "10-02 10-20 10-09",
            "Karwa Chauth" to "10-10 10-29 10-18",
            "Dhanteras" to "10-18 11-06 10-27",
            "Diwali" to "10-20 11-08 10-28",
            "Chhath Puja" to "10-27 11-15 11-04",
            "Tulsi Vivah" to "11-02 11-21 11-11",
        )),
        City("Singapore", "Asia/Singapore", 1.35, 103.82, mapOf(
            "Holika Dahan" to "03-13 03-03 03-22",
            "Holi" to "03-14 03-04 03-23",
            "Navratri (Chaitra)" to "03-30 - 04-07",
            "Hanuman Jayanti" to "04-12 04-02 04-20",
            "Akshaya Tritiya" to "04-30 - -",
            "Vat Savitri Vrat" to "05-27 05-16 06-04",
            "Raksha Bandhan" to "08-09 08-28 08-17",
            "Krishna Janmashtami" to "- - -",
            "Ganesh Chaturthi" to "08-27 09-14 09-04",
            "Navratri" to "09-22 10-11 10-01",
            "Durga Ashtami" to "09-30 10-19 10-07",
            "Dussehra" to "10-02 - 10-09",
            "Karwa Chauth" to "10-10 10-29 10-18",
            "Dhanteras" to "10-18 11-06 10-27",
            "Diwali" to "- 11-08 10-29",
            "Chhath Puja" to "10-28 11-15 11-04",
            "Tulsi Vivah" to "11-03 11-22 11-11",
        )),
        City("Sydney", "Australia/Sydney", -33.87, 151.21, mapOf(
            "Holika Dahan" to "03-14 03-03 03-22",
            "Holi" to "03-15 03-04 03-23",
            "Navratri (Chaitra)" to "03-30 03-20 04-08",
            "Hanuman Jayanti" to "04-13 04-02 04-21",
            "Akshaya Tritiya" to "04-30 04-20 05-09",
            "Vat Savitri Vrat" to "05-27 05-16 06-04",
            "Raksha Bandhan" to "08-09 08-28 08-17",
            "Krishna Janmashtami" to "- - -",
            "Ganesh Chaturthi" to "08-27 - 09-04",
            "Navratri" to "09-23 10-11 10-01",
            "Durga Ashtami" to "09-30 10-19 10-08",
            "Dussehra" to "10-02 10-21 10-09",
            "Karwa Chauth" to "10-10 10-29 10-19",
            "Dhanteras" to "10-18 11-06 10-27",
            "Diwali" to "10-21 11-08 10-29",
            "Chhath Puja" to "10-28 11-15 11-04",
            "Tulsi Vivah" to "11-03 11-22 11-11",
        )),
        City("Auckland", "Pacific/Auckland", -36.85, 174.76, mapOf(
            "Holika Dahan" to "03-14 03-03 03-22",
            "Holi" to "03-15 03-04 03-23",
            "Navratri (Chaitra)" to "03-30 03-20 04-08",
            "Hanuman Jayanti" to "04-13 04-02 04-21",
            "Akshaya Tritiya" to "04-30 04-20 05-09",
            "Vat Savitri Vrat" to "05-27 05-16 06-04",
            "Raksha Bandhan" to "08-09 08-28 08-17",
            "Krishna Janmashtami" to "- 09-05 -",
            "Ganesh Chaturthi" to "08-27 09-15 09-04",
            "Navratri" to "09-23 10-11 10-01",
            "Durga Ashtami" to "09-30 10-19 10-08",
            "Dussehra" to "10-02 10-21 10-10",
            "Karwa Chauth" to "10-10 10-29 10-19",
            "Dhanteras" to "- 11-06 10-27",
            "Diwali" to "10-21 11-08 10-29",
            "Chhath Puja" to "10-28 11-16 11-04",
            "Tulsi Vivah" to "11-03 11-22 11-11",
        )),
    )

    @Test
    fun festivalsAreOnTheDaysPublishedForEachCity() {
        for (city in cities) {
            val all = festivals(city)
            for ((name, dates) in city.published) {
                for ((i, date) in dates.split(" ").withIndex()) {
                    if (date == "-") continue
                    val ours = all.filter { it.name == name }.map { text(it.date) }.filter { it.startsWith("${2025 + i}") }
                    assertEquals("${city.name} $name", listOf("${2025 + i}-$date"), ours)
                }
            }
        }
    }

    private val ujjain = City("Ujjain", "Asia/Kolkata", 23.1765, 75.7885)

    @Test
    fun indiaKeepsOneDateEverywhere() {
        val national = rows(festivals(ujjain))
        assertEquals(national, rows(festivals(City("Mumbai", "Asia/Kolkata", 19.08, 72.88))))
        assertEquals(national, rows(festivals(City("Guwahati", "Asia/Kolkata", 26.14, 91.74))))
    }

    @Test
    fun datesCorrectedForIndia() {
        val all = festivals(ujjain)
        fun dates(name: String) = all.filter { it.name == name }.map { text(it.date) }
        // Bhadra runs past midnight in 2026 and 2027, but only in 2026 does Purnima last long enough
        // the next day for the fire to wait.
        assertEquals(listOf("2025-03-14", "2026-03-04", "2027-03-22"), dates("Holi"))
        assertEquals(listOf("2025-08-08", "2026-08-28", "2027-08-13"), dates("Varalakshmi Vratam"))
        assertEquals(listOf("2025-05-26", "2026-05-16", "2027-06-04"), dates("Vat Savitri Vrat"))
        assertEquals(listOf("2025-06-10", "2026-06-29", "2027-06-18"), dates("Vat Savitri Purnima"))
        // In the Adhik Jyeshtha of 2026, and once.
        assertEquals(1, dates("Ganga Dussehra").count { it.startsWith("2026") })
        assertTrue("2026-05-25" in dates("Ganga Dussehra"))
        assertTrue("2027-09-04" in dates("Rishi Panchami"))
    }

    /** Every festival comes round in about a year, at every place: none is skipped, none comes twice. */
    @Test
    fun noFestivalIsEverMissing() {
        val everywhere = cities + ujjain + City("Kathmandu", "Asia/Kathmandu", 27.72, 85.32) +
            City("Honolulu", "Pacific/Honolulu", 21.31, -157.86) + City("Kiritimati", "Pacific/Kiritimati", 1.87, -157.47) +
            City("Reykjavik", "Atlantic/Reykjavik", 64.15, -21.94) + City("Tromso", "Europe/Oslo", 69.65, 18.96)
        for (city in everywhere) {
            festivals(city).filter { it.tradition != EkadashiTradition.VAISHNAVA }.groupBy { it.name }
                .filterKeys { it != "Padmini Ekadashi" && it != "Parama Ekadashi" }
                .forEach { (name, days) ->
                    assertTrue("${city.name} $name comes ${days.size} times", days.size in 2..4)
                    days.zipWithNext { one, next ->
                        val gap = round((next.date.time - one.date.time) / 86_400_000.0).toInt()
                        assertTrue("${city.name} $name: ${text(one.date)}, then ${text(next.date)}", gap in 340..395)
                    }
                }
        }
    }

    /** The same dates whichever clock the phone itself is on. */
    @Test
    fun aPlaceKeepsItsDatesFromAnyClock() {
        val newYork = cities.first()
        val lists = listOf("Asia/Kolkata", "America/New_York", "Pacific/Auckland").map {
            TimeZone.setDefault(TimeZone.getTimeZone(it))
            rows(festivals(newYork))
        }
        assertEquals(lists[0], lists[1])
        assertEquals(lists[0], lists[2])
    }

    /** Asked for a month at a time, as the calendar does, or a year at once. */
    @Test
    fun aMonthAtATimeGivesTheYear() {
        for (city in listOf(ujjain, cities.first())) {
            val months = (0..11).flatMap { month ->
                festivals(city, GregorianCalendar(2026, month, 1).time, GregorianCalendar(2026, month + 1, 0).time)
            }
            assertEquals(city.name, rows(festivals(city, date(2026, 1, 1), date(2026, 12, 31))), rows(months))
        }
    }
}
