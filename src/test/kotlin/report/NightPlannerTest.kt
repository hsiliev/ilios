package ilios.report

import ilios.db.Daily
import ilios.db.DischargeDays
import ilios.db.Intraday15
import ilios.db.Loc
import ilios.db.Locations
import ilios.db.Produced
import ilios.db.SolarToday
import ilios.db.Solax
import ilios.db.locOf
import ilios.solax.SolaxFixture
import ilios.solax.SolaxService
import ilios.weather.WeatherService
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import kotlinx.coroutines.runBlocking
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private const val END_SLOT = 71 // 05:55
private const val BUSY_SLOTS = 12

/**
 * `NightPlanner.check` end to end on a seeded database (UTC place, winter night zone 22:00-06:00): the stored plan and
 * how the night that has just ended moves the latest start of the charge.
 */
class NightPlannerTest : SolaxFixture() {
    private val planned = LocalDate.of(2026, 11, 15)
    private val yesterday = planned.minusDays(1)
    private val now = Instant.parse("2026-11-14T22:30:00Z")

    private fun slot(i: Int) = "%02d:%02d".format(i / 12, i % 12 * 5)

    /** A place at its 10 % reserve with a fresh reading and a week of history; [busyLastNight] fills yesterday. */
    private fun seed(busyLastNight: Boolean, control: Boolean = false, loc: Loc = place()): Loc {
        transaction {
            Locations.update({ Locations.id eq loc.id }) {
                it[reservedPct] = 10
                it[allowControl] = control
            }
            Solax.update({ Solax.locationId eq loc.id }) {
                it[pvKwp] = 5.0
                it[batteryDeviceKwh] = 10.0
                it[soc] = 10.0
                it[batteryReadAt] = now.toEpochMilli() - 5 * 60_000L
            }
        }
        seedWeather(loc.id)
        seedWeek(loc.id)
        seedYesterday(loc.id, busyLastNight)
        return locOf(transaction { Locations.selectAll().where { Locations.id eq loc.id }.single() })
    }

    private fun seedWeather(id: Long) = transaction {
        for (d in -4L..4L) {
            val day = yesterday.plusDays(d)
            Daily.insert {
                it[locationId] = id
                it[this.day] = day.toString()
                it[tMax] = 8.0
                it[tMin] = if (day == yesterday) {
                    3.6
                } else if (day == planned) {
                    3.5
                } else {
                    5.0
                }
                it[rainMm] = 0.0
                it[radiationMj] = 3.0
                it[fetchedAt] = 0L
            }
        }
        for (i in 0 until 96) {
            Intraday15.insert {
                it[locationId] = id
                it[day] = planned.toString()
                it[t] = "%02d:%02d".format(i / 4, i % 4 * 15)
                it[rainMm] = 0.0
                it[radiationWm2] = if (i in 40..60) 150.0 else 0.0
            }
        }
    }

    /** Eight finished days of 1 kW consumption whose nights charged at 1.9 kW. */
    private fun seedWeek(id: Long) = transaction {
        for (d in 1L..8L) {
            val day = yesterday.minusDays(d).toString()
            Produced.deleteWhere { Produced.locationId eq id and (Produced.day eq day) } // a sync may have stored it
            Produced.insert {
                it[locationId] = id
                it[this.day] = day
                it[kwh] = 3.0
                it[loadKwh] = 24.0
            }
            for (s in 0 until 288) {
                DischargeDays.insert {
                    it[locationId] = id
                    it[this.day] = day
                    it[t] = slot(s)
                    it[dischargeW] = 0.0
                    it[loadW] = 1000.0
                    it[chargeW] = if (s < END_SLOT) 1900.0 else 0.0
                }
            }
        }
    }

    /** Yesterday's night, only in solar_today: busy in its last hour when [busy]. */
    private fun seedYesterday(id: Long, busy: Boolean) = transaction {
        for (s in 0..END_SLOT) {
            val stopped = busy && s in END_SLOT - BUSY_SLOTS until END_SLOT
            SolarToday.insert {
                it[locationId] = id
                it[day] = yesterday.toString()
                it[t] = slot(s)
                it[pvW] = 0.0
                it[batW] = if (stopped) 0.0 else 1900.0
                it[gridW] = if (stopped) 7000.0 else 2900.0
            }
        }
    }

    private fun planner(svc: SolaxService = service { "" }.first) =
        NightPlanner(WeatherService(HttpClient(MockEngine { error("no network") })), svc)

    private fun plan(loc: Loc) = assertNotNull(nightPlans(loc.id)[planned])

    @Test
    fun aBatteryAtItsMinimumGetsAPlanForTheComingDayZone() = runBlocking {
        val loc = seed(busyLastNight = false)
        planner().check(loc, now)
        val p = plan(loc)
        assertEquals(10.0, p.socNow)
        assertEquals(100.0, p.targetSoc, "a day's load far above the battery gives a full battery")
        assertEquals(false, p.reached)
        assertEquals("06:00", p.stopBy)
        assertNotNull(p.startBy)
        assertNull(p.control, "management is off: nothing is sent")
    }

    @Test
    fun aBatteryAboveItsMinimumGetsNoPlan() = runBlocking {
        val loc = seed(busyLastNight = false)
        transaction { Solax.update({ Solax.locationId eq loc.id }) { it[soc] = 60.0 } }
        planner().check(loc, now)
        assertTrue(nightPlans(loc.id).isEmpty())
    }

    @Test
    fun theNightThatJustEndedMovesTheLatestStartEarlier() = runBlocking {
        val quiet = seed(busyLastNight = false).let { loc ->
            planner().check(loc, now)
            assertNotNull(plan(loc).startBy)
        }
        val busy = seed(busyLastNight = true).let { loc ->
            planner().check(loc, now)
            assertNotNull(plan(loc).startBy)
        }
        // 12 stopped slots of 5 minutes: about an hour earlier, at least half of it
        assertTrue(quiet - busy >= 30 * 60_000L, "quiet $quiet busy $busy")
    }

    @Test
    fun withManagementOnTheChargeIsStartedOnceAtThePlannedPower() = runBlocking {
        val (svc, seen) = service { req ->
            when {
                req.url.encodedPath.endsWith("/oauth/token") -> token
                req.url.encodedPath.endsWith("/page_plant_info") -> onePlant
                req.url.encodedPath.contains("inverter_vpp_mode") -> """{"code":10000,"result":{"status":3}}"""
                else -> other(req)
            }
        }
        val connected = place()
        svc.sync(connected, noon) // finds the plant and its inverter
        val loc = seed(busyLastNight = true, control = true, loc = connected)
        val late = now.plusSeconds(65 * 60) // 23:35, after the latest start of the charge: it starts at once
        transaction {
            Solax.update({ Solax.locationId eq loc.id }) { it[batteryReadAt] = late.toEpochMilli() - 5 * 60_000L }
        }

        planner(svc).check(loc, late)

        fun commands() = paths(seen, "positive_or_negative_mode")
        assertEquals(1, commands().size)
        assertTrue((commands().single().body as io.ktor.http.content.TextContent).text.contains("-2000"))
        val p = plan(loc)
        assertTrue(p.control!!.startsWith("Зареждане до 100%"), p.control)
        assertNotNull(p.chargeUntil)

        // the next reading finds the charge running: nothing is sent again
        transaction {
            Solax.update({ Solax.locationId eq loc.id }) {
                it[soc] = 12.0
                it[batteryReadAt] = late.toEpochMilli() + 60_000L
            }
        }
        planner(svc).check(loc, late.plusSeconds(5 * 60))
        assertEquals(1, commands().size, "a running charge is not re-sent")
    }
}
