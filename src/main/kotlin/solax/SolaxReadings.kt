package ilios.solax

import ilios.db.BatteryDays
import ilios.db.DischargeDays
import ilios.db.Produced
import ilios.db.SolarToday
import ilios.report.ChargePoint
import ilios.report.DischargePoint
import ilios.report.LoadPoint
import ilios.report.TodayPoint
import ilios.report.slotOf
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.time.LocalDate

/**
 * What SolaX measured, as stored for the report: production, consumption, battery history and today's 5-minute
 * points.
 */
object SolaxReadings {
    fun produced(locationId: Long): Map<LocalDate, Double> = transaction {
        Produced.selectAll().where { Produced.locationId eq locationId and (Produced.bad eq false) }.associate {
            LocalDate.parse(it[Produced.day]) to
                it[Produced.kwh]
        }
    }

    /**
     * Days whose SolaX production was impossible for the panels (kWh as returned), shown on the chart as bad cloud
     * data.
     */
    fun badProduced(locationId: Long): Map<LocalDate, Double> = transaction {
        Produced.selectAll().where { Produced.locationId eq locationId and (Produced.bad eq true) }.associate {
            LocalDate.parse(it[Produced.day]) to
                it[Produced.kwh]
        }
    }

    /**
     * Inverter AC output per day (the SolaX app's "Inverter Output"); unlike [produced] it includes battery discharge
     * and excludes PV energy stored in the battery.
     */
    fun producedAc(locationId: Long): Map<LocalDate, Double> = transaction {
        Produced.selectAll().where { Produced.locationId eq locationId }
            .mapNotNull { r -> r[Produced.acKwh]?.let { LocalDate.parse(r[Produced.day]) to it } }
            .toMap()
    }

    /** The home's total consumption per day (heat pump included), as SolaX reports it. */
    fun consumption(locationId: Long): Map<LocalDate, Double> = transaction {
        Produced.selectAll().where { Produced.locationId eq locationId }
            .mapNotNull { r -> r[Produced.loadKwh]?.let { LocalDate.parse(r[Produced.day]) to it } }
            .toMap()
    }

    /**
     * The stored consumption and grid power (W) per 5-minute step of one finished day (last week and this week are
     * kept).
     */
    fun loadDay(locationId: Long, day: LocalDate): List<LoadPoint> = transaction {
        DischargeDays.selectAll().where {
            DischargeDays.locationId eq locationId and
                (DischargeDays.day eq day.toString())
        }
            .orderBy(DischargeDays.t)
            .map {
                LoadPoint(
                    it[DischargeDays.t],
                    it[DischargeDays.dischargeW],
                    it[DischargeDays.loadW],
                    it[DischargeDays.gridW],
                )
            }
    }

    /** Mean battery discharge power (W) per 5-minute step of the day over the cached past days. */
    fun dischargeProfile(locationId: Long, today: LocalDate): List<DischargePoint> = transaction {
        val from = today.minusDays(DISCHARGE_DAYS.toLong()).toString()
        DischargeDays.selectAll().where {
            DischargeDays.locationId eq locationId and
                (DischargeDays.day greaterEq from) and
                (DischargeDays.day less today.toString())
        }
            .map { it[DischargeDays.t] to it[DischargeDays.dischargeW] }
            .groupBy({ it.first }, { it.second })
            .toSortedMap()
            .map { (t, w) -> DischargePoint(t, w.average()) }
    }

    /**
     * The consumption (W) per 5-minute slot of each of the last [DISCHARGE_DAYS] finished days that have consumption
     * data, oldest first.
     */
    fun loadDays(locationId: Long, today: LocalDate): List<Map<String, Double>> =
        loadByDay(locationId, today).values.toList()

    /** The same consumption keyed by day, oldest first. */
    fun loadByDay(locationId: Long, today: LocalDate): Map<LocalDate, Map<String, Double>> = transaction {
        val from = today.minusDays(DISCHARGE_DAYS.toLong()).toString()
        DischargeDays.selectAll().where {
            DischargeDays.locationId eq locationId and
                (DischargeDays.day greaterEq from) and
                (DischargeDays.day less today.toString()) and
                DischargeDays.loadW.isNotNull()
        }
            .groupBy({
                it[DischargeDays.day]
            }, { it[DischargeDays.t] to it[DischargeDays.loadW]!! })
            .toSortedMap()
            .map { (day, points) -> LocalDate.parse(day) to points.toMap() }
            .toMap()
    }

    /** The stored 5-minute battery charge and charging power of the past days, for measuring the efficiency. */
    fun chargePoints(locationId: Long): List<ChargePoint> = transaction {
        DischargeDays.selectAll().where { DischargeDays.locationId eq locationId and DischargeDays.soc.isNotNull() }
            .map {
                ChargePoint(
                    LocalDate.parse(it[DischargeDays.day]),
                    it[DischargeDays.t],
                    it[DischargeDays.soc],
                    it[DischargeDays.chargeW],
                )
            }
    }

    /** The highest battery charge (%) each past day reached, where SolaX's history was fetched. */
    fun batteryDays(locationId: Long): Map<LocalDate, Double> = transaction {
        BatteryDays.selectAll().where { BatteryDays.locationId eq locationId }.associate {
            LocalDate.parse(it[BatteryDays.day]) to
                it[BatteryDays.maxSoc]
        }
    }

    /** Today's cached 5-minute battery charge and panel power. */
    fun today(locationId: Long, day: LocalDate): List<TodayPoint> = transaction {
        SolarToday.selectAll().where { SolarToday.locationId eq locationId and (SolarToday.day eq day.toString()) }
            .orderBy(SolarToday.t)
            .map {
                TodayPoint(
                    it[SolarToday.t],
                    it[SolarToday.soc],
                    it[SolarToday.pvW],
                    it[SolarToday.batW],
                    it[SolarToday.gridW],
                )
            }
    }
}

/**
 * Every stored finished day's 5-minute consumption and charging power, oldest first: the history the charge stops are
 * worked out from (the whole retention of `discharge_days`, not only the days of the discharge profile). Yesterday and
 * today are not in it yet (`dischargeHistoryIfDue` fetches finished days later), but their rows are in `solar_today`:
 * such a day is added from there when it has reached slot [endSlot], so a night that has just ended (the most
 * informative one for the coming night) counts at once.
 */
fun slotsByDay(locationId: Long, today: LocalDate, endSlot: Int): Map<LocalDate, Map<String, LoadSlot>> {
    val stored = storedSlotsByDay(locationId, today)
    val recent = listOf(today.minusDays(1), today).filter { it !in stored }
        .mapNotNull { day -> recentSlots(locationId, day, endSlot)?.let { day to it } }
    return stored + recent
}

/** The day's slots from `solar_today` (load = panels − battery charge + grid import); null before [endSlot]. */
private fun recentSlots(locationId: Long, day: LocalDate, endSlot: Int): Map<String, LoadSlot>? {
    val points = SolaxReadings.today(locationId, day)
    if (points.none { slotOf(it.t) >= endSlot }) return null
    return points.associate {
        val charge = it.batW ?: 0.0
        it.t to LoadSlot(((it.pvW ?: 0.0) - charge + (it.gridW ?: 0.0)).coerceAtLeast(0.0), charge.coerceAtLeast(0.0))
    }
}

private fun storedSlotsByDay(locationId: Long, today: LocalDate): Map<LocalDate, Map<String, LoadSlot>> = transaction {
    DischargeDays.selectAll().where {
        DischargeDays.locationId eq locationId and
            (DischargeDays.day less today.toString()) and
            DischargeDays.loadW.isNotNull()
    }
        .groupBy({
            it[DischargeDays.day]
        }, { it[DischargeDays.t] to LoadSlot(it[DischargeDays.loadW]!!, it[DischargeDays.chargeW] ?: 0.0) })
        .toSortedMap()
        .map { (day, points) -> LocalDate.parse(day) to points.toMap() }
        .toMap()
}
