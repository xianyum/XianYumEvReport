package cn.xianyum.evreport.vehicle

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import kotlinx.coroutines.CancellationException

/** 车辆动力类型；UNKNOWN 按 EV 处理。 */
enum class VehicleKind { EV, HYBRID, UNKNOWN }

/**
 * 单次读取三字判定车型，规则与原项目 VehicleKindDetector 一致：
 * - 纯电：HEV 里程为 20 位未初始化 1048575，且油量返回 255；
 * - 混动：HEV 里程非 1048575，且油量在 0..100；
 * - 其余（含任一读取失败）为 UNKNOWN。
 */
object VehicleKindDetector {
    const val DEV = 1014
    const val MILEAGE_HEV_FID = 1246773264
    const val MILEAGE_EV_FID = 1246773284
    const val FUEL_PERCENT_FID = 1246785600
    private const val MILEAGE_ABSENT = 1048575
    private const val FUEL_ABSENT = 255
    private val FUEL_RANGE = 0..100

    fun classify(hev: Int?, ev: Int?, fuel: Int?): VehicleKind = when {
        hev == null || ev == null || fuel == null -> VehicleKind.UNKNOWN
        hev == MILEAGE_ABSENT && fuel == FUEL_ABSENT -> VehicleKind.EV
        hev != MILEAGE_ABSENT && fuel in FUEL_RANGE -> VehicleKind.HYBRID
        else -> VehicleKind.UNKNOWN
    }

    /** 原始 word 归一化：保留 20 位未初始化标记 1048575（EV 判据），其余走 sentinel 过滤。 */
    fun word(raw: Int?): Int? = raw?.let {
        if (it == MILEAGE_ABSENT) it else SentinelDecoder.decodeInt(it)
    }
}

/**
 * 车型识别（移植自原项目 VehicleKindMonitor 的 ADB 直读路径）：
 * - 启动先读本地缓存；未确认时最多每 10 秒读 3 条原始 fid，连续两次结果一致才确认；
 * - 确认后缓存，24 小时后重新校验；
 * - 每轮最多探测 10 次，未确认则 24 小时后再试，避免异常环境下持续增加 ADB 请求。
 */
class VehicleKindMonitor(
    context: Context,
    private val autoservice: AutoserviceClient,
) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    @Volatile
    var kind: VehicleKind = loadCachedKind()
        private set

    @Volatile
    private var confirmedAtMs: Long = prefs.getLong(KEY_CONFIRMED_AT, 0L)

    private val lock = Any()
    private var pendingKind: VehicleKind? = null
    private var pendingSinceMs: Long = 0L
    private var attemptsInRound = 0
    private var lastAttemptAtMs: Long = 0L
    private var roundStartedAtMs: Long = 0L
    private var roundDone = false
    private var inFlight = false

    /** 到点才探测；可在每个 poll tick 调用，内部自行节流。 */
    suspend fun probeIfDue() {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (inFlight) return
            val cached = kind
            if (cached != VehicleKind.UNKNOWN && now - confirmedAtMs < RECHECK_MS) return
            if (roundDone) {
                if (now - roundStartedAtMs < RECHECK_MS) return
                startRound(now)
            } else if (attemptsInRound == 0) {
                startRound(now)
            }
            if (attemptsInRound > 0 && now - lastAttemptAtMs < CONFIRM_MIN_GAP_MS) return
            attemptsInRound++
            lastAttemptAtMs = now
            inFlight = true
        }
        try {
            val hev = VehicleKindDetector.word(
                autoservice.getIntRaw(VehicleKindDetector.DEV, VehicleKindDetector.MILEAGE_HEV_FID)
            )
            val ev = VehicleKindDetector.word(
                autoservice.getIntRaw(VehicleKindDetector.DEV, VehicleKindDetector.MILEAGE_EV_FID)
            )
            val fuel = VehicleKindDetector.word(
                autoservice.getIntRaw(VehicleKindDetector.DEV, VehicleKindDetector.FUEL_PERCENT_FID)
            )
            val read = VehicleKindDetector.classify(hev, ev, fuel)
            val confirmed = synchronized(lock) { confirm(read, now) }
            Log.i(TAG, "probe read=$read confirmed=$confirmed cached=$kind")
            if (confirmed != null) {
                kind = confirmed
                confirmedAtMs = now
                prefs.edit()
                    .putString(KEY_KIND, confirmed.name)
                    .putLong(KEY_CONFIRMED_AT, now)
                    .apply()
                synchronized(lock) { roundDone = true }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "probe failed: ${e.message}")
        } finally {
            synchronized(lock) {
                inFlight = false
                if (attemptsInRound >= MAX_ATTEMPTS) roundDone = true
            }
        }
    }

    private fun startRound(now: Long) {
        attemptsInRound = 0
        lastAttemptAtMs = 0L
        roundStartedAtMs = now
        roundDone = false
        pendingKind = null
        pendingSinceMs = 0L
    }

    /** 两次相同结果且间隔 >= 10s 才确认；UNKNOWN 不计入也不重置。 */
    private fun confirm(read: VehicleKind, now: Long): VehicleKind? {
        if (read == VehicleKind.UNKNOWN) return null
        if (read != pendingKind) {
            pendingKind = read
            pendingSinceMs = now
            return null
        }
        if (now - pendingSinceMs < CONFIRM_MIN_GAP_MS) return null
        pendingKind = null
        return read
    }

    private fun loadCachedKind(): VehicleKind {
        val name = prefs.getString(KEY_KIND, null) ?: return VehicleKind.UNKNOWN
        return VehicleKind.entries.firstOrNull { it.name == name && it != VehicleKind.UNKNOWN }
            ?: VehicleKind.UNKNOWN
    }

    companion object {
        private const val TAG = "VehicleKind"
        private const val PREFS_NAME = "vehicle_kind"
        private const val KEY_KIND = "kind"
        private const val KEY_CONFIRMED_AT = "confirmed_at"
        private const val CONFIRM_MIN_GAP_MS = 10_000L
        private const val RECHECK_MS = 24 * 60 * 60 * 1000L
        private const val MAX_ATTEMPTS = 10
    }
}
