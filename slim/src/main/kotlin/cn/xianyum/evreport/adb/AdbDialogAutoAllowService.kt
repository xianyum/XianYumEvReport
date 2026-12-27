package cn.xianyum.evreport.adb

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * 精简版无障碍服务：只做一件事——自动确认系统「允许在此网络上进行无线调试？」弹窗
 * （[WifiDebuggingDialogAutoAllow]），支撑车机重启后自动恢复 ADB 5555 端口。
 * 不订阅按键、不读取其他界面。
 */
class AdbDialogAutoAllowService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        isConnected = true
        Log.i(TAG, "a11y connected")
        WifiDebuggingDialogAutoAllow.onServiceConnected(this, applicationContext)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        if (!WifiDebuggingDialogAutoAllow.isDialog(event.packageName, event.className)) return
        WifiDebuggingDialogAutoAllow.onDialogShown(
            this,
            applicationContext,
            event,
            AdbRestorePreferencesImpl(applicationContext).isEnabled(),
            pkg = event.packageName,
            cls = event.className,
        )
    }

    override fun onInterrupt() = Unit

    override fun onUnbind(intent: Intent?): Boolean {
        isConnected = false
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        isConnected = false
        super.onDestroy()
    }

    companion object {
        private const val TAG = "AdbRestore"

        /** 与 AndroidManifest 中的组件名一致，供 Settings.Secure 启用列表使用。 */
        const val COMPONENT = "cn.xianyum.evreport/cn.xianyum.evreport.adb.AdbDialogAutoAllowService"

        @Volatile
        var isConnected: Boolean = false
            private set
    }
}
