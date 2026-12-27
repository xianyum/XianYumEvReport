package cn.xianyum.evreport.adb

/**
 * 重启后自动恢复 ADB 的当前状态；设置页 ADB 卡片里显示为「重启后自动恢复 ADB」一行。
 */
sealed class AdbRestoreState {
    /** 开关已关闭（精简版固定开启，正常不会出现）。 */
    data object Disabled : AdbRestoreState()

    /** Android 10 及以下：没有系统无线调试，无需恢复（端口保持常开）。 */
    data object Unsupported : AdbRestoreState()

    /** 经典 5555 端口自行可用：固件不需要恢复。 */
    data object NotNeeded : AdbRestoreState()

    /** 尚未获得 WRITE_SECURE_SETTINGS，无法打开系统无线调试。 */
    data object NeedsActivation : AdbRestoreState()

    /** 车机未连接 Wi-Fi（Android 要求联网才能开启无线调试）。 */
    data object WaitingWifi : AdbRestoreState()

    /** 系统回滚了写入：正在等待「允许在此网络上进行无线调试」弹窗确认。 */
    data object NeedsDialog : AdbRestoreState()

    /** 无线调试端口拒绝了本机密钥（如 7 天未用被吊销），需要用户手动重新授权 ADB。 */
    data object AuthRejected : AdbRestoreState()

    /** 正在通过 mDNS / TLS / tcpip 恢复端口。 */
    data object Connecting : AdbRestoreState()

    /** 经过恢复，经典 5555 端口已重新可用。 */
    data class Restored(val atMs: Long) : AdbRestoreState()

    /** 本次尝试失败，[reason] 为简短技术原因。 */
    data class Failed(val reason: String) : AdbRestoreState()
}

/** 设置页状态文案（固定开启，因此每条都标明「已开启」）。 */
fun AdbRestoreState.displayText(): String = when (this) {
    AdbRestoreState.Disabled -> "已开启 · 等待触发"
    AdbRestoreState.Unsupported -> "已开启 · 当前系统无需恢复（端口常开）"
    AdbRestoreState.NotNeeded -> "已开启 · 5555 端口正常，无需恢复"
    AdbRestoreState.NeedsActivation -> "已开启 · 尚未获得安全设置权限，请先连接一次 ADB"
    AdbRestoreState.WaitingWifi -> "已开启 · 等待车机连接 Wi-Fi 后恢复 5555 端口"
    AdbRestoreState.NeedsDialog -> "已开启 · 等待确认「允许无线调试」弹窗（已自动点击）"
    AdbRestoreState.AuthRejected -> "已开启 · 密钥被拒绝，请重新点「连接 ADB」授权"
    AdbRestoreState.Connecting -> "已开启 · 正在通过无线调试恢复 5555 端口…"
    is AdbRestoreState.Restored -> "已开启 · 重启后已自动恢复 5555 端口"
    is AdbRestoreState.Failed -> "已开启 · 恢复失败（$reason），将在 Wi-Fi / 亮屏时重试"
}

/** 供设置页着色的状态等级：ok / warn / err / idle。 */
fun AdbRestoreState.displayCls(): String = when (this) {
    is AdbRestoreState.Restored, AdbRestoreState.NotNeeded, AdbRestoreState.Unsupported -> "ok"
    AdbRestoreState.Connecting, AdbRestoreState.WaitingWifi, AdbRestoreState.NeedsDialog -> "warn"
    AdbRestoreState.NeedsActivation, AdbRestoreState.AuthRejected, is AdbRestoreState.Failed -> "err"
    AdbRestoreState.Disabled -> "idle"
}
