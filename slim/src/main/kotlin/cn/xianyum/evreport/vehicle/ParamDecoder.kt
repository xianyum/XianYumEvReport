package cn.xianyum.evreport.vehicle

/** 精简后的字段解码方式（只保留 Webhook 上报字段用到的类型）。 */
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
}

object ParamDecoder {

    fun decodeInt(rawInt: Int, decoder: Decoder): Int? {
        val cleaned = SentinelDecoder.decodeInt(rawInt) ?: return null
        return when (decoder) {
            Decoder.INT_RAW, Decoder.INT_ENUM, Decoder.INT_KPA -> cleaned
            Decoder.INT_PERCENT -> cleaned.takeIf { it in 0..100 }
            Decoder.INT_TEMP_C -> cleaned.takeIf { it in -50..80 }
            Decoder.INT_TEMP_C_OFS40 -> (cleaned - 40).takeIf { it in -50..80 }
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
        else -> null
    }
}
