package cn.xianyum.evreport.vehicle

/**
 * 把 autoservice Binder 原始返回值翻译成可空类型。
 *
 * Leopard 3 上观测到的 sentinel（与原项目一致）：
 * - 0x0000FFFF (65535)   = DEVICE_THE_FEATURE_LINK_ERROR（fid 与 CAN 链路未建立）
 * - 0x000FFFFF (1048575) = 20 位"未初始化"
 * - 0xFFFFD8E3 (-10013)  = transact 码错误
 * - 0xFFFFD8E5 (-10011)  = fid 不可写/方向错误
 * - 0xBF800000 = -1.0f   = float "未初始化"
 *
 * 注意：transact 7 返回 4 字节 IEEE 754 FLOAT（不是 double）。
 */
object SentinelDecoder {

    const val FEATURE_LINK_ERROR = 0x0000FFFF
    private const val NOT_INITIALIZED_20BIT = 0x000FFFFF
    private const val WRONG_TRANSACT = -10013
    private const val WRONG_DIRECTION = -10011

    fun decodeInt(raw: Int): Int? = when (raw) {
        FEATURE_LINK_ERROR,
        NOT_INITIALIZED_20BIT,
        WRONG_TRANSACT,
        WRONG_DIRECTION -> null
        else -> raw
    }

    fun decodeFloat(raw: Float): Float? = when {
        raw.isNaN() -> null
        raw.isInfinite() -> null
        raw == -1.0f -> null
        else -> raw
    }

    /** `service call autoservice 7 ...` 返回值是 IEEE 754 Float 的位模式。 */
    fun parseFloatFromShellInt(rawBits: Int): Float? =
        decodeFloat(java.lang.Float.intBitsToFloat(rawBits))
}
