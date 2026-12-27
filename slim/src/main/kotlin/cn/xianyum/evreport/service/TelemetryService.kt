package cn.xianyum.evreport.service

import android.Manifest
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
import android.util.Log
import cn.xianyum.evreport.MainActivity
import cn.xianyum.evreport.R
import cn.xianyum.evreport.SlimApp
import cn.xianyum.evreport.SlimState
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
        SlimState.serviceRunning = true
        createNotificationChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        acquireWakeLock()
        registerLocationUpdates()
        registerRestoreTriggers()
        startLoop()
        // 服务启动（含开机自启）即触发一次自动恢复：经典端口可用时顺手完成自授权，
        // 端口被关闭时则走无线调试恢复 5555
        SlimApp.get(applicationContext).restoreManager.requestAttempt("service_start")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        SlimState.serviceRunning = false
        job?.cancel()
        scope.cancel()
        runCatching { locationManager?.removeUpdates(locationListener) }
        unregisterRestoreTriggers()
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun startLoop() {
        val app = SlimApp.get(applicationContext)
        job = scope.launch {
            var consecutiveNull = 0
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
        } catch (e: Exception) {
            Log.w(TAG, "location updates unavailable: ${e.message}")
        }
        locationManager?.getLastKnownLocation(LocationManager.GPS_PROVIDER)?.let { lastLocation = it }
        locationRegistered = true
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

        fun start(context: Context) {
            context.startForegroundService(Intent(context, TelemetryService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, TelemetryService::class.java))
        }
    }
}
