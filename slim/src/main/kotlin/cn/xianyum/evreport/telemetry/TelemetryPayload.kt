package cn.xianyum.evreport.telemetry

import android.location.Location
import cn.xianyum.evreport.vehicle.ChargingExtras
import cn.xianyum.evreport.vehicle.DiParsData
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.round

/**
 * 组装 Webhook JSON（字段与单位沿用原项目发给 ABRP / Webhook 的格式）。
 * 没有数据或不适用的字段直接省略。
 */
object TelemetryPayload {

    private const val POWER_MIN_KW = -300.0
    private const val POWER_MAX_KW = 500.0
    private const val HV_VOLT_MIN = 200
    private const val HV_VOLT_MAX = 900
    private const val HV_AMP_MAX = 2000.0
    private const val HVAC_SETPOINT_MIN = 15
    private const val HVAC_SETPOINT_MAX = 32
    private const val MAX_AUX_VOLTAGE = 20.0
    private const val MAX_FUEL_PERCENT = 100
    private const val MAX_RANGE_KM = 2000
    private const val MAX_ENGINE_RPM = 10000
    private val DCFC_GUN_STATES = setOf(3, 4, 5)

    fun build(
        data: DiParsData,
        capacityKwh: Double,
        carModel: String?,
        extras: ChargingExtras?,
        location: Location?,
        sampleTimeMs: Long,
        hybrid: Boolean = false,
    ): JSONObject? {
        // SOC 是唯一必需字段：没有 SOC 就不发送
        val soc = data.soc ?: return null

        val telemetry = JSONObject()
        telemetry.put("utc", sampleTimeMs / 1000L)
        telemetry.put("soc", soc)
        data.speed?.let { telemetry.put("speed", it) }

        val isChargingNow = data.chargeGunState in CHARGING_GUN_STATES
        val hvVolt = data.hvVoltage?.takeIf { it in HV_VOLT_MIN..HV_VOLT_MAX }
        val hvAmp = data.hvCurrent?.takeIf { it.isFinite() && abs(it) <= HV_AMP_MAX }
        // 充电时用 V×A 算入网功率（负值）；否则用车辆自身功率；都无数据时兜底 0.0
        val chargePowerKw = if (isChargingNow && hvVolt != null && hvAmp != null) {
            -(abs(hvVolt * hvAmp) / 1000.0).let { kw -> round(kw * 10) / 10 }
        } else null
        val sanePower = data.power?.takeIf { it in POWER_MIN_KW..POWER_MAX_KW }
        // 原版行为：混动车只用电池包 V×A 作为功率，不采用发动机/电机 ENG_POW
        val hybridPowerKw = if (hybrid && hvVolt != null && hvAmp != null) {
            (hvVolt * hvAmp / 1000.0).let { kw -> round(kw * 10) / 10 }
        } else null
        val powerKw = if (hybrid) {
            chargePowerKw ?: hybridPowerKw ?: 0.0
        } else {
            chargePowerKw ?: sanePower ?: 0.0
        }
        telemetry.put("power", powerKw)

        hvVolt?.let { telemetry.put("voltage", it) }
        hvAmp?.let { telemetry.put("current", it) }
        data.acTemp?.takeIf { it in HVAC_SETPOINT_MIN..HVAC_SETPOINT_MAX }
            ?.let { telemetry.put("hvac_setpoint", it) }
        data.avgBatTemp?.let { telemetry.put("batt_temp", it) }
        data.exteriorTemp?.let { telemetry.put("ext_temp", it) }
        telemetry.put("capacity", capacityKwh)
        data.mileage?.let { telemetry.put("odometer", it) }
        data.insideTemp?.let { telemetry.put("cabin_temp", it) }
        data.tirePressFL?.let { telemetry.put("tire_pressure_fl", it) }
        data.tirePressFR?.let { telemetry.put("tire_pressure_fr", it) }
        data.tirePressRL?.let { telemetry.put("tire_pressure_rl", it) }
        data.tirePressRR?.let { telemetry.put("tire_pressure_rr", it) }
        telemetry.put("is_charging", if (isChargingNow) 1 else 0)
        data.gear?.let { telemetry.put("is_parked", if (it == 1) 1 else 0) }
        data.chargeGunState?.let { telemetry.put("is_dcfc", if (it in DCFC_GUN_STATES) 1 else 0) }

        extras?.let { e ->
            e.sohPercent?.takeIf { it in 0.0..100.0 }?.let { telemetry.put("soh", it) }
            e.kwhCharged?.takeIf { it >= 0.0 }?.let { telemetry.put("kwh_charged", it) }
        }
        carModel?.trim()?.takeIf { it.isNotEmpty() }?.let { telemetry.put("plate", it) }
        // 12V 蓄电池电压：保留两位小数（fid 为 float，14.0V 会读到 14.000000953）
        data.voltage12v?.takeIf { it > 0.0 && it <= MAX_AUX_VOLTAGE }
            ?.let { telemetry.put("aux_voltage", round(it * 100) / 100.0) }

        // 混动专属字段（与原版 WebhookHybridFields 一致，纯电车型这些字段为 null 不会出现）
        data.fuelPercent?.takeIf { it in 0..MAX_FUEL_PERCENT }
            ?.let { telemetry.put("fuel_percent", it) }
        data.fuelRangeKm?.takeIf { it in 0..MAX_RANGE_KM }
            ?.let { telemetry.put("fuel_range_km", it) }
        data.fuelTotalL?.takeIf { it.isFinite() && it >= 0.0 }
            ?.let { telemetry.put("fuel_total_l", it) }
        data.evRangeKm?.takeIf { it in 0..MAX_RANGE_KM }
            ?.let { telemetry.put("ev_range_km", it) }
        data.mileageHevKm?.takeIf { it >= 0 }
            ?.let { telemetry.put("odometer_hev_km", it) }
        data.mileageEvKm?.takeIf { it >= 0 }
            ?.let { telemetry.put("odometer_ev_km", it) }
        data.engineRpm?.takeIf { it in 0..MAX_ENGINE_RPM }
            ?.let { telemetry.put("engine_rpm", it) }

        if (location != null) {
            telemetry.put("lat", location.latitude)
            telemetry.put("lon", location.longitude)
            if (location.hasBearing()) telemetry.put("heading", location.bearing.toDouble())
        }
        return telemetry
    }

    /** 与 WebhookTelemetryClient 的充电枪枚举一致（与 vehicle.VehicleReader 保持一致）。 */
    private val CHARGING_GUN_STATES = setOf(2, 3, 4, 5)
}
