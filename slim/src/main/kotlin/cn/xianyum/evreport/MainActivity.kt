package cn.xianyum.evreport

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import cn.xianyum.evreport.adb.AdbConnectFailure
import cn.xianyum.evreport.adb.AdbDialogAutoAllowService
import cn.xianyum.evreport.service.BootReceiver
import cn.xianyum.evreport.service.TelemetryService
import cn.xianyum.evreport.telemetry.WebhookResult
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * 全部设置界面 = 单个 HTML（assets/settings.html），通过 WebView + AndroidBridge 与原生交互。
 * 桥接方法见 webhook-settings.html 顶部的接入契约注释。
 */
class MainActivity : Activity() {

    private lateinit var webView: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0d1117"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = false
            }
            addJavascriptInterface(Bridge(), "AndroidBridge")
        }
        setContentView(webView)
        webView.loadUrl("file:///android_asset/settings.html")
        requestRuntimePermissions()
        TelemetryService.start(this)
    }

    override fun onDestroy() {
        webView.removeJavascriptInterface("AndroidBridge")
        webView.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    private fun requestRuntimePermissions() {
        val wanted = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            wanted.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            wanted.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), REQ_PERMISSIONS)
    }

    /** 暴露给设置页的 JS 桥（@JavascriptInterface 方法运行在 WebView 后台线程）。 */
    inner class Bridge {

        private fun app(): SlimApp = SlimApp.get(applicationContext)

        @JavascriptInterface
        fun getState(): String {
            val app = app()
            return SlimState.stateJson(
                app.settings,
                app.restoreManager.state.value,
                isAccessibilityServiceEnabled(),
                isBootAutoStartEnabled(),
                currentMemoryMb(),
                currentCpuPercent(),
            ).toString()
        }

        @JavascriptInterface
        fun saveSettings(json: String): String {
            return try {
                val err = app().settings.applyJson(JSONObject(json))
                if (err != null) {
                    JSONObject().put("ok", false).put("error", err).toString()
                } else {
                    TelemetryService.start(applicationContext)
                    JSONObject().put("ok", true).toString()
                }
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("error", e.message ?: "参数错误").toString()
            }
        }

        @JavascriptInterface
        fun connectAdb(): String {
            val application = app()
            SlimState.adbStatus = "CONNECTING"
            SlimState.adbError = ""
            SlimApp.scope.launch {
                val result = application.adbClient.connect()
                if (result.isSuccess) {
                    SlimState.adbStatus = "OK"
                    SlimState.adbError = ""
                    // 经典端口刚连通：触发一次恢复流程（自授予 WRITE_SECURE_SETTINGS、启用无障碍、关闭密钥过期）
                    application.restoreManager.requestAttempt("settings")
                } else {
                    SlimState.adbStatus = when (application.adbClient.lastConnectFailure()) {
                        AdbConnectFailure.AUTH_REJECTED -> "NO_ACCESS"
                        AdbConnectFailure.UNREACHABLE -> "NOT_ENABLED"
                        null -> "UNKNOWN"
                    }
                    SlimState.adbError = result.exceptionOrNull()?.message ?: "ADB 连接失败"
                }
            }
            return JSONObject().put("ok", true).toString()
        }

        @JavascriptInterface
        fun openAdbSettings() {
            runOnUiThread {
                val opened = runCatching {
                    startActivity(
                        Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                    true
                }.getOrDefault(false)
                if (!opened) {
                    runCatching {
                        startActivity(
                            Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    }
                }
            }
        }

        @JavascriptInterface
        fun testSend(json: String): String {
            return try {
                val form = JSONObject(json)
                val url = form.optString("url", "").trim()
                val headers = parseHeaders(form.optJSONArray("headers"))
                if (url.isEmpty() || !SlimSettings.isAllowedUrl(url)) {
                    return JSONObject().put("ok", false).put("code", 0)
                        .put("error", "URL 需以 http:// 或 https:// 开头")
                        .toString()
                }
                val payload = buildTestPayload(form)
                SlimState.lastSentPayloadJson = payload.toString()
                when (val r = runBlocking { app().webhook.send(url, headers, payload) }) {
                    is WebhookResult.Success -> {
                        val now = System.currentTimeMillis()
                        SlimState.lastSendAt = now
                        SlimState.lastHttpCode = r.code
                        SlimState.lastError = ""
                        SlimState.addLog(SlimState.SendLog(now, r.code, true, r.latencyMs, "测试发送成功"))
                        JSONObject().put("ok", true).put("code", r.code).put("latencyMs", r.latencyMs).toString()
                    }
                    is WebhookResult.Failure -> {
                        SlimState.lastHttpCode = r.code
                        SlimState.lastError = r.message
                        SlimState.addLog(SlimState.SendLog(System.currentTimeMillis(), r.code, false, 0L, r.message))
                        JSONObject().put("ok", false).put("code", r.code).put("error", r.message).toString()
                    }
                }
            } catch (e: Exception) {
                JSONObject().put("ok", false).put("code", 0).put("error", e.message ?: "测试发送失败").toString()
            }
        }

        @JavascriptInterface
        fun restartPolling(): String {
            TelemetryService.start(applicationContext)
            return JSONObject().put("ok", true).toString()
        }
    }

    @Volatile private var lastCpuTimeMs: Long = 0L
    @Volatile private var lastCpuWallMs: Long = 0L

    /** 本进程内存占用（PSS，含 Java 堆与原生内存）。 */
    private fun currentMemoryMb(): Double {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return 0.0
        val infos = runCatching {
            am.getProcessMemoryInfo(intArrayOf(android.os.Process.myPid()))
        }.getOrNull() ?: return 0.0
        val pssKb = infos.firstOrNull()?.totalPss ?: 0
        return pssKb / 1024.0
    }

    /** 本进程 CPU 占用百分比：两次刷新间进程 CPU 时间增量 / 墙钟增量 / 核心数。 */
    private fun currentCpuPercent(): Double {
        val cpuMs = android.os.Process.getElapsedCpuTime()
        val wallMs = SystemClock.elapsedRealtime()
        val prevCpu = lastCpuTimeMs
        val prevWall = lastCpuWallMs
        lastCpuTimeMs = cpuMs
        lastCpuWallMs = wallMs
        if (prevWall == 0L || prevCpu == 0L) return 0.0
        val wallDelta = wallMs - prevWall
        if (wallDelta <= 0L) return 0.0
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val percent = (cpuMs - prevCpu) * 100.0 / (wallDelta * cores)
        return percent.coerceIn(0.0, 100.0)
    }

    /** 本应用的无障碍服务是否已在系统无障碍列表里启用。 */
    private fun isAccessibilityServiceEnabled(): Boolean {
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return false
        val ours = ComponentName.unflattenFromString(AdbDialogAutoAllowService.COMPONENT) ?: return false
        return runCatching {
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { ComponentName.unflattenFromString(it.id ?: "") == ours }
        }.getOrDefault(false)
    }

    /** 开机自启状态：BootReceiver 组件未被禁用、具备开机广播权限且系统能解析到该接收器。 */
    private fun isBootAutoStartEnabled(): Boolean {
        val component = ComponentName(this, BootReceiver::class.java)
        val enabledState = packageManager.getComponentEnabledSetting(component)
        if (enabledState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
            enabledState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
            enabledState == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
        ) {
            return false
        }
        if (checkSelfPermission(Manifest.permission.RECEIVE_BOOT_COMPLETED) != PackageManager.PERMISSION_GRANTED) {
            return false
        }
        val probe = Intent(Intent.ACTION_BOOT_COMPLETED).setPackage(packageName)
        return packageManager.queryBroadcastReceivers(probe, 0).any {
            val info = it.activityInfo ?: return@any false
            info.packageName == packageName && info.name.endsWith("BootReceiver")
        }
    }

    private fun parseHeaders(arr: JSONArray?): List<Pair<String, String>> {
        if (arr == null) return emptyList()
        val list = ArrayList<Pair<String, String>>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val key = o.optString("key", "").trim()
            val value = o.optString("value", "").trim()
            if (key.isNotEmpty() && value.isNotEmpty()) list.add(key to value)
        }
        return list
    }

    /** 测试发送载荷：优先用最近一次真实快照，没有则用最小示例。 */
    private fun buildTestPayload(form: JSONObject): JSONObject {
        val current = runCatching { JSONObject(SlimState.payloadJson) }.getOrNull()
        val payload = if (current != null && current.length() > 0) {
            JSONObject(current.toString())
        } else {
            JSONObject().put("soc", 67).put("speed", 0).put("power", 0.0)
        }
        payload.put("utc", System.currentTimeMillis() / 1000L)
        val rawCapacity = form.optDouble("capacityKwh", SlimSettings.DEFAULT_BATTERY_CAPACITY)
        val capacity = if (rawCapacity.isNaN() || rawCapacity <= 0.0) {
            SlimSettings.DEFAULT_BATTERY_CAPACITY
        } else {
            rawCapacity
        }
        payload.put("capacity", capacity)
        val model = form.optString("carModel", "").trim()
        if (model.isNotEmpty()) payload.put("plate", model) else payload.remove("plate")
        if (form.optBoolean("sendLocation", true)) {
            SlimState.lastLat?.let { payload.put("lat", it) }
            SlimState.lastLon?.let { payload.put("lon", it) }
            SlimState.lastHeading?.let { payload.put("heading", it) }
        } else {
            payload.remove("lat")
            payload.remove("lon")
            payload.remove("heading")
        }
        return payload
    }

    companion object {
        private const val REQ_PERMISSIONS = 1001
    }
}
