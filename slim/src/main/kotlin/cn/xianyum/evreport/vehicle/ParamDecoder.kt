package cn.xianyum.evreport.vehicle

/** 字段解码方式（覆盖 Webhook 上报字段用到的类型）。 */
enum class Decoder {
    INT_RAW,
    INT_SCALED,
    INT_PERCENT,
    INT_ENUM,
    INT_TEMP_C,
    /** 电池温度 fid（dev=1014）用 -40 偏移编码。 */
    INT_TEMP_C_OFS40,
    INT_KPA,
    FLOAT_VOLT,
    FLOAT_PERCENT,
    FLOAT_KW,
    FLOAT_KWH,
    FLOAT_AMP,
    /** 续航 km；纯电车型在燃油续航上返回 2046 表示无值。 */
    INT_RANGE_KM,
    /** 发动机转速；纯电车型返回 8191 表示无发动机。 */
    INT_RPM,
    /** 升；0 是真实读数（尚未耗油的 DM-i），负值与浮点 sentinel 视为无值。 */
    FLOAT_LITERS,
}

object ParamDecoder {

    fun decodeInt(rawInt: Int, decoder: Decoder): Int? {
        val cleaned = SentinelDecoder.decodeInt(rawInt) ?: return null
        return when (decoder) {
            Decoder.INT_RAW, Decoder.INT_ENUM, Decoder.INT_KPA -> cleaned
            Decoder.INT_PERCENT -> cleaned.takeIf { it in 0..100 }
            Decoder.INT_TEMP_C -> cleaned.takeIf { it in -50..80 }
            Decoder.INT_TEMP_C_OFS40 -> (cleaned - 40).takeIf { it in -50..80 }
            Decoder.INT_RANGE_KM -> cleaned.takeIf { it != RANGE_ABSENT }
            Decoder.INT_RPM -> cleaned.takeIf { it != RPM_ABSENT }
            else -> null
        }
    }

    fun decodeScaled(rawInt: Int, scale: Double): Double? {
        val cleaned = SentinelDecoder.decodeInt(rawInt) ?: return null
        return cleaned * scale
    }

    fun decodeFloat(rawInt: Int, decoder: Decoder): Double? = when (decoder) {
        Decoder.FLOAT_VOLT, Decoder.FLOAT_PERCENT,
        Decoder.FLOAT_KW, Decoder.FLOAT_KWH, Decoder.FLOAT_AMP -> {
            val f = SentinelDecoder.parseFloatFromShellInt(rawInt) ?: return null
            f.toDouble()
        }
        Decoder.FLOAT_LITERS -> {
            val f = SentinelDecoder.parseFloatFromShellInt(rawInt) ?: return null
            val d = f.toDouble()
            when {
                d < 0.0 -> null
                d == 0.0 -> 0.0
                else -> d
            }
        }
        else -> null
    }

    private const val RANGE_ABSENT = 2046
    private const val RPM_ABSENT = 8191
}
