package cn.xianyum.evreport.vehicle

/**
 * 解码后读数的物理范围保护：sentinel 过滤会放行任意普通数字，这里再按物理包络裁剪，
 * 防止错位/异常读数进入上报数据。
 */
object FieldGuards {

    val RANGES: Map<String, IntRange> = mapOf(
        "hvVoltage" to 0..1000,
        // 胎压上限 600 kPa：Tyre 模块可能出现高字节被覆盖的坏值（1537 = 15.37 bar）
        "tirePressFL" to 0..600,
        "tirePressFR" to 0..600,
        "tirePressRL" to 0..600,
        "tirePressRR" to 0..600,
    )

    fun int(field: String, value: Int): Int? {
        val range = RANGES[field] ?: return value
        return value.takeIf { it in range }
    }

    fun double(field: String, value: Double): Double? = when (field) {
        // 单体电压按 mV 缩放为 V；低于此值说明 BMS 未上报
        "maxCellVoltage", "minCellVoltage" -> value.takeIf { it > 0.5 }
        "voltage12v" -> value.takeIf { it > 0.0 }
        // 混动会用 128.0 作为"剩余电量"占位值
        "batteryRemainKwh" -> value.takeIf { it in 0.0..200.0 && it != 128.0 }
        else -> value
    }

    /** 瞬时高压电池功率（W）：正=放电，负=充电；任一因子缺失返回 null。 */
    fun batteryPowerW(hvVoltage: Int?, hvCurrent: Double?): Double? =
        if (hvVoltage != null && hvCurrent != null) hvVoltage * hvCurrent else null
}
