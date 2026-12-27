package cn.xianyum.evreport.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 开机 / 应用更新后确保前台服务在运行（未启用 Webhook 时服务只空转，不访问 ADB）。 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        TelemetryService.start(context)
    }
}
