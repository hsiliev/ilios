package ilios.solax

import ilios.db.DischargeDays
import ilios.db.SolarToday
import ilios.report.chargeStops
import ilios.report.slotName
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

private const val END_SLOT = 71 // 05:55

/** `slotsByDay` adds the days not yet in `discharge_days` from `solar_today`. */
class RecentNightsTest : SolaxFixture() {
    private val thisDay = LocalDate.of(2026, 11, 15)

    private fun stored(id: Long, day: LocalDate) = transaction {
        DischargeDays.insert {
            it[locationId] = id
            it[this.day] = day.toString()
            it[t] = "00:00"
            it[dischargeW] = 0.0
            it[loadW] = 500.0
            it[chargeW] = 0.0
        }
    }

    private fun recent(id: Long, day: LocalDate, t: String, pv: Double?, bat: Double?, grid: Double?) = transaction {
        SolarToday.insert {
            it[locationId] = id
            it[this.day] = day.toString()
            it[this.t] = t
            it[pvW] = pv
            it[batW] = bat
            it[gridW] = grid
        }
    }

    @Test
    fun aFinishedNightInSolarTodayCountsWithLoadFromThePowerBalance() {
        val loc = place()
        val yesterday = thisDay.minusDays(1)
        stored(loc.id, yesterday.minusDays(1))
        recent(loc.id, yesterday, "00:05", 0.0, 1945.0, 2640.0) // charging: house 695 W
        recent(loc.id, yesterday, "00:35", 0.0, -23.0, 6086.0) // charge paused: house 6109 W
        recent(loc.id, yesterday, "05:55", null, null, null)

        val days = slotsByDay(loc.id, thisDay, END_SLOT)

        assertEquals(listOf(yesterday.minusDays(1), yesterday), days.keys.toList())
        val night = days.getValue(yesterday)
        assertEquals(695.0, night.getValue("00:05").loadW, 0.001)
        assertEquals(1945.0, night.getValue("00:05").chargeW)
        assertEquals(6109.0, night.getValue("00:35").loadW, 0.001)
        assertEquals(0.0, night.getValue("00:35").chargeW)
    }

    @Test
    fun aNightThatHasNotReachedTheChargeEndIsLeftOut() {
        val loc = place()
        stored(loc.id, thisDay.minusDays(1))
        recent(loc.id, thisDay, "00:05", 0.0, 1945.0, 2640.0)
        recent(loc.id, thisDay, "03:00", 0.0, 1940.0, 2450.0)

        assertFalse(slotsByDay(loc.id, thisDay, END_SLOT).containsKey(thisDay))
    }

    @Test
    fun aStoredDayIsNotReplacedByItsSolarTodayRows() {
        val loc = place()
        val yesterday = thisDay.minusDays(1)
        stored(loc.id, yesterday)
        recent(loc.id, yesterday, "05:55", 0.0, 0.0, 9999.0)

        val day = assertNotNull(slotsByDay(loc.id, thisDay, END_SLOT)[yesterday])
        assertEquals(500.0, day.getValue("00:00").loadW)
        assertTrue("05:55" !in day)
    }

    @Test
    fun theNightThatJustEndedMakesTheCoordinatedStopsLonger() {
        val loc = place()
        val yesterday = thisDay.minusDays(1)
        for (back in 1L..5L) { // quiet nights that charge all the way, 5 °C
            val day = yesterday.minusDays(back)
            transaction {
                for (s in 0 until END_SLOT) {
                    DischargeDays.insert {
                        it[locationId] = loc.id
                        it[this.day] = day.toString()
                        it[t] = slotName(s)
                        it[dischargeW] = 0.0
                        it[loadW] = 1000.0
                        it[chargeW] = 1900.0
                    }
                }
            }
        }
        for (s in 0..END_SLOT) { // yesterday: busy in the last hour, only in solar_today, 3.6 °C
            val busy = s in END_SLOT - 12 until END_SLOT
            recent(loc.id, yesterday, slotName(s), 0.0, if (busy) 0.0 else 1900.0, if (busy) 7000.0 else 2900.0)
        }
        val temps = (1L..5L).associate { yesterday.minusDays(it) to 5.0 } + (yesterday to 3.6)

        fun slots(history: Map<LocalDate, Map<String, LoadSlot>>) =
            chargeStops(history, END_SLOT, temps, 3.5, 2000).slots(2.0, 2000.0, 1.0)

        assertTrue(slots(slotsByDay(loc.id, thisDay, END_SLOT)) > 24.0, "the busy night is replayed")
        assertTrue(slots(slotsByDay(loc.id, thisDay, END_SLOT + 100)) < 16.0, "without it a quiet night is used")
    }
}
