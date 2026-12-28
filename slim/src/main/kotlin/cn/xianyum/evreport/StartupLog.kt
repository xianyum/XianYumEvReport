package cn.xianyum.evreport

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 启动/保活诊断日志：环形记录开机广播、服务启停、ADB 连接、闹钟拉起等关键事件，
 * 在设置页「启动 / 保活日志」折叠区展示，用于排查重启后未上报、被杀后未恢复等问题。
 */
object StartupLog {
    private const val PREFS = "evreport_startup_log"
    private const val KEY_LINES = "lines"
    private const val MAX_LINES = 30

    @Synchronized
    fun append(context: Context, event: String) {
        runCatching {
            val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val line = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date()) + " " + event
            val existing = prefs.getString(KEY_LINES, "").orEmpty().lines().filter { it.isNotEmpty() }
            val next = (existing + line).takeLast(MAX_LINES)
            prefs.edit().putString(KEY_LINES, next.joinToString("\n")).apply()
        }
    }

    fun read(context: Context): List<String> =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_LINES, "").orEmpty().lines().filter { it.isNotEmpty() }
}
