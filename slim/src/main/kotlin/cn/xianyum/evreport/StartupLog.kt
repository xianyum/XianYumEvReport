package cn.xianyum.evreport

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 启动/运行诊断日志：环形记录开机广播、服务启停、ADB 连接、闹钟拉起、无障碍自愈、GPS 注册等关键事件，
 * 在设置页「启动 / 运行日志」弹窗展示，可按分类筛选，用于排查重启后未上报、被杀后未恢复、定位异常等问题。
 */
object StartupLog {
    private const val PREFS = "evreport_startup_log"
    private const val KEY_LINES = "lines"
    private const val MAX_LINES = 200

    const val CAT_SERVICE = "服务"
    const val CAT_ADB = "ADB"
    const val CAT_GPS = "GPS"
    const val CAT_A11Y = "无障碍"
    const val CAT_OTHER = "其他"

    data class Entry(val category: String, val line: String)

    @Synchronized
    fun append(context: Context, category: String, event: String) {
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val time = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date())
            val line = "$time [$category] $event"
            val existing = prefs.getString(KEY_LINES, "").orEmpty().lines().filter { it.isNotEmpty() }
            val next = (existing + line).takeLast(MAX_LINES)
            prefs.edit().putString(KEY_LINES, next.joinToString("\n")).apply()
        }
    }

    fun read(context: Context): List<Entry> =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LINES, "").orEmpty().lines().filter { it.isNotEmpty() }.map(::parse)

    private val TAG_REGEX = Regex("""^\S+ \S+ \[([^\]]+)] """)

    private fun parse(line: String): Entry {
        // 旧版本写入的行没有分类标签，归入「其他」，不影响在「全部」里查看
        val category = TAG_REGEX.find(line)?.groupValues?.getOrNull(1) ?: CAT_OTHER
        return Entry(category, line)
    }
}
