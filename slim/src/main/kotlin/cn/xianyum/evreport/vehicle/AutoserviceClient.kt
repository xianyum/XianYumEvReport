package cn.xianyum.evreport.vehicle

import android.util.Log
import cn.xianyum.evreport.adb.AdbOnDeviceClient
import java.util.concurrent.ConcurrentHashMap

/**
 * 通过车载 ADB 只读访问系统 autoservice Binder。
 * 任何错误（sentinel、ADB 断开、解析失败）都返回 null，不向调用方抛异常。
 */
class AutoserviceClient(private val adb: AdbOnDeviceClient) {

    private val logThrottle = LogThrottle()

    /** 惰性重连 + 已知 fid 探测 autoservice 是否可用。 */
    suspend fun isAvailable(): Boolean {
        if (!adb.isConnected()) {
            val r = adb.connect()
            if (r.isFailure) {
                Log.w(TAG, "isAvailable: connect failed: ${r.exceptionOrNull()?.message}")
                return false
            }
        }
        getByField("soh")?.let { return true }
        getFloatByField("totalElecConsumption")?.let { return true }
        getFloatByField("soc")?.let { return true }
        Log.w(TAG, "isAvailable: all probe fids returned sentinel")
        return false
    }

    private suspend fun getByField(field: String): Int? =
        FidMap.byField[field]?.let { getInt(it.device, it.fid) }

    private suspend fun getFloatByField(field: String): Float? =
        FidMap.byField[field]?.let { getFloat(it.device, it.fid) }

    suspend fun getIntRaw(dev: Int, fid: Int): Int? {
        val cmd = "service call autoservice $TX_GET_INT i32 $dev i32 $fid"
        val raw = adb.exec(cmd) ?: return null
        val value = parseParcelInt(raw)
        if (value == null && logThrottle.shouldLog("parse:$dev:$fid")) {
            Log.w(TAG, "getInt($dev,$fid): parse failed: ${raw.take(160)}")
        }
        return value
    }

    suspend fun getInt(dev: Int, fid: Int): Int? =
        getIntRaw(dev, fid)?.let { SentinelDecoder.decodeInt(it) }

    suspend fun getFloat(dev: Int, fid: Int): Float? {
        val cmd = "service call autoservice $TX_GET_FLOAT i32 $dev i32 $fid"
        val raw = adb.exec(cmd) ?: return null
        val bits = parseParcelInt(raw)
        if (bits == null) {
            if (logThrottle.shouldLog("parseF:$dev:$fid")) {
                Log.w(TAG, "getFloat($dev,$fid): parse failed: ${raw.take(160)}")
            }
            return null
        }
        return SentinelDecoder.parseFloatFromShellInt(bits)
    }

    /**
     * `service call autoservice <tx> i32 <dev> i32 <fid>` 的 stdout 形如：
     * `Result: Parcel(00000000 0000005b '....[...')`，Parcel 后第一个 8 位十六进制串为返回值。
     * Android 14 会在括号后补空格/制表符。
     */
    private fun parseParcelInt(raw: String): Int? {
        val match = PARCEL_REGEX.find(raw) ?: return null
        return runCatching { match.groupValues[1].toLong(16).toInt() }.getOrNull()
    }

    private companion object {
        const val TAG = "AutoserviceClient"
        const val TX_GET_INT = 5
        const val TX_GET_FLOAT = 7
        val PARCEL_REGEX = Regex("""Parcel\(\s*00000000\s+([0-9a-fA-F]{8})""")
    }
}

/** 按 key 限流的日志开关：同一 key 在窗口内只打印一次。 */
internal class LogThrottle(private val windowMs: Long = 60_000L) {
    private val lastTs = ConcurrentHashMap<String, Long>()

    fun shouldLog(key: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val prev = lastTs[key]
        if (prev != null && nowMs - prev < windowMs) return false
        lastTs[key] = nowMs
        return true
    }
}
