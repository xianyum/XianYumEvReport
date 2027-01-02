package cn.xianyum.evreport.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import cn.xianyum.evreport.SlimState
import cn.xianyum.evreport.StartupLog

/**
 * 开机 / 应用更新 / 解锁（USER_PRESENT，开机自启的备用触发）/ 后台守护闹钟后确保前台服务在运行
 * （未启用 Webhook 时服务只空转，不访问 ADB）。
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val app = context.applicationContext
        val action = intent?.action ?: "null"
        val running = SlimState.serviceRunning
        // 解锁广播与守护闹钟/重启广播：服务已在运行时只补一次看门狗，不重复拉起也不写日志
        val quiet = action.endsWith(".WATCHDOG") || action.endsWith(".RESTART")
        if (running && (quiet || action == Intent.ACTION_USER_PRESENT)) {
            TelemetryService.scheduleWatchdog(app)
            return
        }
        StartupLog.append(app, StartupLog.CAT_SERVICE, "广播 $action" + if (running) "（服务已在运行）" else "")
        val started = runCatching { TelemetryService.start(app) }
        if (started.isFailure) {
            StartupLog.append(app, StartupLog.CAT_SERVICE, "启动服务失败：${started.exceptionOrNull()?.message ?: "未知错误"}，3 秒后闹钟重试")
            TelemetryService.scheduleRestart(app)
        }
        TelemetryService.scheduleWatchdog(app)
    }
}
