package cn.xianyum.evreport.vehicle

data class FidEntry(
    val field: String,
    val device: Int,
    val fid: Int,
    /** 5 = getInt，7 = getFloat */
    val transact: Int,
    val decoder: Decoder,
    val scale: Double = 1.0,
)

/**
 * 字段读取表（Leopard 3 固件已验证的 autoservice 地址）。
 * 保留 Webhook 上报与发送节奏判定所需字段；完整 135 条见原项目 FidMap.kt。
 *
 * 注意：tx=5/7 均为只读事务，与 AdbOnDeviceClient 的只读屏障一致。
 */
object FidMap {

    /** 每个轮询 tick 都会读取的字段（24 条）。 */
    val pollEntries: List<FidEntry> = listOf(
        FidEntry("soc",                   1014, 1246777400,  7, Decoder.FLOAT_PERCENT),
        FidEntry("speed",                 1013, -1807745016, 7, Decoder.FLOAT_KW),
        FidEntry("mileage",               1014, 1246765072,  5, Decoder.INT_SCALED, scale = 0.1),
        FidEntry("power",                 1012, 339738656,   5, Decoder.INT_RAW),
        FidEntry("totalElecConsumption",  1014, 1032871984,  7, Decoder.FLOAT_KWH),
        FidEntry("batteryRemainKwh",      1005, 882901008,   7, Decoder.FLOAT_KWH),
        FidEntry("voltage12v",            1001, 1128267816,  7, Decoder.FLOAT_VOLT),
        FidEntry("maxCellVoltage",        1014, 1147142192,  5, Decoder.INT_SCALED, scale = 0.001),
        FidEntry("minCellVoltage",        1014, 1147142160,  5, Decoder.INT_SCALED, scale = 0.001),
        FidEntry("gear",                  1011, 555745336,   5, Decoder.INT_ENUM),
        FidEntry("chargeGunState",        1009, 876609586,   5, Decoder.INT_ENUM),
        FidEntry("bmsState",              1009, 876609560,   5, Decoder.INT_ENUM),
        FidEntry("acTemp",                1000, 1077936168,  5, Decoder.INT_TEMP_C),
        FidEntry("insideTemp",            1000, 1031798832,  5, Decoder.INT_TEMP_C),
        FidEntry("exteriorTemp",          1000, 1077936184,  5, Decoder.INT_TEMP_C),
        FidEntry("maxBatTemp",            1014, 1148190752,  5, Decoder.INT_TEMP_C_OFS40),
        FidEntry("minBatTemp",            1014, 1148190736,  5, Decoder.INT_TEMP_C_OFS40),
        FidEntry("tirePressFL",           1016, -1728052956, 5, Decoder.INT_KPA),
        FidEntry("tirePressFR",           1016, -1728052952, 5, Decoder.INT_KPA),
        FidEntry("tirePressRL",           1016, -1728052948, 5, Decoder.INT_KPA),
        FidEntry("tirePressRR",           1016, -1728052944, 5, Decoder.INT_KPA),
        FidEntry("powerState",            1023, 315621408,   5, Decoder.INT_ENUM),
        FidEntry("hvVoltage",             1009, 1145045000,  5, Decoder.INT_RAW),
        FidEntry("hvCurrent",             1009, 1145045016,  7, Decoder.FLOAT_AMP),
    )

    /** 仅在充电窗口额外读取的字段。 */
    val chargingEntries: List<FidEntry> = listOf(
        FidEntry("soh",               1014, 1145045032, 5, Decoder.INT_PERCENT),
        FidEntry("chargingCapacity",  1009, 666894360,  7, Decoder.FLOAT_KWH),
    )

    /**
     * 混动（DM-i/DM-p）专属字段：仅当 [VehicleKindMonitor] 确认为 HYBRID 后，每个 tick 才额外读取。
     * 纯电车型不读取这些地址，避免 EV 上无意义的值（如 fuelTotalL=0.0）进入上报。
     */
    val hybridEntries: List<FidEntry> = listOf(
        FidEntry("fuelPercent",   1014, 1246785600, 5, Decoder.INT_PERCENT),
        FidEntry("fuelRangeKm",   1014, 1246773304, 5, Decoder.INT_RANGE_KM),
        FidEntry("fuelTotalL",    1014, 1246760976, 7, Decoder.FLOAT_LITERS),
        FidEntry("mileageHevKm",  1014, 1246773264, 5, Decoder.INT_RAW),
        FidEntry("mileageEvKm",   1014, 1246773284, 5, Decoder.INT_RAW),
        FidEntry("engineRpm",     1012, 339738642,  5, Decoder.INT_RPM),
        FidEntry("evRangeKm",     1014, 1246765118, 5, Decoder.INT_RANGE_KM),
    )

    val byField: Map<String, FidEntry> =
        (pollEntries + chargingEntries + hybridEntries).associateBy { it.field }
}
