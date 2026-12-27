package cn.xianyum.evreport.adb

import android.content.Context
import android.content.SharedPreferences
import android.os.SystemClock

/**
 * 「重启后自动恢复 ADB」的持久化状态：固定开启（不可从设置页关闭），
 * 以及最近一次写入 `adb_wifi_enabled` 的记录。
 *
 * 写入记录必须持久化：服务重启远比 10 分钟冷却频繁，否则每次重启都会在未授权的网络上
 * 再弹一次系统弹窗。
 */
interface AdbRestorePreferences {
    fun isEnabled(): Boolean

    /** 最近一次写入 enable 的网络标识（BSSID/SSID），没有则为 null。 */
    fun lastWriteNetwork(): String?

    /** 最近一次写入的时间戳（wall clock ms），没有则为 0。 */
    fun lastWriteAtMs(): Long

    /** 写入时的 `Settings.Global.BOOT_COUNT`，未知时为 [UNKNOWN_BOOT_COUNT]。 */
    fun lastWriteBootCount(): Int = UNKNOWN_BOOT_COUNT

    fun recordWrite(network: String?, atMs: Long)

    /** 连同 boot count 一起记录，冷重启后自动重置冷却。 */
    fun recordWrite(network: String?, atMs: Long, bootCount: Int) {
        recordWrite(network, atMs)
    }

    /** `writeAdbWifiEnabled(1)` 被系统拒绝时回滚写入记录。 */
    fun restoreWrite(network: String?, atMs: Long, bootCount: Int) {
        recordWrite(network, atMs, bootCount)
    }

    /** 同一 boot 内的写入是否仍在 [windowMs] 冷却期内。 */
    fun hasRecentWrite(
        nowWallMs: Long,
        currentBootCount: Int = UNKNOWN_BOOT_COUNT,
        windowMs: Long = AdbRestoreManager.WRITE_COOLDOWN_MS,
    ): Boolean {
        val at = lastWriteAtMs()
        if (at <= 0L) return false
        if (!AdbRestorePreferencesImpl.isSameBoot(currentBootCount, lastWriteBootCount())) return false
        return (nowWallMs - at) in 0L until windowMs
    }

    companion object {
        const val UNKNOWN_BOOT_COUNT = -1
    }
}

/** SharedPreferences 实现，文件 "adb_restore"；固定开启。 */
class AdbRestorePreferencesImpl(context: Context) : AdbRestorePreferences {

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** 精简版固定开启：默认 true，且不提供关闭入口。 */
    override fun isEnabled(): Boolean = prefs.getBoolean(KEY_ENABLED, true)

    override fun lastWriteNetwork(): String? = prefs.getString(KEY_LAST_WRITE_NETWORK, null)

    override fun lastWriteAtMs(): Long = prefs.getLong(KEY_LAST_WRITE_AT, 0L)

    override fun lastWriteBootCount(): Int =
        prefs.getInt(KEY_LAST_WRITE_BOOT_COUNT, AdbRestorePreferences.UNKNOWN_BOOT_COUNT)

    override fun recordWrite(network: String?, atMs: Long) {
        recordWrite(network, atMs, AdbRestorePreferences.UNKNOWN_BOOT_COUNT)
    }

    override fun recordWrite(network: String?, atMs: Long, bootCount: Int) {
        prefs.edit()
            .putString(KEY_LAST_WRITE_NETWORK, network)
            .putLong(KEY_LAST_WRITE_AT, atMs)
            .putInt(KEY_LAST_WRITE_BOOT_COUNT, bootCount)
            .apply()
        val elapsed = elapsedRealtimeMs()
        prevWriteElapsedMs = lastWriteElapsedMs
        prevWriteBootCountLocal = lastWriteBootCountLocal
        if (elapsed >= 0L) {
            lastWriteElapsedMs = elapsed
            lastWriteBootCountLocal = bootCount
        }
    }

    override fun restoreWrite(network: String?, atMs: Long, bootCount: Int) {
        val editor = prefs.edit()
        if (network == null && atMs <= 0L) {
            editor
                .remove(KEY_LAST_WRITE_NETWORK)
                .remove(KEY_LAST_WRITE_AT)
                .remove(KEY_LAST_WRITE_BOOT_COUNT)
            lastWriteElapsedMs = NO_LOCAL_WRITE
            lastWriteBootCountLocal = AdbRestorePreferences.UNKNOWN_BOOT_COUNT
        } else {
            editor
                .putString(KEY_LAST_WRITE_NETWORK, network)
                .putLong(KEY_LAST_WRITE_AT, atMs)
                .putInt(KEY_LAST_WRITE_BOOT_COUNT, bootCount)
            lastWriteElapsedMs = prevWriteElapsedMs
            lastWriteBootCountLocal = prevWriteBootCountLocal
        }
        editor.apply()
        prevWriteElapsedMs = NO_LOCAL_WRITE
        prevWriteBootCountLocal = AdbRestorePreferences.UNKNOWN_BOOT_COUNT
    }

    override fun hasRecentWrite(
        nowWallMs: Long,
        currentBootCount: Int,
        windowMs: Long,
    ): Boolean = hasRecentWrite(
        nowWallMs = nowWallMs,
        currentBootCount = currentBootCount,
        windowMs = windowMs,
        nowElapsedMs = elapsedRealtimeMs(),
    )

    /**
     * 最近一次写入是否可能弹出了当前屏幕上的弹窗。同一 boot 内有单调时钟戳时以它为准
     * （回拨/跳变不会让过期记录复活），跨进程重启才回退到 wall clock。
     */
    fun hasRecentWrite(
        nowWallMs: Long,
        currentBootCount: Int = AdbRestorePreferences.UNKNOWN_BOOT_COUNT,
        windowMs: Long = AdbRestoreManager.WRITE_COOLDOWN_MS,
        nowElapsedMs: Long = elapsedRealtimeMs(),
    ): Boolean {
        val at = lastWriteAtMs()
        if (at <= 0L) return false
        val lastBoot = lastWriteBootCount()
        if (!isSameBoot(currentBootCount, lastBoot)) return false
        val localElapsed = lastWriteElapsedMs
        if (localElapsed >= 0L && nowElapsedMs >= 0L && isSameBoot(currentBootCount, lastWriteBootCountLocal)) {
            return (nowElapsedMs - localElapsed) in 0L until windowMs
        }
        return (nowWallMs - at) in 0L until windowMs
    }

    companion object {
        const val PREFS_NAME = "adb_restore"
        const val KEY_ENABLED = "adb_restore_enabled"
        const val KEY_LAST_WRITE_NETWORK = "last_write_network"
        const val KEY_LAST_WRITE_AT = "last_write_at"
        const val KEY_LAST_WRITE_BOOT_COUNT = "last_write_boot_count"
        private const val NO_LOCAL_WRITE = -1L

        @Volatile
        private var lastWriteElapsedMs: Long = NO_LOCAL_WRITE

        @Volatile
        private var lastWriteBootCountLocal: Int = AdbRestorePreferences.UNKNOWN_BOOT_COUNT

        @Volatile
        private var prevWriteElapsedMs: Long = NO_LOCAL_WRITE

        @Volatile
        private var prevWriteBootCountLocal: Int = AdbRestorePreferences.UNKNOWN_BOOT_COUNT

        private fun elapsedRealtimeMs(): Long =
            runCatching { SystemClock.elapsedRealtime() }.getOrDefault(NO_LOCAL_WRITE)

        internal fun isSameBoot(currentBoot: Int, recordedBoot: Int): Boolean = when {
            currentBoot == AdbRestorePreferences.UNKNOWN_BOOT_COUNT -> true
            recordedBoot == AdbRestorePreferences.UNKNOWN_BOOT_COUNT -> false
            else -> currentBoot == recordedBoot
        }
    }
}
