package cn.xianyum.evreport.service

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import cn.xianyum.evreport.MainActivity
import cn.xianyum.evreport.R
import cn.xianyum.evreport.SlimApp
import cn.xianyum.evreport.SlimState
import cn.xianyum.evreport.StartupLog
import cn.xianyum.evreport.adb.AdbConnectFailure
import cn.xianyum.evreport.telemetry.TelemetrySender
import cn.xianyum.evreport.vehicle.DiParsData
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 精简版唯一的前台服务：ADB 轮询 → 组 JSON → Webhook 上报。
 * - 未启用 Webhook 时只保持前台空转（3s 检查一次设置），不访问 ADB。
 * - 轮询间隔与发送节奏对齐：行驶 1s / 充电 8s / 停车 30s；失败后 60s 冷却。
 */
class TelemetryService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var locationManager: LocationManager? = null
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var restoreReceiver: BroadcastReceiver? = null

    @Volatile private var lastLocation: Location? = null
    @Volatile private var locationRegistered: Boolean = false

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) {
            lastLocation = location
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) { }

        override fun onProviderEnabled(provider: String) { }

        override fun onProviderDisabled(provider: String) { }
    }

    override fun onCreate() {
        super.onCreate()
        stopping = false
        SlimState.serviceRunning = true
        StartupLog.append(applicationContext, "服务启动（pid=${android.os.Process.myPid()}）")
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        acquireWakeLock()
        registerLocationUpdates()
        registerRestoreTriggers()
        scheduleWatchdog(applicationContext)
        startLoop()
        // 服务启动（含开机自启）即触发一次自动恢复：经典端口可用时顺手完成自授权，
        // 端口被关闭时则走无线调试恢复 5555
        val restoreManager = SlimApp.get(applicationContext).restoreManager
        restoreManager.requestAttempt("service_start")
        // 无障碍服务自愈与恢复流程解耦：系统绑定是异步的，需验证真实绑定状态并重试
        restoreManager.requestAccessibilitySelfHeal("service_start")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        stopping = false
        // startForegroundService 每次调用都要求服务及时处于前台态；已在前台时重复调用无副作用
        runCatching { startForeground(NOTIFICATION_ID, buildNotification()) }
        scheduleWatchdog(applicationContext)
        return START_STICKY
    }

    /** 从最近任务划掉应用时，前台服务继续运行并补一次保活调度。 */
    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.i(TAG, "task removed, keeping foreground service alive")
        StartupLog.append(applicationContext, "任务被划掉，保持服务")
        runCatching { start(applicationContext) }
        scheduleWatchdog(applicationContext)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        SlimState.serviceRunning = false
        StartupLog.append(
            applicationContext,
            if (stopping) "服务主动停止" else "服务被销毁（非主动），3 秒后闹钟拉起",
        )
        job?.cancel()
        scope.cancel()
        runCatching { locationManager?.removeUpdates(locationListener) }
        unregisterRestoreTriggers()
        releaseWakeLock()
        // 非主动停止（被系统回收等）时用闹钟兜底拉起，配合 START_STICKY 保证常驻
        if (!stopping) scheduleRestart(applicationContext)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startLoop() {
        val app = SlimApp.get(applicationContext)
        job = scope.launch {
            var consecutiveNull = 0
            var adbOnline = false
            while (isActive) {
                // 未启用 Webhook：空转，不访问 ADB
                if (!app.settings.webhookEnabled || app.settings.webhookUrl.isBlank()) {
                    SlimState.cadence = "IDLE"
                    delay(IDLE_DELAY_MS)
                    continue
                }

                if (!app.adbClient.isConnected()) SlimState.adbStatus = "CONNECTING"
                val reading = runCatching { app.reader.fetch() }.getOrNull()
                if (reading == null) {
                    if (adbOnline || consecutiveNull == 0) {
                        StartupLog.append(applicationContext, "ADB 不可用，等待恢复")
                        adbOnline = false
                    }
                    updateAdbStatusAfterFailure(app)
                    // 首次失败立即触发一次自动恢复，之后每 6 次失败（约 2~3 分钟）再触发
                    if (consecutiveNull == 0 || consecutiveNull % 6 == 0) {
                        app.restoreManager.requestAttempt("adb_down")
                    }
                    consecutiveNull++
                    delay(minOf(5_000L * consecutiveNull, 30_000L))
                    continue
                }
                consecutiveNull = 0
                if (!adbOnline) {
                    adbOnline = true
                    StartupLog.append(applicationContext, "ADB 已连接，开始上报")
                    // ADB 恢复后补一次无障碍自愈：覆盖安装/重启后卡在未绑定、且此前无 ADB 通道无法 force-stop 恢复的情况
                    app.restoreManager.requestAccessibilitySelfHeal("adb_connected")
                }
                if (SlimState.adbStatus != "OK") {
                    SlimState.adbStatus = "OK"
                    SlimState.adbError = ""
                }

                val now = System.currentTimeMillis()
                SlimState.lastPollAt = now

                // 定位权限可能在服务启动后才授予：每个 tick 尝试补注册一次
                if (app.settings.webhookSendLocation) registerLocationUpdates()
                val location = if (app.settings.webhookSendLocation) freshLocation(now) else null
                if (location != null) {
                    SlimState.lastLat = location.latitude
                    SlimState.lastLon = location.longitude
                    if (location.hasBearing()) SlimState.lastHeading = location.bearing.toDouble()
                }

                runCatching { app.sender.onSample(reading, location, now) }
                    .onFailure { Log.w(TAG, "send tick failed: ${it.message}") }

                // 轮询间隔与发送节奏对齐，避免无意义的 ADB 读取
                delay(sendIntervalMs(reading.data))
            }
        }
    }

    private fun sendIntervalMs(data: DiParsData): Long =
        TelemetrySender.intervalSec(TelemetrySender.classify(data)) * 1000L

    /** 重启后自动恢复 ADB 的被动触发点：Wi-Fi 可用/校验通过、亮屏/解锁。 */
    private fun registerRestoreTriggers() {
        val app = SlimApp.get(applicationContext)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val trigger = if (intent?.action == Intent.ACTION_USER_PRESENT) "user_present" else "screen_on"
                app.restoreManager.requestAttempt(trigger)
                app.restoreManager.requestAccessibilitySelfHeal(trigger)
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        runCatching { registerReceiver(receiver, filter) }
            .onSuccess { restoreReceiver = receiver }
            .onFailure { Log.w(TAG, "restore screen receiver failed: ${it.message}") }

        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                app.restoreManager.requestAttempt("wifi_available")
            }

            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                if (capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) {
                    app.restoreManager.requestAttempt("wifi")
                }
            }
        }
        runCatching { cm.registerDefaultNetworkCallback(callback) }
            .onSuccess { networkCallback = callback }
            .onFailure { Log.w(TAG, "restore network callback failed: ${it.message}") }
    }

    private fun unregisterRestoreTriggers() {
        runCatching { restoreReceiver?.let { unregisterReceiver(it) } }
        restoreReceiver = null
        runCatching {
            networkCallback?.let {
                (getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager)
                    ?.unregisterNetworkCallback(it)
            }
        }
        networkCallback = null
    }

    private suspend fun updateAdbStatusAfterFailure(app: SlimApp) {
        if (app.adbClient.isConnected()) {
            SlimState.adbStatus = "OK"
            return
        }
        when (app.adbClient.lastConnectFailure()) {
            AdbConnectFailure.AUTH_REJECTED -> {
                SlimState.adbStatus = "NO_ACCESS"
                SlimState.adbError = "ADB 未授权：请在车机弹出的对话框中点 Allow"
            }
            AdbConnectFailure.UNREACHABLE -> {
                SlimState.adbStatus = "NOT_ENABLED"
                SlimState.adbError = "ADB 端口 5555 未开启，请在 DiLink 开发者设置中打开无线 ADB 调试"
            }
            null -> {
                SlimState.adbStatus = "NOT_ENABLED"
                SlimState.adbError = "ADB 不可用"
            }
        }
    }

    private fun freshLocation(nowMs: Long): Location? {
        val loc = lastLocation ?: lastKnownFromSystem()
        return loc?.takeIf { it.time in (nowMs - LOCATION_FRESH_MS)..nowMs }
    }

    private fun lastKnownFromSystem(): Location? {
        val fine = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return null
        val lm = locationManager ?: return null
        return runCatching { lm.getLastKnownLocation(LocationManager.GPS_PROVIDER) }.getOrNull()
            ?: runCatching { lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER) }.getOrNull()
    }

    private fun registerLocationUpdates() {
        if (locationRegistered) return
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return
        locationManager = lm
        try {
            lm.requestLocationUpdates(
                LocationManager.GPS_PROVIDER,
                1000L,
                0f,
                locationListener,
                Looper.getMainLooper(),
            )
            // 仅在注册成功后置位；失败（GPS 未就绪 / 无权限等）保留重试机会
            locationRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "location updates unavailable: ${e.message}")
        }
        locationManager?.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { lastLocation = it }
    }

    private fun acquireWakeLock() {
        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "bydmateslim:telemetry").apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun releaseWakeLock() {
        runCatching { wakeLock?.takeIf { it.isHeld }?.release() }
        wakeLock = null
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(CHANNEL_ID, "遥感上报", NotificationManager.IMPORTANCE_LOW)
            channel.description = "Webhook 遥感上传服务"
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("遥感数据上传服务运行中")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "TelemetryService"
        private const val CHANNEL_ID = "telemetry"
        private const val NOTIFICATION_ID = 1001
        private const val IDLE_DELAY_MS = 3_000L
        private const val LOCATION_FRESH_MS = 60_000L
        private const val ACTION_WATCHDOG = "cn.xianyum.evreport.action.WATCHDOG"
        private const val ACTION_RESTART = "cn.xianyum.evreport.action.RESTART"
        private const val WATCHDOG_REQUEST_CODE = 1001
        private const val RESTART_REQUEST_CODE = 1002
        private const val WATCHDOG_INTERVAL_MS = AlarmManager.INTERVAL_FIFTEEN_MINUTES
        private const val RESTART_DELAY_MS = 3_000L

        /** 标记主动 stop()，避免 onDestroy 把主动停止又拉起来。 */
        @Volatile
        private var stopping = false

        fun start(context: Context) {
            context.startForegroundService(Intent(context, TelemetryService::class.java))
        }

        fun stop(context: Context) {
            stopping = true
            context.stopService(Intent(context, TelemetryService::class.java))
        }

        /** 每 15 分钟由系统闹钟兜底检查一次：服务若被杀，广播会重新拉起。 */
        fun scheduleWatchdog(context: Context) {
            runCatching {
                val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val pending = PendingIntent.getBroadcast(
                    context,
                    WATCHDOG_REQUEST_CODE,
                    Intent(context, BootReceiver::class.java).setAction(ACTION_WATCHDOG),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                am.setInexactRepeating(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + WATCHDOG_INTERVAL_MS,
                    WATCHDOG_INTERVAL_MS,
                    pending,
                )
            }
        }

        /** 服务被非主动销毁或启动失败时延迟几秒用闹钟重新拉起（进程被杀后闹钟依然有效）。 */
        fun scheduleRestart(context: Context) {
            runCatching {
                val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val pending = PendingIntent.getBroadcast(
                    context,
                    RESTART_REQUEST_CODE,
                    Intent(context, BootReceiver::class.java).setAction(ACTION_RESTART),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                am.set(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP,
                    SystemClock.elapsedRealtime() + RESTART_DELAY_MS,
                    pending,
                )
            }
        }
    }
}
