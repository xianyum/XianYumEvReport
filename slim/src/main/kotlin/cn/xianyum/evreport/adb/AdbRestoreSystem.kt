package cn.xianyum.evreport.adb

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.ContentResolver
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.accessibility.AccessibilityManager
import cn.xianyum.evreport.StartupLog
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/** 通过 TLS 端口发送 `tcpip:5555` 的结果（原版 AdbRestoreSystem 同名类型）。 */
sealed class TcpipAttempt {
    /** TLS 会话建立且请求已发出；adbd 未回应就断开时 [answer] 为 null。 */
    data class Sent(val answer: String?) : TcpipAttempt()

    /** 该端口上没有任何 ADB 握手响应。 */
    data object Unreachable : TcpipAttempt()

    /** adbd 有响应，但在 TLS 握手阶段拒绝了本机密钥。 */
    data object AuthRejected : TcpipAttempt()
}

/**
 * [AdbRestoreManager] 依赖的全部平台操作接口（原版接口原样保留，便于对照与单测）。
 */
interface AdbRestoreSystem {
    /** 是否已获得 WRITE_SECURE_SETTINGS。 */
    fun hasWriteSecureSettings(): Boolean

    /** 通过经典端口执行 `pm grant … WRITE_SECURE_SETTINGS`，成功返回 true。 */
    suspend fun selfGrantWriteSecureSettings(): Boolean

    /** 当前 Wi-Fi 网络标识（优先 BSSID，否则 SSID），无连接时返回 null。 */
    fun wifiNetwork(): String?

    fun readAdbWifiEnabled(): Int

    /** 写入 `adb_wifi_enabled`；写入本身被拒绝时返回 false。 */
    fun writeAdbWifiEnabled(value: Int): Boolean

    /** adbd 在 `service.adb.tls.port` 公布的 TLS 端口，不存在或非数字时返回 null。 */
    fun tlsPortFromProperty(): Int?

    /** 通过 mDNS 查找本机 `_adb-tls-connect._tcp` 端口，超时返回 null。 */
    suspend fun discoverTlsPort(timeoutMs: Long): Int?

    /** 在 [port] 上通过 TLS 发送 `tcpip:5555`，返回 daemon 回答，失败返回 null。 */
    suspend fun restartTcpip(port: Int): String?

    /** 经典 5555 端口能完成 ADB 握手时返回 true。 */
    suspend fun classicConnect(): Boolean

    /** 经典端口当前是否已连接（不主动握手，避免触发 ADB 授权弹窗）。 */
    suspend fun isClassicConnected(): Boolean = false

    /** 恢复前置检查（精简版没有 helper 守护进程，直接返回 true）。 */
    suspend fun ensureClassicReady(): Boolean

    /** 无障碍服务是否真的已被系统绑定（Secure 设置列出但未运行的情况存在）。 */
    fun isAccessibilityServiceBound(): Boolean

    /** 启用无障碍服务（原版经 helper 守护进程，精简版委托进程内写入路径）；成功返回 true。 */
    suspend fun enableAccessibilityService(): Boolean

    /** 在应用进程内用 WRITE_SECURE_SETTINGS 写入无障碍服务列表，成功返回 true。 */
    fun enableAccessibilityServiceInProcess(): Boolean = true

    /** 经典端口可用时经 shell uid 用 `settings` 命令启用无障碍服务（不依赖应用自身权限）；成功返回 true。 */
    suspend fun enableAccessibilityServiceViaShell(): Boolean = false

    /** 轮询无障碍服务是否已绑定（绑定是异步的）。 */
    suspend fun awaitAccessibilityServiceBound(timeoutMs: Long): Boolean = isAccessibilityServiceBound()

    /** Settings.Global `adb_enabled`。 */
    fun readAdbEnabled(): Int = 1

    /** 写入 `adb_enabled`；被拒绝时返回 false。 */
    fun writeAdbEnabled(value: Int): Boolean = false

    /** Settings.Global `adb_allowed_connection_time`（毫秒，0 表示永不过期），未设置返回 -1。 */
    fun readAdbAllowedConnectionTime(): Long = 0L

    /** 写入 `adb_allowed_connection_time`；被拒绝时返回 false。 */
    fun writeAdbAllowedConnectionTime(valueMs: Long): Boolean = false

    /** [restartTcpip] 的详细版本，区分端口无响应与密钥被拒。 */
    suspend fun restartTcpipDetailed(port: Int): TcpipAttempt = TcpipAttempt.Sent(restartTcpip(port))

    /** 读取系统属性，不存在或不可读返回 null。 */
    fun readBydAdbProp(key: String): String? = null

    /** 写入系统属性；普通应用通常被拒绝。 */
    fun writeBydAdbProp(key: String, value: String): Boolean = false

    suspend fun sleep(ms: Long)

    fun nowMs(): Long

    /** 单调时钟（毫秒），用于超时预算，避免 wall clock 被 NTP/GPS 调整影响。 */
    fun monotonicMs(): Long = nowMs()

    /** 当前 `Settings.Global.BOOT_COUNT`，不可用时为 [AdbRestorePreferences.UNKNOWN_BOOT_COUNT]。 */
    fun bootCount(): Int = AdbRestorePreferences.UNKNOWN_BOOT_COUNT

    /** 车机 Android API 级别。 */
    fun sdkInt(): Int

    /** 记录无障碍自愈诊断信息到设置页「保活日志」。 */
    fun logA11y(event: String) {}

    /** 当前无障碍相关 Secure 设置摘要（是否列出本服务 / 全局开关），用于日志排查。 */
    fun a11ySettingsSummary(): String = ""

    /**
     * 无障碍绑定卡死恢复：经经典端口 force-stop 自身清掉框架绑定残留并延迟广播拉起。
     * 本进程会被立刻杀死；成功发出返回 true（带 10 分钟冷却）。
     */
    suspend fun recoverAccessibilityBinding(): Boolean = false
}

/** 车机上的真实实现（精简移植：去掉 helper 守护进程与 Hilt 注入）。 */
class AndroidAdbRestoreSystem(
    private val context: Context,
    private val keyStore: AdbKeyStore,
    private val adbOnDeviceClient: AdbOnDeviceClient,
) : AdbRestoreSystem {

    override fun hasWriteSecureSettings(): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    override fun logA11y(event: String) {
        StartupLog.append(context, StartupLog.CAT_A11Y, event)
    }

    override fun a11ySettingsSummary(): String {
        val cr = context.contentResolver
        val list = runCatching { Settings.Secure.getString(cr, ENABLED_A11Y_SERVICES) }.getOrNull()
        val on = runCatching { Settings.Secure.getInt(cr, ACCESSIBILITY_ENABLED, 0) }.getOrDefault(-1)
        val target = canonicalComponent(AdbDialogAutoAllowService.COMPONENT)
        val listed = list?.split(':')?.any { it.isNotEmpty() && canonicalComponent(it) == target } == true
        return "listed=$listed enabled=$on"
    }

    override suspend fun recoverAccessibilityBinding(): Boolean {
        if (!adbOnDeviceClient.isConnected()) return false
        val now = System.currentTimeMillis()
        val prefs = context.getSharedPreferences(A11Y_RECOVERY_PREFS, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_A11Y_RECOVERY_AT, 0L)
        if (now - last in 0L until A11Y_RECOVERY_COOLDOWN_MS) {
            Log.i(TAG, "a11y recovery suppressed, cooldown ${(now - last) / 1000}s")
            return false
        }
        prefs.edit().putLong(KEY_A11Y_RECOVERY_AT, now).apply()
        return adbOnDeviceClient.forceStopAndRecover(context.packageName)
    }

    override suspend fun selfGrantWriteSecureSettings(): Boolean = runCatching {
        if (adbOnDeviceClient.connect().isFailure) return@runCatching false
        adbOnDeviceClient.grantWriteSecureSettings(context.packageName)
    }.onFailure { Log.w(TAG, "selfGrantWriteSecureSettings failed: ${it.message}") }.getOrDefault(false)

    override fun wifiNetwork(): String? {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return null
        val hasWifi = cm.allNetworks.any { network ->
            cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
        if (!hasWifi) return null
        val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return UNKNOWN_NETWORK
        @Suppress("DEPRECATION")
        val info = runCatching { wm.connectionInfo }.getOrNull() ?: return UNKNOWN_NETWORK
        @Suppress("DEPRECATION")
        if (info.networkId == -1 && info.bssid == null) return null
        @Suppress("DEPRECATION")
        return info.bssid ?: info.ssid ?: UNKNOWN_NETWORK
    }

    override fun readAdbWifiEnabled(): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, ADB_WIFI_ENABLED, 0) }
            .getOrDefault(0)

    override fun writeAdbWifiEnabled(value: Int): Boolean =
        runCatching { Settings.Global.putInt(context.contentResolver, ADB_WIFI_ENABLED, value) }
            .onFailure { Log.w(TAG, "write adb_wifi_enabled=$value failed: ${it.message}") }
            .getOrDefault(false)

    /**
     * `service.adb.tls.port` 在 AOSP 上普通应用可读，但 BYD 固件不保证；失败统一返回 null，
     * 由调用方回退到 mDNS 发现。
     */
    override fun tlsPortFromProperty(): Int? = runCatching {
        val getter = Class.forName("android.os.SystemProperties")
            .getMethod("get", String::class.java)
        (getter.invoke(null, ADB_TLS_PORT_PROP) as? String)?.trim()?.toIntOrNull()
    }.onFailure { Log.d(TAG, "read $ADB_TLS_PORT_PROP failed: ${it.message}") }.getOrNull()

    override suspend fun discoverTlsPort(timeoutMs: Long): Int? =
        withTimeoutOrNull(timeoutMs) { discoverTlsPortInternal() }

    /**
     * 解析第一个属于本机的 `_adb-tls-connect._tcp` 广播。同网络下其他车辆或手机也可能广播
     * 同名服务，执行解析得到的地址若不属于本机接口则忽略。每条退出路径都只停止一次发现，
     * 避免重复注册耗尽 NsdManager；每次只做一个解析（并行会被 NsdManager 拒绝）。
     */
    private suspend fun discoverTlsPortInternal(): Int? = suspendCancellableCoroutine { cont ->
        val nsd = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
        if (nsd == null) {
            cont.resume(null)
            return@suspendCancellableCoroutine
        }
        val stopped = AtomicBoolean(false)
        val resolving = AtomicBoolean(false)
        lateinit var discoveryListener: NsdManager.DiscoveryListener
        fun stopDiscovery() {
            if (stopped.compareAndSet(false, true)) {
                runCatching { nsd.stopServiceDiscovery(discoveryListener) }
                    .onFailure { Log.d(TAG, "mDNS stop failed: ${it.message}") }
            }
        }

        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                Log.d(TAG, "mDNS resolve failed: $errorCode")
                resolving.set(false)
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                if (!isLocalAddress(serviceInfo.host)) {
                    Log.d(TAG, "mDNS: ignoring foreign host ${serviceInfo.host}")
                    resolving.set(false)
                    return
                }
                stopDiscovery()
                cont.resumeIfActive(serviceInfo.port)
            }
        }
        discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "mDNS discovery start failed: $errorCode")
                stopped.set(true)
                cont.resumeIfActive(null)
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!resolving.compareAndSet(false, true)) return
                @Suppress("DEPRECATION")
                runCatching { nsd.resolveService(serviceInfo, resolveListener) }
                    .onFailure {
                        Log.d(TAG, "mDNS resolve rejected: ${it.message}")
                        resolving.set(false)
                    }
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {}
        }
        cont.invokeOnCancellation { stopDiscovery() }
        runCatching {
            nsd.discoverServices(TLS_CONNECT_SERVICE, NsdManager.PROTOCOL_DNS_SD, discoveryListener)
        }.onFailure {
            Log.w(TAG, "mDNS discovery not available: ${it.message}")
            stopped.set(true)
            cont.resumeIfActive(null)
        }
    }

    private fun CancellableContinuation<Int?>.resumeIfActive(value: Int?) {
        if (isActive) resume(value)
    }

    private fun isLocalAddress(host: InetAddress?): Boolean {
        if (host == null) return false
        if (host.isLoopbackAddress) return true
        return runCatching {
            NetworkInterface.getNetworkInterfaces().asSequence().any { iface ->
                iface.inetAddresses.asSequence().any { it.hostAddress == host.hostAddress }
            }
        }.getOrDefault(false)
    }

    override suspend fun restartTcpip(port: Int): String? =
        (restartTcpipDetailed(port) as? TcpipAttempt.Sent)?.answer

    override suspend fun restartTcpipDetailed(port: Int): TcpipAttempt = withContext(Dispatchers.IO) {
        val client = AdbProtocolClient(
            keyPair = keyStore.loadOrGenerate(),
            port = port,
            certificateProvider = { keyStore.loadOrGenerateCertificate() },
        )
        try {
            if (!client.connect()) {
                val failure = client.lastConnectFailure
                Log.w(TAG, "TLS connect to port $port refused: $failure")
                return@withContext if (failure == AdbConnectFailure.AUTH_REJECTED) {
                    TcpipAttempt.AuthRejected
                } else {
                    TcpipAttempt.Unreachable
                }
            }
            Log.i(TAG, "TLS connected on port $port")
            val answer = client.openService("tcpip:$CLASSIC_PORT")
            Log.i(TAG, "tcpip answer=${answer?.take(120)} (port $port)")
            TcpipAttempt.Sent(answer)
        } catch (e: Exception) {
            // 已连上后 adbd 切 TCP 模式会切断连接，回复丢失，按「已发出、等经典端口轮询」处理
            Log.w(TAG, "tcpip over TLS failed: ${e.message}")
            TcpipAttempt.Sent(null)
        } finally {
            runCatching { client.disconnect() }
        }
    }

    override suspend fun classicConnect(): Boolean = adbOnDeviceClient.connect().isSuccess

    override suspend fun isClassicConnected(): Boolean = adbOnDeviceClient.isConnected()

    override suspend fun ensureClassicReady(): Boolean = true

    private val a11yLock = Any()

    @Volatile
    private var lastA11yWriteElapsedMs: Long = -1L

    private fun elapsedRealtimeMs(): Long =
        runCatching { SystemClock.elapsedRealtime() }.getOrDefault(-1L)

    override fun isAccessibilityServiceBound(): Boolean {
        if (AdbDialogAutoAllowService.isConnected) return true
        return runCatching {
            val ours = ComponentName.unflattenFromString(AdbDialogAutoAllowService.COMPONENT)
                ?: return@runCatching false
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { ComponentName.unflattenFromString(it.id ?: "") == ours }
        }.getOrDefault(false)
    }

    /** 精简版没有 helper 守护进程：用进程内写入路径等价实现原版守护进程的启用与强制重绑。 */
    override suspend fun enableAccessibilityService(): Boolean = enableAccessibilityServiceInProcess()

    /**
     * 经经典通道的 shell uid 写入无障碍设置（对应原版 helper 守护进程的 `settings` 命令路径）：
     * 不依赖应用自身 WRITE_SECURE_SETTINGS；经典端口不可用或写入被拒时返回 false。
     */
    override suspend fun enableAccessibilityServiceViaShell(): Boolean {
        val component = AdbDialogAutoAllowService.COMPONENT
        val target = canonicalComponent(component)
        val cr = context.contentResolver
        val current = Settings.Secure.getString(cr, ENABLED_A11Y_SERVICES).orEmpty()
        val entries = current.split(':').filter { it.isNotEmpty() }
        val alreadyListed = entries.any { canonicalComponent(it) == target }
        val others = entries.filter { canonicalComponent(it) != target }
        if (alreadyListed) {
            if (!adbOnDeviceClient.putAccessibilitySecureSetting(ENABLED_A11Y_SERVICES, others.joinToString(":"))) {
                return false
            }
            delay(A11Y_REBIND_PAUSE_MS)
        }
        val refreshed = Settings.Secure.getString(cr, ENABLED_A11Y_SERVICES).orEmpty()
        val othersNow = refreshed.split(':').filter { it.isNotEmpty() && canonicalComponent(it) != target }
        val targetList = (othersNow + component).joinToString(":")
        if (!adbOnDeviceClient.putAccessibilitySecureSetting(ENABLED_A11Y_SERVICES, targetList)) return false
        if (!adbOnDeviceClient.putAccessibilitySecureSetting(ACCESSIBILITY_ENABLED, "1")) return false
        val after = Settings.Secure.getString(cr, ENABLED_A11Y_SERVICES).orEmpty().split(':')
        val listed = after.any { it.isNotEmpty() && canonicalComponent(it) == target }
        val on = Settings.Secure.getInt(cr, ACCESSIBILITY_ENABLED, 0) == 1
        Log.i(TAG, "a11y via shell: others=${othersNow.size} listed=$listed accessibility_enabled=$on")
        return listed && on
    }

    /**
     * 在进程内写入无障碍服务列表（对应原版 A11yDaemon 的进程内路径）：组件已在列表中时先
     * 移除、短暂等待框架解绑、重读共享列表后再写回；不在列表中（如冷启动）直接追加。
     * Settings.Secure.getString 未设置和读取失败都返回 null，只有 AccessibilityManager 确认
     * 当前零个无障碍服务时，才把 null 当空串处理；否则不写入。
     */
    private fun readEnabledA11yServicesSafe(): String? {
        Settings.Secure.getString(context.contentResolver, ENABLED_A11Y_SERVICES)?.let { return it }
        val confirmedEmpty = runCatching {
            val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                ?: return@runCatching false
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)?.isEmpty() == true
        }.getOrDefault(false)
        return if (confirmedEmpty) "" else null
    }

    override fun enableAccessibilityServiceInProcess(): Boolean = synchronized(a11yLock) {
        if (isAccessibilityServiceBound()) {
            Log.i(TAG, "a11y in-process: already bound, skipping rewrite")
            return@synchronized true
        }
        enableAccessibilityServiceInProcessLocked()
    }

    private fun enableAccessibilityServiceInProcessLocked(): Boolean = runCatching {
        val cr = context.contentResolver
        val component = AdbDialogAutoAllowService.COMPONENT
        val target = canonicalComponent(component)
        val current = readEnabledA11yServicesSafe() ?: run {
            Log.w(TAG, "a11y in-process: list unreadable or active services present, nothing written")
            return@runCatching false
        }
        val entries = current.split(':').filter { it.isNotEmpty() }
        val alreadyListed = entries.any { canonicalComponent(it) == target }
        val others = entries.filter { canonicalComponent(it) != target }
        if (alreadyListed && isFreshInProcessWrite()) {
            val enabledOk = Settings.Secure.getInt(cr, ACCESSIBILITY_ENABLED, 0) == 1 ||
                Settings.Secure.putInt(cr, ACCESSIBILITY_ENABLED, 1)
            Log.i(TAG, "a11y in-process: freshly listed, waiting for bind instead of remove-readd (on=$enabledOk)")
            return@runCatching enabledOk
        }
        val now = if (alreadyListed) {
            if (isAccessibilityServiceBound()) {
                Log.i(TAG, "a11y in-process: bound during settings read, skipping remove-readd")
                return@runCatching true
            }
            removeAndRefreshOthers(cr, target, others) ?: return@runCatching false
        } else {
            others
        }
        writeAndVerifyA11yComponent(cr, now, component, target)
    }.onFailure { Log.w(TAG, "a11y in-process enable failed: ${it.message}") }.getOrDefault(false)

    private fun removeAndRefreshOthers(
        cr: ContentResolver,
        target: String,
        others: List<String>,
    ): List<String>? {
        if (!Settings.Secure.putString(cr, ENABLED_A11Y_SERVICES, others.joinToString(":"))) {
            return null
        }
        Thread.sleep(A11Y_REBIND_PAUSE_MS)
        // 重读：等待期间其他应用或系统可能改过共享列表；读取失败必须按失败处理，不能写回旧快照
        val refreshed = readEnabledA11yServicesSafe() ?: run {
            Log.w(TAG, "a11y in-process: list unreadable or active services present after pause, nothing written")
            return null
        }
        return refreshed.split(':').filter { it.isNotEmpty() && canonicalComponent(it) != target }
    }

    private fun writeAndVerifyA11yComponent(
        cr: ContentResolver,
        others: List<String>,
        component: String,
        target: String,
    ): Boolean {
        if (!Settings.Secure.putString(cr, ENABLED_A11Y_SERVICES, (others + component).joinToString(":"))) {
            return false
        }
        if (!Settings.Secure.putInt(cr, ACCESSIBILITY_ENABLED, 1)) return false
        val after = Settings.Secure.getString(cr, ENABLED_A11Y_SERVICES).orEmpty().split(':')
        val listed = after.any { it.isNotEmpty() && canonicalComponent(it) == target }
        val on = Settings.Secure.getInt(cr, ACCESSIBILITY_ENABLED, 0) == 1
        if (listed && on) {
            val elapsed = elapsedRealtimeMs()
            if (elapsed >= 0L) lastA11yWriteElapsedMs = elapsed
        }
        Log.i(TAG, "a11y in-process: others=${others.size} listed=$listed accessibility_enabled=$on")
        return listed && on
    }

    private fun isFreshInProcessWrite(): Boolean {
        val writtenAt = lastA11yWriteElapsedMs
        val nowElapsed = elapsedRealtimeMs()
        return writtenAt >= 0L && nowElapsed >= 0L && (nowElapsed - writtenAt) in 0L until FRESH_A11Y_WRITE_GRACE_MS
    }

    override suspend fun awaitAccessibilityServiceBound(timeoutMs: Long): Boolean {
        val deadline = monotonicMs() + timeoutMs
        while (true) {
            if (isAccessibilityServiceBound()) return true
            if (monotonicMs() >= deadline) return false
            delay(A11Y_BIND_POLL_MS)
        }
    }

    override fun readAdbEnabled(): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, ADB_ENABLED, 0) }.getOrDefault(0)

    override fun writeAdbEnabled(value: Int): Boolean =
        runCatching { Settings.Global.putInt(context.contentResolver, ADB_ENABLED, value) }
            .onFailure { Log.w(TAG, "write adb_enabled=$value failed: ${it.message}") }
            .getOrDefault(false)

    override fun readAdbAllowedConnectionTime(): Long =
        runCatching { Settings.Global.getLong(context.contentResolver, ADB_ALLOWED_CONNECTION_TIME, -1L) }
            .getOrDefault(-1L)

    override fun writeAdbAllowedConnectionTime(valueMs: Long): Boolean =
        runCatching { Settings.Global.putLong(context.contentResolver, ADB_ALLOWED_CONNECTION_TIME, valueMs) }
            .onFailure { Log.w(TAG, "write adb_allowed_connection_time=$valueMs failed: ${it.message}") }
            .getOrDefault(false)

    /** 与 tlsPortFromProperty 相同的反射方式；`SystemProperties.get` 对不存在的 key 返回空串。 */
    override fun readBydAdbProp(key: String): String? = runCatching {
        val getter = Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
        (getter.invoke(null, key) as? String)?.takeIf { it.isNotEmpty() }
    }.onFailure { Log.d(TAG, "read $key failed: ${it.message}") }.getOrNull()

    /** SELinux 或属性服务拒绝调用时 SystemProperties.set 会抛异常。 */
    override fun writeBydAdbProp(key: String, value: String): Boolean = runCatching {
        Class.forName("android.os.SystemProperties")
            .getMethod("set", String::class.java, String::class.java)
            .invoke(null, key, value)
        true
    }.onFailure { Log.i(TAG, "set $key=$value refused: ${(it.cause ?: it).message}") }.getOrDefault(false)

    override suspend fun sleep(ms: Long) = delay(ms)

    override fun nowMs(): Long = System.currentTimeMillis()

    override fun monotonicMs(): Long {
        val elapsed = elapsedRealtimeMs()
        return if (elapsed >= 0L) elapsed else System.nanoTime() / 1_000_000L
    }

    override fun bootCount(): Int = runCatching {
        Settings.Global.getInt(
            context.contentResolver,
            Settings.Global.BOOT_COUNT,
            AdbRestorePreferences.UNKNOWN_BOOT_COUNT,
        )
    }.getOrDefault(AdbRestorePreferences.UNKNOWN_BOOT_COUNT)

    override fun sdkInt(): Int = Build.VERSION.SDK_INT

    companion object {
        const val CLASSIC_PORT = 5555
        private const val ADB_WIFI_ENABLED = "adb_wifi_enabled"
        private const val ADB_ENABLED = "adb_enabled"
        // Android 会吊销 7 天未使用的 ADB 密钥（默认值）；0 表示永不过期
        private const val ADB_ALLOWED_CONNECTION_TIME = "adb_allowed_connection_time"
        private const val ENABLED_A11Y_SERVICES = "enabled_accessibility_services"
        private const val ACCESSIBILITY_ENABLED = "accessibility_enabled"
        // 与原版一致：移除与重加之间等待 0.2s，让框架感知解绑
        private const val A11Y_REBIND_PAUSE_MS = 200L
        // 必须大于 A11Y_BIND_TIMEOUT_MS(6s) + 早期重试波(2/5/10s)，避免冷启动绑定被冷却重试打断
        private const val FRESH_A11Y_WRITE_GRACE_MS = 30_000L
        private const val A11Y_BIND_POLL_MS = 200L
        private const val TLS_CONNECT_SERVICE = "_adb-tls-connect._tcp"
        private const val ADB_TLS_PORT_PROP = "service.adb.tls.port"
        // Wi-Fi 已连接但拿不到网络标识（无定位权限/BSSID 被屏蔽）时，退化为「某网络」
        private const val UNKNOWN_NETWORK = "wifi"
        // 无障碍绑定卡死自恢复（force-stop + 拉起）的冷却记录，避免反复重启应用
        private const val A11Y_RECOVERY_PREFS = "evreport_a11y_recovery"
        private const val KEY_A11Y_RECOVERY_AT = "last_at"
        private const val A11Y_RECOVERY_COOLDOWN_MS = 10 * 60 * 1000L
        private const val TAG = "AdbRestore"
    }
}

/** 把 `pkg/.Cls` 与 `pkg/pkg.Cls` 归一化为同一种写法（原版 helper 里的同名函数）。 */
private fun canonicalComponent(flattened: String): String {
    val sep = flattened.indexOf('/')
    if (sep < 0) return flattened
    val pkg = flattened.substring(0, sep)
    val cls = flattened.substring(sep + 1)
    val fqcn = if (cls.startsWith(".")) pkg + cls else cls
    return "$pkg/$fqcn"
}
