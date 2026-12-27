package cn.xianyum.evreport.adb

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 自动确认系统「允许在此网络上进行无线调试？」弹窗，供重启后恢复 ADB 使用。
 *
 * Android 只按 BSSID 信任网络，手机热点每次启动都会变 BSSID，所以「始终允许」无法持久，
 * 每次重启都会再弹一次。点击确认需要 MANAGE_DEBUGGING 权限，应用和（尚未启动的）守护进程
 * 都拿不到——只有自己的无障碍服务能按。
 *
 * Android 12 SystemUI 把这个弹窗实现为普通 `android.app.Dialog`，与「允许 USB 调试？」同类；
 * 误点 USB 调试会让外部电脑接入。因此普通 Dialog 只有在窗口文本含当前 BSSID 且本应用最近
 * 确实写过 `adb_wifi_enabled` 时才会点击，任何不确定都留给用户手动处理。
 *
 * 移植自原版 com.bydmate.app.data.autoservice.WifiDebuggingDialogAutoAllow，去掉诊断埋点。
 */
object WifiDebuggingDialogAutoAllow {
    private const val TAG = "AdbRestore"
    private const val SYSTEMUI_PACKAGE = "com.android.systemui"
    private const val DIALOG_CLASS_SUFFIX = "WifiDebuggingActivity"
    private const val OLD_DIALOG_CLASS = "com.android.systemui.wifi.WifiDebuggingActivity"
    private const val PLAIN_DIALOG_CLASS = "android.app.Dialog"
    // 先查框架资源 id（Android 12 布局），再查旧版内部写法
    private val ALWAYS_USE_IDS = listOf("android:id/alwaysUse", "com.android.internal:id/alwaysUse")
    private const val ALLOW_BUTTON_ID = "android:id/button1"
    private const val MAC_PAIRS = 6
    // 所有极大冒号十六进制对串：MAC 为 6 对，MD5 指纹为 16 对
    private val HEX_CHAIN = Regex("(?<![0-9A-Fa-f:])[0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2})+(?![0-9A-Fa-f:])")

    // WifiManager 隐藏 BSSID 时返回的值，等同于没有 BSSID
    private const val MASKED_BSSID = "02:00:00:00:00:00"

    sealed class Outcome {
        data class Allowed(val checkboxTicked: Boolean) : Outcome() {
            override fun toString() = "Allowed(checkbox=$checkboxTicked)"
        }
        object NoAllowButton : Outcome() {
            override fun toString() = "NoAllowButton"
        }
        object ClickFailed : Outcome() {
            override fun toString() = "ClickFailed"
        }
    }

    /** [decide] 对单个弹窗窗口的结论。 */
    sealed class Decision {
        /** 不是需要处理的窗口。 */
        data object NotCandidate : Decision()
        data object Press : Decision()
        /** 候选窗口但 Allow 按钮尚未出现。 */
        data object NoAllowButton : Decision()
        /** 留给用户手动处理；[reason] 写入记录。 */
        data class Skip(val reason: String) : Decision()
    }

    /** 最近一次处理结果（存在 [AdbRestorePreferencesImpl.PREFS_NAME] 里）。 */
    const val KEY_LAST_OUTCOME = "a11y_auto_allow_last"

    // 弹窗窗口可能先于内容布局出现，延迟补看一次
    private const val RETRY_DELAY_MS = 300L
    // 冷启动时系统弹窗可能晚于服务绑定，+300ms 与 +1200ms 各扫描一次
    private val ON_CONNECT_SCAN_DELTAS_MS = listOf(300L, 900L)

    // 同一时间只允许一个待执行的补点，避免一串窗口事件堆叠多次延迟点击
    private val retryPending = AtomicBoolean(false)

    /** 供无障碍服务做廉价预过滤；最终判断以 [decide] 为准。 */
    fun isDialog(pkg: CharSequence?, cls: CharSequence?): Boolean {
        if (pkg?.toString() != SYSTEMUI_PACKAGE) return false
        val name = cls?.toString() ?: return false
        return name.endsWith(DIALOG_CLASS_SUFFIX) || name == PLAIN_DIALOG_CLASS
    }

    /**
     * 该窗口是否允许点击 Allow？旧类名 WifiDebuggingActivity 自带身份，沿用原规则（启用 + 有按钮）；
     * 普通 Dialog 还要求本应用最近写过 enable（否则不是我们引起的弹窗）且窗口文本含当前 BSSID。
     */
    @Suppress("LongParameterList")
    fun decide(
        pkg: CharSequence?,
        cls: CharSequence?,
        hasAllowButton: Boolean,
        windowText: CharSequence?,
        currentBssid: String?,
        restoreEnabled: Boolean,
        recentWrite: Boolean,
    ): Decision {
        if (!isDialog(pkg, cls)) return Decision.NotCandidate
        if (!restoreEnabled) return Decision.Skip("toggle off")
        if (!hasAllowButton) return Decision.NoAllowButton
        if (cls?.toString() != PLAIN_DIALOG_CLASS) return Decision.Press
        if (!recentWrite) return Decision.Skip("no recent adb_wifi_enabled write of ours")
        val bssid = currentBssid?.trim()
        if (bssid.isNullOrEmpty() || bssid.equals(MASKED_BSSID, ignoreCase = true)) {
            // 定位关闭时 Android 会隐藏 BSSID；两个弹窗仍可按文本区分：无线调试是一个 6 对地址，
            // USB 调试是更长的密钥指纹
            return if (hasLoneNetworkAddress(windowText)) Decision.Press
            else Decision.Skip("bssid unknown, no lone network address in window")
        }
        if (windowText?.contains(bssid, ignoreCase = true) != true) return Decision.Skip("bssid not in window")
        return if (hasLoneNetworkAddress(windowText)) Decision.Press
        else Decision.Skip("bssid in window, but no lone network address")
    }

    /** [text] 中恰好只有一个 6 对冒号十六进制串且没有更长的十六进制串（密钥指纹）。 */
    private fun hasLoneNetworkAddress(text: CharSequence?): Boolean {
        if (text == null) return false
        val chains = HEX_CHAIN.findAll(text).map { it.value.count { c -> c == ':' } + 1 }.toList()
        return chains.count { it == MAC_PAIRS } == 1 && chains.none { it > MAC_PAIRS }
    }

    /**
     * 无障碍服务对已匹配 [isDialog] 的窗口事件入口；[pkg]、[cls] 来自事件本身。
     * 关闭开关时留给用户处理。[postDelayed] 仅作测试注入；服务运行在主线程，补点也在主线程。
     */
    @Suppress("LongParameterList")
    fun onDialogShown(
        service: AccessibilityService,
        appContext: Context,
        event: AccessibilityEvent,
        restoreEnabled: Boolean,
        postDelayed: (Long, () -> Unit) -> Unit = ::postOnMain,
        pkg: CharSequence? = SYSTEMUI_PACKAGE,
        cls: CharSequence? = OLD_DIALOG_CLASS,
    ) {
        if (!restoreEnabled) {
            handle(appContext, pkg, cls, null, restoreEnabled = false, via = "event")
            return
        }
        // 框架会在调用后回收 event，这里只保存 windowId
        val windowId = event.windowId
        val fromSource = rootFromSource(event, windowId)
        val via = if (fromSource != null) "source" else "window"
        val root = fromSource ?: rootOfWindow(service, windowId)
        val (decision, outcome) = handle(appContext, pkg, cls, root, restoreEnabled = true, via = via)
        val shouldRetry = decision === Decision.NoAllowButton || outcome === Outcome.ClickFailed
        if (!shouldRetry || !retryPending.compareAndSet(false, true)) return
        postDelayed(RETRY_DELAY_MS) {
            retryPending.set(false)
            val enabledNow = runCatching {
                appContext.getSharedPreferences(AdbRestorePreferencesImpl.PREFS_NAME, Context.MODE_PRIVATE)
                    .getBoolean(AdbRestorePreferencesImpl.KEY_ENABLED, true)
            }.getOrDefault(true)
            handle(appContext, pkg, cls, rootOfWindow(service, windowId), restoreEnabled = enabledNow, via = "retry")
        }
    }

    /**
     * 弹窗可能在框架绑定服务之前就已显示（开机绑定、或我们自己启用之后），也可能在冷启动绑定后
     * 稍晚出现。在 +300ms 和 +1200ms 扫描所有显示器，首次成功点击后停止。
     */
    fun onServiceConnected(
        service: AccessibilityService,
        appContext: Context,
        postDelayed: (Long, () -> Unit) -> Unit = ::postOnMain,
    ) {
        scheduleConnectScan(service, appContext, postDelayed, attemptIndex = 0)
    }

    private fun scheduleConnectScan(
        service: AccessibilityService,
        appContext: Context,
        postDelayed: (Long, () -> Unit) -> Unit,
        attemptIndex: Int,
    ) {
        val delayMs = ON_CONNECT_SCAN_DELTAS_MS.getOrNull(attemptIndex) ?: return
        postDelayed(delayMs) {
            if (!AdbRestorePreferencesImpl(appContext).isEnabled()) return@postDelayed
            val roots = allWindows(service).mapNotNull { runCatching { it.root }.getOrNull() }
            val candidates = roots.filter { root ->
                runCatching { root.packageName?.toString() }.getOrNull() == SYSTEMUI_PACKAGE &&
                    findFirst(root, ALLOW_BUTTON_ID) != null
            }
            val pressed = candidates.any { root ->
                val (_, outcome) = handle(
                    appContext,
                    SYSTEMUI_PACKAGE,
                    PLAIN_DIALOG_CLASS,
                    root,
                    restoreEnabled = true,
                    via = "connect",
                )
                outcome is Outcome.Allowed
            }
            if (!pressed) {
                scheduleConnectScan(service, appContext, postDelayed, attemptIndex + 1)
            }
        }
    }

    /**
     * 在 [root] 上执行 [decide]，判定为 Press 时点击 Allow 并记录结果。普通 Dialog 检查需要的
     * 事实只在检查确实走到时读取：因写入记录不满足而失败的弹窗不会读取窗口文本。
     */
    @Suppress("LongParameterList")
    private fun handle(
        appContext: Context,
        pkg: CharSequence?,
        cls: CharSequence?,
        root: AccessibilityNodeInfo?,
        restoreEnabled: Boolean,
        via: String,
    ): Pair<Decision, Outcome?> {
        val hasButton = root != null && findFirst(root, ALLOW_BUTTON_ID) != null
        val strict = restoreEnabled && hasButton && cls?.toString() == PLAIN_DIALOG_CLASS
        val recentWrite = strict && recentWriteOfOurs(appContext)
        val bssid = if (recentWrite) currentBssid(appContext) else null
        val text = if (recentWrite) windowText(root) else null
        val decision = decide(pkg, cls, hasButton, text, bssid, restoreEnabled, recentWrite)
        val outcome = if (decision === Decision.Press) root?.let { allow(it) } ?: Outcome.NoAllowButton else null
        report(appContext, "pkg=$pkg cls=$cls", decision, outcome, via)
        return decision to outcome
    }

    private fun report(appContext: Context, window: String, decision: Decision, outcome: Outcome?, via: String) {
        if (decision === Decision.NotCandidate) return
        val line = when {
            decision is Decision.Skip -> "skipped: ${decision.reason} $window" + if (via == "retry") " (retry)" else ""
            via == "retry" && outcome !is Outcome.Allowed -> "$window ${outcome ?: Outcome.NoAllowButton} (retry)"
            else -> "$window ${outcome ?: Outcome.NoAllowButton} via=$via"
        }
        record(appContext, line)
    }

    /**
     * 若「始终允许」复选框存在且未勾选则勾上（随机 BSSID 热点无效，路由器下可省下次弹窗），
     * 然后点击 Allow。节点可能中途失效，所有无障碍调用都做保护，失败只降级结果。
     */
    fun allow(root: AccessibilityNodeInfo): Outcome {
        val checkbox = ALWAYS_USE_IDS.firstNotNullOfOrNull { findFirst(root, it) }
        var ticked = false
        if (checkbox != null) {
            ticked = runCatching { checkbox.isChecked }.getOrDefault(false)
            if (!ticked) {
                ticked = runCatching { checkbox.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
                    .onFailure { Log.w(TAG, "wireless debugging dialog: checkbox click failed: ${it.message}") }
                    .getOrDefault(false)
            }
        }
        val button = findFirst(root, ALLOW_BUTTON_ID) ?: return Outcome.NoAllowButton
        val clicked = runCatching { button.performAction(AccessibilityNodeInfo.ACTION_CLICK) }
            .onFailure { Log.w(TAG, "wireless debugging dialog: allow click failed: ${it.message}") }
            .getOrDefault(false)
        return if (clicked) Outcome.Allowed(ticked) else Outcome.ClickFailed
    }

    private fun record(context: Context, outcome: String) {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        runCatching {
            context.getSharedPreferences(AdbRestorePreferencesImpl.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().putString(KEY_LAST_OUTCOME, "$stamp $outcome").apply()
        }
        Log.i(TAG, "wireless debugging dialog: $outcome")
    }
}

// 以下为文件级窗口访问与平台读取辅助函数

// 弹窗只有少量节点；上限只防止异常窗口消耗过多
private const val MAX_TEXT_NODES = 200

private fun findFirst(root: AccessibilityNodeInfo, id: String): AccessibilityNodeInfo? =
    runCatching { root.findAccessibilityNodeInfosByViewId(id)?.firstOrNull() }.getOrNull()

/** 按树序收集窗口文本与 contentDescription；只用于匹配，不保存。 */
private fun windowText(root: AccessibilityNodeInfo): String {
    val parts = mutableListOf<CharSequence>()
    val queue = ArrayDeque(listOf(root))
    var visited = 0
    while (queue.isNotEmpty() && visited < MAX_TEXT_NODES) {
        val node = queue.removeFirst()
        visited++
        runCatching { node.text }.getOrNull()?.let { parts += it }
        runCatching { node.contentDescription }.getOrNull()?.let { parts += it }
        val count = runCatching { node.childCount }.getOrDefault(0)
        for (i in 0 until count) runCatching { node.getChild(i) }.getOrNull()?.let { queue.addLast(it) }
    }
    return parts.joinToString(" ")
}

/**
 * 只有本次 enable 写入是最近的，弹窗才可能是我们引起的。写入记录在写入前持久化，
 * 且同一网络上的写入间隔受 [AdbRestoreManager.WRITE_COOLDOWN_MS] 限制，因此冷却期即判定窗口。
 */
private fun recentWriteOfOurs(appContext: Context): Boolean {
    val bootCount = runCatching {
        Settings.Global.getInt(
            appContext.contentResolver,
            Settings.Global.BOOT_COUNT,
            AdbRestorePreferences.UNKNOWN_BOOT_COUNT,
        )
    }.getOrDefault(AdbRestorePreferences.UNKNOWN_BOOT_COUNT)
    return runCatching {
        AdbRestorePreferencesImpl(appContext).hasRecentWrite(
            nowWallMs = System.currentTimeMillis(),
            currentBootCount = bootCount,
        )
    }.getOrDefault(false)
}

@Suppress("DEPRECATION")
private fun currentBssid(appContext: Context): String? = runCatching {
    (appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)?.connectionInfo?.bssid
}.getOrNull()

/**
 * 从事件 source 向上走到根节点得到窗口根节点；不用 rootInActiveWindow（投屏/多屏时可能指向其他
 * 显示器）。若事件窗口 id 可读，根节点必须属于该窗口，确保点击只会落在弹窗内。
 */
private fun rootFromSource(event: AccessibilityEvent, windowId: Int): AccessibilityNodeInfo? {
    var node: AccessibilityNodeInfo = runCatching { event.source }.getOrNull() ?: return null
    while (true) node = runCatching { node.parent }.getOrNull() ?: break
    val rootWindow = runCatching { node.window?.id }.getOrNull()
    return node.takeIf { rootWindow == null || rootWindow == windowId }
}

/** API 30+ 获取所有显示器上的无障碍窗口，失败回退默认显示器。 */
private fun allWindows(service: AccessibilityService): List<AccessibilityWindowInfo> = runCatching {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        val byDisplay: android.util.SparseArray<List<AccessibilityWindowInfo>>? = service.windowsOnAllDisplays
        if (byDisplay != null && byDisplay.size() > 0) {
            (0 until byDisplay.size()).flatMap { byDisplay.valueAt(it).orEmpty() }
        } else {
            service.windows.orEmpty()
        }
    } else {
        service.windows.orEmpty()
    }
}.getOrElse { runCatching { service.windows.orEmpty() }.getOrDefault(emptyList()) }

/** 事件来源窗口的根节点；其他 SystemUI 窗口一律不碰。 */
private fun rootOfWindow(service: AccessibilityService, windowId: Int): AccessibilityNodeInfo? =
    allWindows(service).firstOrNull { runCatching { it.id }.getOrNull() == windowId }
        ?.let { runCatching { it.root }.getOrNull() }

private fun postOnMain(delayMs: Long, block: () -> Unit) {
    Handler(Looper.getMainLooper()).postDelayed(block, delayMs)
}
