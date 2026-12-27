package cn.xianyum.evreport.vehicle

/** 一次轮询得到的车辆快照（保留 Webhook 上报与发送节奏判定用到的字段）。 */
data class DiParsData(
    val soc: Int?,
    val speed: Int?,
    val mileage: Double?,
    val power: Double?,
    val chargeGunState: Int?,
    val maxBatTemp: Int?,
    val avgBatTemp: Int?,
    val minBatTemp: Int?,
    val totalElecConsumption: Double?,
    val batteryRemainKwh: Double?,
    val voltage12v: Double?,
    val maxCellVoltage: Double?,
    val minCellVoltage: Double?,
    val exteriorTemp: Int?,
    /** 1=P, 2=R, 3=N, 4=D */
    val gear: Int?,
    /** 0=OFF, 1=ON, 2=DRIVE */
    val powerState: Int?,
    val insideTemp: Int?,
    val acTemp: Int?,
    val bmsState: Int?,
    val tirePressFL: Int?,
    val tirePressFR: Int?,
    val tirePressRL: Int?,
    val tirePressRR: Int?,
    val hvVoltage: Int?,
    val hvCurrent: Double?,
    val batteryPowerW: Double?,
    /** 以下仅混动车型（DM-i/DM-p）有值，纯电车型为 null。 */
    val fuelPercent: Int? = null,
    val fuelRangeKm: Int? = null,
    val fuelTotalL: Double? = null,
    val mileageHevKm: Int? = null,
    val mileageEvKm: Int? = null,
    val engineRpm: Int? = null,
    val evRangeKm: Int? = null,
)

/** 充电窗口下额外读取的健康度与本次充电量。 */
data class ChargingExtras(
    val sohPercent: Double?,
    val kwhCharged: Double?,
)
