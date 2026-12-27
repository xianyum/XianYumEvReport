package cn.xianyum.evreport

import android.app.Application
import android.content.Context
import cn.xianyum.evreport.adb.AdbKeyStore
import cn.xianyum.evreport.adb.AdbOnDeviceClient
import cn.xianyum.evreport.adb.AdbRestoreManager
import cn.xianyum.evreport.adb.AdbRestorePreferencesImpl
import cn.xianyum.evreport.adb.AndroidAdbRestoreSystem
import cn.xianyum.evreport.telemetry.TelemetrySender
import cn.xianyum.evreport.telemetry.WebhookTelemetryClient
import cn.xianyum.evreport.vehicle.AutoserviceClient
import cn.xianyum.evreport.vehicle.VehicleKindMonitor
import cn.xianyum.evreport.vehicle.VehicleReader
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** 精简版应用入口：手写单例依赖（替代原项目的 Hilt 注入）。 */
class SlimApp : Application() {

    lateinit var settings: SlimSettings
        private set
    lateinit var keyStore: AdbKeyStore
        private set
    lateinit var adbClient: AdbOnDeviceClient
        private set
    lateinit var restoreManager: AdbRestoreManager
        private set
    lateinit var reader: VehicleReader
        private set
    lateinit var webhook: WebhookTelemetryClient
        private set
    lateinit var sender: TelemetrySender
        private set

    override fun onCreate() {
        super.onCreate()
        settings = SlimSettings(this)
        keyStore = AdbKeyStore(this)
        adbClient = AdbOnDeviceClient(keyStore)
        // 重启后自动恢复 ADB：固定开启，无前端开关（原版 AdbRestoreManager 精简移植）
        val restoreSystem = AndroidAdbRestoreSystem(this, keyStore, adbClient)
        restoreManager = AdbRestoreManager(AdbRestorePreferencesImpl(this), restoreSystem, scope)
        val autoservice = AutoserviceClient(adbClient)
        val vehicleKindMonitor = VehicleKindMonitor(this, autoservice)
        reader = VehicleReader(autoservice, vehicleKindMonitor)
        val http = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()
        webhook = WebhookTelemetryClient(http)
        sender = TelemetrySender(settings, webhook)
    }

    companion object {
        /** 应用级协程作用域（ADB 连接、自动恢复重试等后台任务）。 */
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        fun get(context: Context): SlimApp = context.applicationContext as SlimApp
    }
}
