package cn.xianyum.evreport.adb

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 车机重启后自动把经典 ADB 5555 端口拉回来（精简版固定开启，不在前端提供开关）。
 *
 * 部分固件（DiLink 2026 年后的「2606」版本）移除了原本保持 5555 常开的 init 钩子，重启后
 * 端口关闭，应用所有 ADB 读数都不可用，除非用户手动重新打开 ADB。
 *
 * 恢复路径走 Android 自带的无线调试：打开 `adb_wifi_enabled`（需要 WRITE_SECURE_SETTINGS，
 * 在经典通道还活着时通过 `pm grant` 自授予），用 mDNS 找到 `_adb-tls-connect._tcp` 端口，
 * 用同一把 adbd 已信任的 RSA 密钥（已在 `/data/misc/adb/adb_keys` 中，无需配对码）建立 TLS
 * 连接，然后向 adbd 发送 `tcpip:5555` 重新打开经典端口。
 *
 * 两个客观限制以状态呈现：Android 要求连接 Wi-Fi 才能开启无线调试；每个网络首次开启会弹
 * 系统确认框（由 [AdbDialogAutoAllowService] 自动点击）。
 *
 * 无线调试仅 Android 11+ 存在：更老的车机直接判定为 [AdbRestoreState.Unsupported]，不尝试。
 *
 * 移植自原版 com.bydmate.app.data.autoservice.AdbRestoreManager：去掉 Hilt 注入、诊断埋点
 * 与前端开关（固定开启），恢复决策逻辑保持一致。
 */
class AdbRestoreManager(
    private val prefs: AdbRestorePreferences,
    private val system: AdbRestoreSystem,
    private val scope: CoroutineScope,
) {

    private val _state = MutableStateFlow(
        if (isSupported()) AdbRestoreState.Connecting else AdbRestoreState.Unsupported
    )
    val state: StateFlow<AdbRestoreState> = _state.asStateFlow()

    /** 最近一次触发尝试的标签与重试次数，仅用于日志排查。 */
    @Volatile
    var lastTrigger: String = "none"
        private set

    @Volatile
    var retryCount: Int = 0
        private set

    // 重试波次。NeedsDialog 是唯一可能由用户（弹窗）解除、且系统不会给出可订阅事件的判决，
    // 因此只有它需要持续轮询；其他判决要么终态、要么有自己的事件唤醒。
    private var retryJob: Job? = null

    // 尝试串行化：仅 mDNS 发现就可能占用 45 秒
    private val mutex = Mutex()

    // 尝试进行中到达的触发合并为一次重跑，而不是直接丢弃
    private val rerunRequested = AtomicBoolean(false)

    // 每次状态切换递增（兼容原版逻辑：丢弃进行中的旧尝试）
    private val generation = AtomicInteger(0)

    // 本次持锁尝试自己的 adb_wifi_enabled 写入是否被系统回滚（不是被冷却抑制）
    private var writeWasReverted = false

    // 一轮重试波次耗尽预算后记录当时的网络；同一网络下被动触发不再起新波次，避免反复弹窗
    private var exhaustedNetwork: String? = null

    private val unsupportedLogged = AtomicBoolean(false)

    // 无障碍服务自愈串行化：同一时间只跑一轮验证与重试
    private val a11yHealMutex = Mutex()

    /** 精简版固定开启。 */
    fun isEnabled(): Boolean = prefs.isEnabled()

    /** Android 10 及以下没有系统无线调试，无需恢复。 */
    fun isSupported(): Boolean = isSupportedOn(system.sdkInt())

    /**
     * 按需执行一次恢复尝试，可在任何触发点（服务启动、Wi-Fi 可用、亮屏）调用；
     * 试图进行中到达的调用会合并为一次重跑。[trigger] 为触发点标签，写入日志。
     */
    suspend fun attemptIfNeeded(trigger: String = TRIGGER_UNKNOWN) {
        if (!isSupported()) {
            if (unsupportedLogged.compareAndSet(false, true)) {
                Log.i(TAG, "unsupported on API ${system.sdkInt()} (needs Wireless debugging, API $MIN_SDK+)")
            }
            return
        }
        runAttempt(trigger)
    }

    /** 没有协程作用域的调用点使用：在管理器自身的 scope 中执行。 */
    fun requestAttempt(trigger: String) {
        scope.launch {
            runCatching { attemptIfNeeded(trigger) }
                .onFailure { Log.w(TAG, "attempt from $trigger failed: ${it.message}") }
        }
    }

    /** 在锁内执行一次尝试；已被合并进正在进行的尝试时返回 false。 */
    private suspend fun runAttempt(trigger: String, isRetry: Boolean = false): Boolean {
        if (!mutex.tryLock()) {
            rerunRequested.set(true)
            Log.d(TAG, "attempt already in flight, coalescing trigger=$trigger")
            return false
        }
        var handOffRerun = false
        try {
            rerunRequested.set(false)
            writeWasReverted = false
            var again = true
            while (again) {
                val gen = generation.get()
                lastTrigger = trigger
                Log.i(TAG, "attempt start trigger=$trigger gen=$gen")
                try {
                    // "settings" 触发是用户主动打开界面确认弹窗，不受写入冷却限制
                    attemptLocked(gen, force = trigger == "settings")
                } catch (e: CancellationException) {
                    abandonedAfterEnable(gen)
                    if (rerunRequested.compareAndSet(true, false)) handOffRerun = true
                    throw e
                } catch (e: Exception) {
                    transitionIfCurrent(
                        gen, AdbRestoreState.Failed(e.message ?: e.javaClass.simpleName), "exception")
                }
                again = if (_state.value === AdbRestoreState.AuthRejected &&
                    generation.get() == gen && prefs.isEnabled()
                ) {
                    // adbd 明确拒绝了密钥：重跑只会再跑一次 mDNS 并覆盖需要用户处理的判决
                    rerunRequested.set(false)
                    false
                } else {
                    rerunRequested.compareAndSet(true, false)
                }
                if (again) Log.d(TAG, "rerunning for a trigger that arrived mid-attempt")
            }
            if (!isRetry) afterAttempt(trigger)
        } finally {
            mutex.unlock()
            if (handOffRerun) requestAttempt("rerun after cancel")
        }
        return true
    }

    /** 让重试波次跟随本次尝试的判决：NeedsDialog 时继续轮询弹窗结果，其他判决结束波次。 */
    @Synchronized
    private fun afterAttempt(trigger: String) {
        val state = _state.value
        if (trigger == "settings") exhaustedNetwork = null
        if (state === AdbRestoreState.NeedsDialog) {
            // 被冷却抑制的写入没有改变任何东西，不应视为开始新轮询的理由
            if (!writeWasReverted) return
            val network = system.wifiNetwork()
            if (network != null && network == exhaustedNetwork) {
                Log.i(TAG, "retry wave skipped, budget spent on $network")
                return
            }
            startRetryWave(trigger)
        } else {
            if (state is AdbRestoreState.Restored || state === AdbRestoreState.NotNeeded) {
                exhaustedNetwork = null
            }
            // WaitingWifi / Failed 是瞬态：被动触发下的信号抖动不应终止正在等待弹窗确认的波次
            if (state !== AdbRestoreState.WaitingWifi && state !is AdbRestoreState.Failed) {
                stopRetryWave(state.toString())
            }
        }
    }

    /**
     * 启动 2s / 5s / 10s / 15s… 重试波次，总预算 [RETRY_BUDGET_MS]，避免车停在永远不会确认
     * 弹窗的网络上时一直弹窗。已有波次运行时不重复启动。
     */
    private fun startRetryWave(trigger: String) {
        if (retryJob?.isActive == true) return
        retryCount = 0
        retryJob = scope.launch {
            val deadline = system.monotonicMs() + RETRY_BUDGET_MS
            var index = 0
            while (true) {
                val waitMs = RETRY_DELAYS_MS.getOrElse(index) { RETRY_DELAYS_MS.last() }
                if (system.monotonicMs() + waitMs > deadline) {
                    exhaustedNetwork = prefs.lastWriteNetwork()
                    Log.i(TAG, "retry budget of ${RETRY_BUDGET_MS / 1000}s spent, waiting for a new trigger")
                    return@launch
                }
                index++
                retryCount = index
                Log.i(TAG, "retry #$index in ${waitMs / 1000}s (trigger=$trigger, reason=${_state.value})")
                system.sleep(waitMs)
                runAttempt("retry#$index", isRetry = true)
                if (_state.value !== AdbRestoreState.NeedsDialog) {
                    Log.i(TAG, "retry wave done after #$index, state=${_state.value}")
                    return@launch
                }
            }
        }
    }

    @Synchronized
    private fun stopRetryWave(reason: String) {
        val job = retryJob ?: return
        retryJob = null
        if (job.isActive) Log.i(TAG, "retry wave cancelled reason=$reason")
        job.cancel()
    }

    private suspend fun attemptLocked(gen: Int, force: Boolean) {
        if (!prefs.isEnabled()) {
            transition(AdbRestoreState.Disabled, "toggle off")
            return
        }
        if (system.classicConnect()) {
            if (abandoned(gen)) return
            // 经典端口可用的时刻是唯一能用 shell 的时刻：此时自授予权限，供下次重启恢复使用
            if (!system.hasWriteSecureSettings()) {
                val granted = system.selfGrantWriteSecureSettings()
                Log.i(TAG, "self-grant WRITE_SECURE_SETTINGS over classic port: $granted")
            }
            if (abandoned(gen)) return
            ensureKeyNeverExpires(gen)
            markClassicAlive(gen)
            return
        }
        if (abandoned(gen)) return
        if (!system.hasWriteSecureSettings()) {
            transition(AdbRestoreState.NeedsActivation, "no WRITE_SECURE_SETTINGS")
            return
        }
        // 走无线调试前先保证 adbd 仍信任本机密钥（关闭 7 天过期）
        ensureKeyNeverExpires(gen)
        if (classicFirst(gen)) return
        val network = system.wifiNetwork()
        if (network == null) {
            transition(AdbRestoreState.WaitingWifi, "no wifi")
            return
        }

        if (!enableWirelessDebugging(gen, network, force)) return
        restoreOverTls(gen)
    }

    /** 关闭 Android 对 7 天未使用 ADB 密钥的吊销（仅在有 WRITE_SECURE_SETTINGS 时）。 */
    private fun ensureKeyNeverExpires(gen: Int) {
        if (!system.hasWriteSecureSettings()) return
        val current = system.readAdbAllowedConnectionTime()
        if (current == 0L) return
        if (abandoned(gen)) return
        val accepted = system.writeAdbAllowedConnectionTime(0L)
        Log.i(TAG, "adb_allowed_connection_time before=$current set to 0: $accepted")
    }

    /**
     * 先尝试不弹窗的路径：写 `adb_enabled=1` 及两个 BYD 系统属性请求固件打开网络 ADB（属性通常
     * 被拒绝，无副作用）。若有实际变化则短暂轮询端口；返回 true 表示尝试已在此结束。
     */
    private suspend fun classicFirst(gen: Int): Boolean {
        var changed = false
        val adbBefore = system.readAdbEnabled()
        if (adbBefore == 0) {
            if (abandoned(gen)) return true
            val accepted = system.writeAdbEnabled(1)
            val after = system.readAdbEnabled()
            Log.i(TAG, "classic first: adb_enabled before=$adbBefore accepted=$accepted after=$after")
            if (after == 1) changed = true
        }
        for ((key, wanted) in BYD_ADB_PROPS) {
            val before = system.readBydAdbProp(key)
            if (before == wanted) continue
            if (abandoned(gen)) return true
            val accepted = system.writeBydAdbProp(key, wanted)
            val after = system.readBydAdbProp(key)
            Log.i(TAG, "classic first: $key before=$before accepted=$accepted after=$after")
            if (after == wanted) changed = true
        }
        if (!changed) return false
        for (check in 1..CLASSIC_FIRST_POLLS) {
            system.sleep(TCPIP_POLL_INTERVAL_MS)
            if (abandoned(gen)) return true
            if (system.classicConnect()) {
                if (abandoned(gen)) return true
                markRestored(gen, "port 5555 back without a dialog after $check check(s)")
                return true
            }
        }
        Log.i(TAG, "classic first: port 5555 still silent, going on to wireless debugging")
        return false
    }

    /** 已开启无线调试：找到 adbd 的 TLS 端口并请求 `tcpip:5555`。 */
    private suspend fun restoreOverTls(gen: Int) {
        transition(AdbRestoreState.Connecting, "discovering tls port")

        // adbd 会公布自己的 TLS 端口；有值时可直接跳过最多 45s 的 mDNS 发现，失效则回退 mDNS
        val propPort = system.tlsPortFromProperty()?.takeIf { it > 0 }
        if (propPort != null) {
            Log.i(TAG, "tls port from prop=$propPort")
            when (runTcpip(gen, propPort, TCPIP_POLL_TIMEOUT_MS)) {
                TcpipOutcome.RESTORED, TcpipOutcome.ABANDONED -> return
                TcpipOutcome.AUTH_REJECTED -> {
                    transition(AdbRestoreState.AuthRejected, "key rejected on prop port $propPort")
                    return
                }
                TcpipOutcome.FAILED ->
                    Log.i(TAG, "prop port $propPort did not bring 5555 back, falling back to mDNS")
            }
        }

        val port = system.discoverTlsPort(DISCOVERY_TIMEOUT_MS)
        if (abandonedAfterEnable(gen)) return
        if (port == null) {
            // 之前发给属性端口的 tcpip 可能在轮询窗口后才生效，判失败前再确认一次经典端口
            if (system.classicConnect()) {
                if (abandonedAfterEnable(gen)) return
                markRestored(gen, "port 5555 alive despite mDNS timeout")
                return
            }
            transition(AdbRestoreState.Failed("mDNS timeout"), "no tls service in ${DISCOVERY_TIMEOUT_MS / 1000}s")
            return
        }

        when (runTcpip(gen, port, TCPIP_POLL_TIMEOUT_MS)) {
            TcpipOutcome.RESTORED, TcpipOutcome.ABANDONED -> return
            TcpipOutcome.AUTH_REJECTED ->
                transition(AdbRestoreState.AuthRejected, "key rejected on tls port $port")
            TcpipOutcome.FAILED ->
                transition(AdbRestoreState.Failed("classic port silent after tcpip"), "tls port $port")
        }
    }

    private enum class TcpipOutcome { RESTORED, ABANDONED, AUTH_REJECTED, FAILED }

    /** 在 [port] 上发送 `tcpip:5555` 并等待经典端口恢复；成功时发布 Restored。 */
    private suspend fun runTcpip(gen: Int, port: Int, pollTimeoutMs: Long): TcpipOutcome {
        val attempt = system.restartTcpipDetailed(port)
        if (abandonedAfterEnable(gen)) return TcpipOutcome.ABANDONED
        val answer = when (attempt) {
            is TcpipAttempt.Sent -> attempt.answer
            TcpipAttempt.AuthRejected -> {
                Log.i(TAG, "tcpip not sent: key rejected on $port")
                return TcpipOutcome.AUTH_REJECTED
            }
            TcpipAttempt.Unreachable -> {
                Log.i(TAG, "tcpip not sent: $port unreachable")
                return TcpipOutcome.FAILED
            }
        }
        if (answer == null) {
            // 2606+ 固件上 adbd 切 TCP 模式前会断掉 TLS 连接，回复丢失但恢复即将成功：
            // null 本身不是判决，只以经典端口是否恢复为准
            Log.i(TAG, "tcpip answer=null (EOF); polling classic port up to ${pollTimeoutMs / 1000}s")
        }

        // adbd 异步重启监听，端口不会在 tcpip 应答瞬间可用；轮询经典端口直到成功
        val pollAttempts = (pollTimeoutMs / TCPIP_POLL_INTERVAL_MS).toInt()
        for (attempt in 1..pollAttempts) {
            system.sleep(TCPIP_POLL_INTERVAL_MS)
            if (abandonedAfterEnable(gen)) return TcpipOutcome.ABANDONED
            if (system.classicConnect()) {
                if (abandonedAfterEnable(gen)) return TcpipOutcome.ABANDONED
                markRestored(gen, "port 5555 back after $attempt check(s)")
                return TcpipOutcome.RESTORED
            }
        }
        Log.i(TAG, "port 5555 silent after tcpip on $port (answer=${answer?.take(120)})")
        return TcpipOutcome.FAILED
    }

    /** 经典端口可用后发布 NotNeeded（已 Restored 时保留），并确保弹窗自动点击已就绪。 */
    private suspend fun markClassicAlive(gen: Int) {
        try {
            ensureClassicReady("on classic port")
        } finally {
            when {
                abandoned(gen) -> Unit
                _state.value is AdbRestoreState.Restored ->
                    Log.i(TAG, "classic port alive, keeping ${_state.value}")
                else -> transition(AdbRestoreState.NotNeeded, "classic port alive")
            }
        }
        if (abandoned(gen)) return
        ensureAccessibilityForDialog(gen)
    }

    /** 恢复成功后发布 Restored 状态并确保弹窗自动点击就绪。 */
    private suspend fun markRestored(gen: Int, reason: String) {
        try {
            ensureClassicReady("after restore")
        } finally {
            if (!abandoned(gen)) {
                transition(AdbRestoreState.Restored(system.nowMs()), reason)
            }
        }
        if (abandoned(gen)) return
        ensureAccessibilityForDialog(gen)
    }

    /** 精简版没有 helper 守护进程，此处仅作占位检查并吞掉非取消异常。 */
    private suspend fun ensureClassicReady(phase: String) {
        runCatching { system.ensureClassicReady() }
            .onSuccess { Log.i(TAG, "classic ready $phase: $it") }
            .onFailure {
                if (it is CancellationException) throw it
                Log.w(TAG, "classic ready $phase failed: ${it.message}")
            }
    }

    /**
     * 启用本应用的无障碍服务，以便下次开机时自动确认无线调试弹窗（框架在开机阶段、ADB 恢复前
     * 就会根据 Secure 设置绑定无障碍服务）。绑定是异步的，单次写入可能因开机 / 升级竞态丢失，
     * 交给后台自愈循环验证真实绑定状态并重试。
     */
    private suspend fun ensureAccessibilityForDialog(gen: Int) {
        if (system.isAccessibilityServiceBound()) return
        if (abandoned(gen)) return
        requestAccessibilitySelfHeal("restore")
    }

    /** 异步触发一轮无障碍服务自愈（与恢复尝试解耦，不占用恢复互斥锁）。 */
    fun requestAccessibilitySelfHeal(reason: String) {
        scope.launch {
            runCatching { ensureAccessibilityServiceBound(reason) }
                .onFailure { Log.w(TAG, "a11y self-heal ($reason) failed: ${it.message}") }
        }
    }

    /**
     * 验证并重试启用本应用的无障碍服务，直到框架真正绑定或重试耗尽（对应原版 GrantSelfHeal）：
     * 系统对 Secure 设置的绑定是异步的，单次写入在开机 / 升级 / 权限刚授予等时机容易丢失。
     */
    suspend fun ensureAccessibilityServiceBound(reason: String) {
        if (!a11yHealMutex.tryLock()) return
        try {
            // 记录每次自愈的起点，设置页「保活日志」可直接看到是否列出、是否有写权限、ADB 是否已连
            system.logA11y(
                "自愈($reason) 绑定=${system.isAccessibilityServiceBound()} ${system.a11ySettingsSummary()} " +
                    "写权限=${system.hasWriteSecureSettings()} ADB=${system.isClassicConnected()}"
            )
            // 缺 WRITE_SECURE_SETTINGS 时先经经典 ADB 端口补自授权（密钥已信任时静默成功）。
            // 老固件（Android 10，不支持无线调试恢复）不会走 attemptLocked，这里必须自己补授权，
            // 否则进程内写无障碍设置永远失败。
            if (!system.hasWriteSecureSettings() && !system.isClassicConnected()) {
                val granted = runCatching { system.selfGrantWriteSecureSettings() }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrDefault(false)
                Log.i(TAG, "a11y self-heal ($reason): self-grant WRITE_SECURE_SETTINGS=$granted")
                system.logA11y("补授权 WRITE_SECURE_SETTINGS=$granted")
            }
            repeat(A11Y_SELF_HEAL_ATTEMPTS) { attempt ->
                if (system.isAccessibilityServiceBound()) {
                    if (attempt > 0) Log.i(TAG, "a11y self-heal ($reason): bound after ${attempt + 1} tries")
                    return
                }
                val enabled = enableAccessibilityOnce()
                Log.i(TAG, "a11y self-heal ($reason): try=${attempt + 1} enabled=$enabled")
                if (enabled) {
                    if (attempt == 0) system.logA11y("已写入无障碍设置，等待系统绑定")
                    if (system.awaitAccessibilityServiceBound(A11Y_BIND_TIMEOUT_MS)) {
                        Log.i(TAG, "a11y self-heal ($reason): bound after ${attempt + 1} tries")
                        system.logA11y("无障碍服务已绑定（第${attempt + 1}次）")
                        return
                    }
                } else if (!system.hasWriteSecureSettings() && !system.isClassicConnected()) {
                    Log.i(TAG, "a11y self-heal ($reason): no WRITE_SECURE_SETTINGS and classic ADB not connected")
                    system.logA11y("启用失败：无写权限且 ADB 未连接")
                    return
                } else if (attempt == 0) {
                    system.logA11y("启用失败：进程内/补授权/Shell 均未成功")
                }
                if (attempt < A11Y_SELF_HEAL_ATTEMPTS - 1) system.sleep(A11Y_SELF_HEAL_DELAY_MS)
            }
            Log.w(TAG, "a11y self-heal ($reason): still not bound after $A11Y_SELF_HEAL_ATTEMPTS tries")
            val summary = system.a11ySettingsSummary()
            system.logA11y("$A11Y_SELF_HEAL_ATTEMPTS 次重试后仍未绑定 $summary")
            // Android 10 已知问题：进程在绑定态被杀后，组件卡在 AccessibilityManagerService 的
            // mBindingServices 里，重写 Secure 设置无效，只能 force-stop 自己清状态后重新拉起。
            if (summary.contains("listed=true") && summary.contains("enabled=1") && system.isClassicConnected()) {
                system.logA11y("绑定卡死，执行 force-stop 自恢复（约 2 秒后自动拉起）")
                val sent = runCatching { system.recoverAccessibilityBinding() }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrDefault(false)
                if (!sent) system.logA11y("自恢复未发出（冷却中或 ADB 已断开）")
            }
        } finally {
            a11yHealMutex.unlock()
        }
    }

    /** 优先进程内写入；缺权限时经已连接的经典端口补自授权重试，仍失败再走 shell uid 的 settings 写入。 */
    private suspend fun enableAccessibilityOnce(): Boolean {
        val inProcess = runCatching { system.enableAccessibilityService() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrDefault(false)
        if (inProcess) return true
        if (!system.hasWriteSecureSettings() && system.isClassicConnected()) {
            val granted = runCatching { system.selfGrantWriteSecureSettings() }
                .onFailure { if (it is CancellationException) throw it }
                .getOrDefault(false)
            Log.i(TAG, "a11y self-heal: self-grant WRITE_SECURE_SETTINGS=$granted")
            system.logA11y("补授权 WRITE_SECURE_SETTINGS=$granted")
            if (granted) {
                val retried = runCatching { system.enableAccessibilityService() }
                    .onFailure { if (it is CancellationException) throw it }
                    .getOrDefault(false)
                if (retried) return true
            }
        }
        return runCatching { system.enableAccessibilityServiceViaShell() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrDefault(false)
    }

    /** 本次尝试到达 [gen] 后是否已失效（仅用于原版开关中途关闭的场景）。 */
    private fun abandoned(gen: Int): Boolean {
        if (generation.get() == gen && prefs.isEnabled()) return false
        Log.i(TAG, "attempt abandoned reason=toggle changed mid-attempt")
        return true
    }

    /** [abandoned] 的无线调试开启后版本：失效时把自己打开的无线调试回滚为关闭。 */
    private fun abandonedAfterEnable(gen: Int): Boolean {
        if (!abandoned(gen)) return false
        if (system.hasWriteSecureSettings()) {
            system.writeAdbWifiEnabled(0)
            Log.i(TAG, "rolled adb_wifi_enabled back to 0 after abandonment")
        }
        return true
    }

    /**
     * 写入 `adb_wifi_enabled=1` 并验证生效。系统在弹窗未确认时会在几百毫秒内回滚写入，
     * 回滚是判断「弹窗正在等待」的唯一信号。
     *
     * 每次写入都会在已有弹窗上再弹一个，因此同一网络的写入按 [WRITE_COOLDOWN_MS] 冷却；
     * 重试波次只轮询读取（点 Allow 后 adb_wifi_enabled 自动变为 1）。[force] 仅用于用户主动
     * 打开设置页触发的尝试。返回 true 表示无线调试已开启。
     */
    private suspend fun enableWirelessDebugging(
        gen: Int,
        network: String,
        force: Boolean,
    ): Boolean {
        if (system.readAdbWifiEnabled() == 1) return true

        val now = system.nowMs()
        val currentBoot = system.bootCount()
        val sameNetwork = prefs.lastWriteNetwork() == network
        val withinCooldown = prefs.hasRecentWrite(now, currentBoot, WRITE_COOLDOWN_MS)
        if (!force && sameNetwork && withinCooldown) {
            if (!abandoned(gen) && !system.isAccessibilityServiceBound()) {
                ensureServiceBeforeDialog(gen)
            }
            Log.d(TAG, "cooldown network=$network")
            transitionIfCurrent(gen, AdbRestoreState.NeedsDialog, "write suppressed, cooldown for this network")
            return false
        }

        if (abandoned(gen)) return false
        ensureServiceBeforeDialog(gen)
        if (abandoned(gen)) return false
        val prevNetwork = prefs.lastWriteNetwork()
        val prevAt = prefs.lastWriteAtMs()
        val prevBoot = prefs.lastWriteBootCount()
        prefs.recordWrite(network, now, currentBoot)
        if (!system.writeAdbWifiEnabled(1)) {
            prefs.restoreWrite(prevNetwork, prevAt, prevBoot)
            transitionIfCurrent(gen, AdbRestoreState.Failed("cannot enable wireless debugging"), "settings write refused")
            return false
        }
        system.sleep(SETTINGS_SETTLE_MS)
        if (abandonedAfterEnable(gen)) return false
        if (system.readAdbWifiEnabled() != 1) {
            writeWasReverted = true
            transition(AdbRestoreState.NeedsDialog, "setting reverted by system")
            return false
        }
        return true
    }

    /**
     * 写入 `adb_wifi_enabled` 会弹出确认框，只有无障碍服务已绑定才能自动点击，因此写入前先
     * 确保服务可用：进程内启用（无需 ADB）。失败不致命，写入仍继续。
     */
    private suspend fun ensureServiceBeforeDialog(gen: Int) {
        if (system.isAccessibilityServiceBound()) return
        val enabled = runCatching { system.enableAccessibilityServiceInProcess() }
            .onFailure { if (it is CancellationException) throw it }
            .getOrDefault(false)
        Log.i(TAG, "a11y before dialog: in-process enabled=$enabled")
        if (!enabled) return
        if (abandoned(gen)) return
        val bound = system.awaitAccessibilityServiceBound(A11Y_BIND_TIMEOUT_MS)
        Log.i(TAG, "a11y before dialog: bound=$bound")
    }

    private fun transition(next: AdbRestoreState, reason: String) {
        _state.value = next
        Log.i(TAG, "$next reason=$reason")
    }

    /** [transition]，除非本次 [gen] 尝试已失效。 */
    private fun transitionIfCurrent(gen: Int, next: AdbRestoreState, reason: String) {
        if (abandoned(gen)) return
        transition(next, reason)
    }

    companion object {
        private const val TAG = "AdbRestore"

        /** 未知触发标签的默认值。 */
        const val TRIGGER_UNKNOWN = "unknown"

        /** Android 11：首个提供无线调试（`adb_wifi_enabled`、adb-tls mDNS）的版本。 */
        const val MIN_SDK = 30

        fun isSupportedOn(sdkInt: Int): Boolean = sdkInt >= MIN_SDK

        /** 系统回滚未确认写入所需时间（含余量）。 */
        const val SETTINGS_SETTLE_MS = 1_500L
        const val DISCOVERY_TIMEOUT_MS = 45_000L
        const val WRITE_COOLDOWN_MS = 10 * 60 * 1000L
        const val TCPIP_POLL_TIMEOUT_MS = 15_000L
        const val TCPIP_POLL_INTERVAL_MS = 1_000L

        /** 经典优先路径：写入 adb_enabled/属性后按 [TCPIP_POLL_INTERVAL_MS] 检查端口的次数。 */
        const val CLASSIC_FIRST_POLLS = 3

        /** 请求固件打开网络 ADB 的 BYD 属性及目标值。 */
        val BYD_ADB_PROPS = listOf(
            "persist.sys.adb.wiress.enable" to "true",
            "sys.connect.adb.wiress" to "1",
        )

        /** 启用无障碍服务后等待框架绑定的最长时间。 */
        const val A11Y_BIND_TIMEOUT_MS = 6_000L

        /** 无障碍服务自愈：验证真实绑定状态的重试次数与间隔（对应原版 GrantSelfHeal 的 6 × 5s）。 */
        const val A11Y_SELF_HEAL_ATTEMPTS = 2
        const val A11Y_SELF_HEAL_DELAY_MS = 5_000L

        /** NeedsDialog 判决后的重试节奏（毫秒），最后一个值重复使用。 */
        val RETRY_DELAYS_MS = listOf(2_000L, 5_000L, 10_000L, 15_000L)

        /** 每轮重试波次给用户 5 分钟确认弹窗，之后停止直到新触发。 */
        const val RETRY_BUDGET_MS = 5 * 60 * 1000L
    }
}
