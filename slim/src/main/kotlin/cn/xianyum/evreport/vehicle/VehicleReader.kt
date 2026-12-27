package cn.xianyum.evreport.vehicle

import kotlin.math.roundToInt

/**
 * 通过 ADB 逐条读取 autoservice，组装成 DiParsData 快照。
 * 简化自原项目 NativeParsReader 的 fetchViaAdb + assembleSnapshot
 * （保留混动字段与 EV/HYBRID 车型识别；去掉 helper 批读守护进程与多车型 fid 目录解析，
 * 使用编译期常量地址）。
 */
class VehicleReader(
    private val autoservice: AutoserviceClient,
    private val kindMonitor: VehicleKindMonitor,
) {

    data class Reading(
        val data: DiParsData,
        val extras: ChargingExtras?,
        val measuredAtMs: Long,
        val isHybrid: Boolean = false,
    )

    suspend fun fetch(): Reading? {
        if (!autoservice.isAvailable()) return null

        // 与原版一致：只有确认是混动车型后才额外读取混动字段
        kindMonitor.probeIfDue()
        val isHybrid = kindMonitor.kind == VehicleKind.HYBRID

        val decoded = HashMap<String, Any?>()
        for (entry in FidMap.pollEntries) {
            val value: Any? = when (entry.transact) {
                5 -> autoservice.getInt(entry.device, entry.fid)?.let { decodeTx5(entry, it) }
                7 -> readFloat(entry)
                else -> null
            }
            decoded[entry.field] = value
        }
        if (isHybrid) {
            for (entry in FidMap.hybridEntries) {
                val value: Any? = when (entry.transact) {
                    5 -> autoservice.getInt(entry.device, entry.fid)?.let { decodeTx5(entry, it) }
                    7 -> readFloat(entry)
                    else -> null
                }
                decoded[entry.field] = value
            }
        }

        val data = assemble(decoded) ?: return null
        val extras = if (data.chargeGunState in CHARGING_GUN_STATES) readChargingExtras() else null
        return Reading(
            data = data,
            extras = extras,
            measuredAtMs = System.currentTimeMillis(),
            isHybrid = isHybrid,
        )
    }

    private fun decodeTx5(entry: FidEntry, raw: Int): Any? = when (entry.decoder) {
        Decoder.INT_SCALED -> ParamDecoder.decodeScaled(raw, entry.scale)
        else -> ParamDecoder.decodeInt(raw, entry.decoder)
    }

    private suspend fun readFloat(entry: FidEntry): Double? {
        val f = autoservice.getFloat(entry.device, entry.fid) ?: return null
        return ParamDecoder.decodeFloat(f.toRawBits(), entry.decoder)
    }

    private suspend fun readChargingExtras(): ChargingExtras? {
        val sohEntry = FidMap.byField["soh"]
        val capEntry = FidMap.byField["chargingCapacity"]
        val soh = sohEntry?.let { e ->
            autoservice.getInt(e.device, e.fid)?.let { ParamDecoder.decodeInt(it, e.decoder) }
        }?.toDouble()
        val kwh = capEntry?.let { e ->
            autoservice.getFloat(e.device, e.fid)
                ?.let { ParamDecoder.decodeFloat(it.toRawBits(), e.decoder) }
        }
        if (soh == null && kwh == null) return null
        return ChargingExtras(sohPercent = soh, kwhCharged = kwh)
    }

    private fun assemble(decoded: Map<String, Any?>): DiParsData? {
        @Suppress("UNCHECKED_CAST")
        fun <T> field(name: String): T? = decoded[name] as? T

        val maxCellVoltage = field<Double>("maxCellVoltage")?.let { FieldGuards.double("maxCellVoltage", it) }
        val minCellVoltage = field<Double>("minCellVoltage")?.let { FieldGuards.double("minCellVoltage", it) }
        val voltage12v = field<Double>("voltage12v")?.let { FieldGuards.double("voltage12v", it) }

        val soc = field<Double>("soc")?.toInt()
        val mileage = field<Double>("mileage")
        // 存活判定：三个主信号全空 = autoservice 不可达或返回 sentinel，视为本次读取失败。
        if (soc == null && mileage == null && voltage12v == null) return null

        val maxBatTemp = field<Int>("maxBatTemp")
        val minBatTemp = field<Int>("minBatTemp")
        val avgBatTemp = when {
            maxBatTemp != null && minBatTemp != null -> ((maxBatTemp + minBatTemp) / 2.0).roundToInt()
            else -> maxBatTemp ?: minBatTemp
        }
        val hvVoltage = field<Int>("hvVoltage")?.let { FieldGuards.int("hvVoltage", it) }
        val hvCurrent = field<Double>("hvCurrent")

        return DiParsData(
            soc = soc,
            speed = field<Double>("speed")?.toInt(),
            mileage = mileage,
            power = field<Int>("power")?.toDouble(),
            chargeGunState = field<Int>("chargeGunState"),
            maxBatTemp = maxBatTemp,
            avgBatTemp = avgBatTemp,
            minBatTemp = minBatTemp,
            totalElecConsumption = field<Double>("totalElecConsumption"),
            batteryRemainKwh = field<Double>("batteryRemainKwh")?.let { FieldGuards.double("batteryRemainKwh", it) },
            voltage12v = voltage12v,
            maxCellVoltage = maxCellVoltage,
            minCellVoltage = minCellVoltage,
            exteriorTemp = field<Int>("exteriorTemp"),
            gear = field<Int>("gear"),
            powerState = field<Int>("powerState"),
            insideTemp = field<Int>("insideTemp"),
            acTemp = field<Int>("acTemp"),
            bmsState = field<Int>("bmsState"),
            tirePressFL = field<Int>("tirePressFL")?.let { FieldGuards.int("tirePressFL", it) },
            tirePressFR = field<Int>("tirePressFR")?.let { FieldGuards.int("tirePressFR", it) },
            tirePressRL = field<Int>("tirePressRL")?.let { FieldGuards.int("tirePressRL", it) },
            tirePressRR = field<Int>("tirePressRR")?.let { FieldGuards.int("tirePressRR", it) },
            hvVoltage = hvVoltage,
            hvCurrent = hvCurrent,
            batteryPowerW = FieldGuards.batteryPowerW(hvVoltage, hvCurrent),
            fuelPercent = field<Int>("fuelPercent"),
            fuelRangeKm = field<Int>("fuelRangeKm"),
            fuelTotalL = field<Double>("fuelTotalL"),
            mileageHevKm = field<Int>("mileageHevKm"),
            mileageEvKm = field<Int>("mileageEvKm"),
            engineRpm = field<Int>("engineRpm"),
            evRangeKm = field<Int>("evRangeKm"),
        )
    }

    companion object {
        /** 充电枪状态白名单：2=AC, 3=DC, 4=AC_DC, 5=VTOL。 */
        val CHARGING_GUN_STATES = setOf(2, 3, 4, 5)
    }
}
