package cn.xianyum.evreport

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import cn.xianyum.evreport.adb.AdbConnectFailure
import cn.xianyum.evreport.adb.AdbDialogAutoAllowService
import cn.xianyum.evreport.service.BootReceiver
import cn.xianyum.evreport.service.TelemetryService
import cn.xianyum.evreport.telemetry.WebhookResult
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 全部设置界面 = 单个 HTML（assets/settings.html），通过 WebView + AndroidBridge 与原生交互。
 * 桥接方法见 webhook-settings.html 顶部的接入契约注释。
 */
class MainActivity : Activity() {

    private var webView: WebView? = null

    /** 离开页面时从 WebView 抓取的未保存表单草稿，重建页面后在 onPageFinished 回填。 */
    private var pendingDraft: String? = null

    /** 等待页面加载完成后用页面居中轻提示展示的消息（导出 / 导入结果）。 */
    private var pendingNotice: String? = null
    private var webViewLoaded = false
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 上次由设置页触发无障碍自愈的时间（elapsedRealtime），用于节流。 */
    @Volatile private var lastA11yHealAtMs = 0L

    /** 设置页 UI 状态偏好（上次提醒过的应用版本号等）。 */
    private val uiPrefs by lazy { getSharedPreferences(PREFS_UI, MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestRuntimePermissions()
        TelemetryService.start(this)
    }

    override fun onStart() {
        super.onStart()
        retryAccessibilityIfNeeded()
        if (webView == null) attachWebView()
    }

    override fun onStop() {
        super.onStop()
        detachWebView()
    }

    override fun onDestroy() {
        detachWebView()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        val wv = webView
        if (wv != null && wv.canGoBack()) wv.goBack() else super.onBackPressed()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun attachWebView() {
        val wv = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0d1117"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean = false

                override fun onPageFinished(view: WebView, url: String) {
                    if (view !== webView) return
                    val draft = pendingDraft
                    if (draft != null) {
                        pendingDraft = null
                        view.evaluateJavascript(
                            "window.__restoreDraft && window.__restoreDraft(${JSONObject.quote(draft)})",
                            null,
                        )
                    }
                    webViewLoaded = true
                    val notice = pendingNotice
                    if (notice != null) {
                        pendingNotice = null
                        view.evaluateJavascript("window.__showNotice && window.__showNotice(${JSONObject.quote(notice)})", null)
                    }
                }
            }
            addJavascriptInterface(Bridge(), "AndroidBridge")
        }
        webView = wv
        webViewLoaded = false
        setContentView(wv)
        wv.loadUrl(SETTINGS_URL)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_EXPORT -> SlimApp.scope.launch {
                val error = writeSettingsExport(uri)
                runOnUiThread { notifyPage(error ?: "配置已导出", ok = error == null) }
            }
        }
    }

    private fun startConfigExport() {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/json"
            putExtra(Intent.EXTRA_TITLE, "evreport-settings-$stamp.json")
        }
        // 部分车机固件裁掉了系统文件选择器（DocumentsUI），此时直接导出到下载目录
        val launched = runCatching { startActivityForResult(intent, REQ_EXPORT) }.isSuccess
        if (!launched) exportConfigToDownloads(stamp)
    }

    private fun buildSettingsExportJson(): JSONObject = JSONObject()
        .put("app", "XianYumEvReport")
        .put("version", 1)
        .put("exportedAt", System.currentTimeMillis() / 1000L)
        .put("settings", SlimApp.get(applicationContext).settings.toJson())

    /** 导出已保存的设置（不含页面未保存的草稿）；返回 null 表示成功。 */
    private fun writeSettingsExport(uri: Uri): String? = try {
        val out = contentResolver.openOutputStream(uri) ?: throw IllegalStateException("无法写入所选文件")
        out.use { it.write(buildSettingsExportJson().toString().toByteArray(Charsets.UTF_8)) }
        null
    } catch (e: Exception) {
        "导出失败：" + (e.message ?: "未知错误")
    }

    /** 无系统文件选择器时的导出：优先写入公共「下载」目录（MediaStore，无需存储权限），失败再写应用外部目录。 */
    private fun exportConfigToDownloads(stamp: String) {
        SlimApp.scope.launch {
            val name = "evreport-settings-$stamp.json"
            val bytes = buildSettingsExportJson().toString().toByteArray(Charsets.UTF_8)
            val saved = writeToDownloads(name, bytes) ?: writeToAppExternal(name, bytes)
            runOnUiThread {
                if (saved != null) {
                    notifyPage("已导出到 $saved", ok = true)
                } else {
                    notifyPage("导出失败：没有可用的存储位置", ok = false)
                }
            }
        }
    }

    private fun writeToDownloads(name: String, bytes: ByteArray): String? = try {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, "application/json")
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
        if (uri == null) {
            null
        } else {
            val out = contentResolver.openOutputStream(uri)
            if (out == null) {
                null
            } else {
                out.use { it.write(bytes) }
                "${Environment.DIRECTORY_DOWNLOADS}/$name"
            }
        }
    } catch (e: Exception) {
        null
    }

    private fun writeToAppExternal(name: String, bytes: ByteArray): String? = try {
        val dir = getExternalFilesDir(null)
        if (dir == null) {
            null
        } else {
            if (!dir.exists()) dir.mkdirs()
            val file = File(dir, name)
            file.writeBytes(bytes)
            file.absolutePath
        }
    } catch (e: Exception) {
        null
    }

    /**
     * 收集可导入的配置文件（下载目录里的 evreport-settings-*.json），返回
     * {"ok":true,"files":[{"uri","name","time"}]}，按修改时间倒序。
     * 车机没有可用的系统文件选择器（ACTION_OPEN_DOCUMENT 只会弹相册之类），改为应用内列表选择。
     */
    private fun collectImportFiles(): JSONObject {
        val files = ArrayList<JSONObject>()
        val seen = HashSet<String>()
        fun add(uri: Uri, name: String, timeMs: Long) {
            if (!seen.add(name)) return
            files.add(JSONObject().put("uri", uri.toString()).put("name", name).put("time", timeMs))
        }
        // 1) MediaStore 下载集合（应用自己导出的文件无需存储权限即可查询）
        runCatching {
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.DATE_MODIFIED,
            )
            contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                "${MediaStore.Downloads.DISPLAY_NAME} LIKE ?",
                arrayOf("evreport-settings%"),
                "${MediaStore.Downloads.DATE_MODIFIED} DESC",
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                val dateCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DATE_MODIFIED)
                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol) ?: continue
                    if (!name.endsWith(".json")) continue
                    val uri = ContentUris.withAppendedId(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        cursor.getLong(idCol),
                    )
                    add(uri, name, cursor.getLong(dateCol) * 1000L)
                }
            }
        }
        // 2) 公共下载目录直接扫描（有存储权限时可看到从 U 盘/其他途径拷入的文件）
        runCatching {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            dir.listFiles { file ->
                file.isFile && file.name.startsWith("evreport-settings") && file.name.endsWith(".json")
            }?.forEach { add(Uri.fromFile(it), it.name, it.lastModified()) }
        }
        // 3) 应用外部目录兜底（MediaStore 写入失败时的导出位置）
        runCatching {
            getExternalFilesDir(null)?.listFiles { file ->
                file.isFile && file.name.startsWith("evreport-settings") && file.name.endsWith(".json")
            }?.forEach { add(Uri.fromFile(it), it.name, it.lastModified()) }
        }
        val sorted = files.sortedByDescending { it.optLong("time", 0L) }
        return JSONObject().put("ok", true).put("files", JSONArray(sorted))
    }

    /** 读取导入文件并取出设置对象；兼容带 settings 包装的导出文件与纯设置对象。 */
    private fun readSettingsImport(uri: Uri): JSONObject? = try {
        val bytes = contentResolver.openInputStream(uri)?.use { input ->
            val buf = ByteArray(MAX_IMPORT_BYTES + 1)
            var total = 0
            while (total < buf.size) {
                val read = input.read(buf, total, buf.size - total)
                if (read < 0) break
                total += read
            }
            buf.copyOf(total)
        }
        val root = bytes?.takeIf { it.size <= MAX_IMPORT_BYTES }?.let { JSONObject(String(it, Charsets.UTF_8)) }
        root?.optJSONObject("settings") ?: root
    } catch (e: Exception) {
        null
    }

    private fun applyImportedSettings(settings: JSONObject?) {
        if (settings == null || (!settings.has("url") && !settings.has("headers"))) {
            notifyPage("导入失败：文件不是有效的配置文件", ok = false)
            return
        }
        val error = SlimApp.get(applicationContext).settings.applyJson(settings)
        if (error != null) {
            notifyPage("导入失败：$error", ok = false)
            return
        }
        TelemetryService.start(applicationContext)
        // 导入覆盖后丢弃离开前的未保存草稿，并让页面按新配置重载（提示在重载完成后弹出）
        pendingDraft = null
        webView?.let {
            webViewLoaded = false
            it.loadUrl(SETTINGS_URL)
        }
        notifyPage("配置已导入", ok = true)
    }

    /** 用页面内的居中轻提示展示结果；页面尚未加载完成时暂存，等 onPageFinished 再弹出。 */
    private fun notifyPage(message: String, ok: Boolean) {
        val notice = JSONObject().put("message", message).put("kind", if (ok) "ok" else "err").toString()
        val wv = webView
        if (wv != null && webViewLoaded) {
            wv.evaluateJavascript("window.__showNotice && window.__showNotice(${JSONObject.quote(notice)})", null)
        } else {
            pendingNotice = notice
        }
    }

    /** 应用版本号，取自 build.gradle.kts 的 versionName，由设置页标题栏展示。 */
    @Suppress("DEPRECATION")
    private fun appVersionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull().orEmpty()

    /**
     * 页面不可见即销毁 WebView：Chromium 内核与渲染进程在设置页打开过后会常驻整个进程生命周期，
     * 销毁后后台只剩前台服务占用；再次 onStart 时重建页面并回填离开前的未保存草稿。
     */
    private fun detachWebView() {
        val wv = webView ?: return
        webView = null
        webViewLoaded = false
        var destroyed = false
        val destroy = {
            if (!destroyed) {
                destroyed = true
                destroyWebViewInstance(wv)
            }
        }
        // 页面正阻塞在桥接调用（如测试发送的 runBlocking）时 JS 无法执行，最多等 1.5 秒兜底直接销毁
        val fallback = Runnable { destroy() }
        mainHandler.postDelayed(fallback, DETACH_DRAFT_TIMEOUT_MS)
        wv.evaluateJavascript("window.__dumpDraft ? window.__dumpDraft() : ''") { raw ->
            mainHandler.removeCallbacks(fallback)
            parseJsString(raw)?.takeIf { it.isNotEmpty() }?.let { pendingDraft = it }
            destroy()
        }
    }

    private fun destroyWebViewInstance(wv: WebView) {
        (wv.parent as? ViewGroup)?.removeView(wv)
        runCatching { wv.removeJavascriptInterface("AndroidBridge") }
        runCatching { wv.stopLoading() }
        runCatching { wv.destroy() }
    }

    /** evaluateJavascript 的回调是带引号的 JSON 字符串字面量，这里解出原始文本。 */
    private fun parseJsString(raw: String?): String? {
        if (raw.isNullOrEmpty() || raw == "null") return null
        return runCatching { JSONTokener(raw).nextValue() as? String }.getOrNull()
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
        // 列出/读取下载目录里从其他途径拷入的配置文件（Android 13+ 该权限不再授予，忽略即可）
        if (Build.VERSION.SDK_INT <= Build.VERSION_CODES.S &&
            checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            wanted.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (wanted.isNotEmpty()) requestPermissions(wanted.toTypedArray(), REQ_PERMISSIONS)
    }

    /** 暴露给设置页的 JS 桥（@JavascriptInterface 方法运行在 WebView 后台线程）。 */
    inner class Bridge {

        private fun app(): SlimApp = SlimApp.get(applicationContext)

        @JavascriptInterface
        fun getState(): String {
            val app = app()
            // 页面轮询状态时顺带兜底重试无障碍自愈（内部节流），确保状态能自动翻成已开启
            retryAccessibilityIfNeeded()
            return SlimState.stateJson(
                app.settings,
                app.restoreManager.state.value,
                isAccessibilityServiceEnabled(),
                isBootAutoStartEnabled(),
                currentMemoryMb(),
                currentCpuPercent(),
                appVersionName(),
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
            // 同步等待握手结果（JS 桥线程允许阻塞，与 testSend 一致），页面已先渲染「正在连接…」
            val result = runBlocking {
                runCatching { application.adbClient.connect() }.getOrElse { Result.failure(it) }
            }
            if (result.isSuccess) {
                SlimState.adbStatus = "OK"
                SlimState.adbError = ""
                // 经典端口刚连通：触发一次恢复流程（自授予 WRITE_SECURE_SETTINGS、启用无障碍、关闭密钥过期）
                application.restoreManager.requestAttempt("settings")
                application.restoreManager.requestAccessibilitySelfHeal("adb_connected")
                return JSONObject().put("ok", true).toString()
            }
            val failure = application.adbClient.lastConnectFailure()
            SlimState.adbStatus = when (failure) {
                AdbConnectFailure.AUTH_REJECTED -> "NO_ACCESS"
                AdbConnectFailure.UNREACHABLE -> "NOT_ENABLED"
                null -> "UNKNOWN"
            }
            SlimState.adbError = result.exceptionOrNull()?.message ?: "ADB 连接失败"
            if (failure == AdbConnectFailure.UNREACHABLE) {
                // 5555 端口未开（重启后常见）：触发一次自动恢复，状态区会显示恢复进度
                application.restoreManager.requestAttempt("settings")
            }
            val message = when (failure) {
                AdbConnectFailure.AUTH_REJECTED -> "车机拒绝了 ADB 授权，请重新点击连接并在弹窗中点 Allow"
                AdbConnectFailure.UNREACHABLE -> "ADB 端口 5555 未开启，已尝试自动恢复，请查看「重启后自动恢复 ADB」状态"
                null -> "ADB 连接失败：" + SlimState.adbError
            }
            return JSONObject().put("ok", false).put("error", message).toString()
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
        fun exportSettings() {
            runOnUiThread { startConfigExport() }
        }

        /** 列出下载目录里可导入的配置文件，页面弹应用内列表供选择（不依赖系统文件选择器）。 */
        @JavascriptInterface
        fun listImportFiles(): String = runCatching {
            collectImportFiles().toString()
        }.getOrElse {
            JSONObject().put("ok", false).put("error", it.message ?: "读取下载目录失败").toString()
        }

        /** 导入用户从列表选中的配置文件；成功后原生重载页面并弹出「配置已导入」。 */
        @JavascriptInterface
        fun importSettingsFrom(uriText: String): String {
            val uri = runCatching { Uri.parse(uriText) }.getOrNull()
            val settings = uri?.let { readSettingsImport(it) }
            if (settings == null || (!settings.has("url") && !settings.has("headers"))) {
                return JSONObject().put("ok", false).put("error", "导入失败：文件不是有效的配置文件").toString()
            }
            runOnUiThread { applyImportedSettings(settings) }
            return JSONObject().put("ok", true).toString()
        }

        /** 首次安装或版本更新后首次打开时提示一次去比亚迪自启动管理允许自启动。 */
        @JavascriptInterface
        fun shouldShowAutostartReminder(): String {
            val version = appVersionName()
            val lastSeen = uiPrefs.getString(KEY_LAST_SEEN_VERSION, "")
            return JSONObject()
                .put("show", version.isNotEmpty() && lastSeen != version)
                .put("version", version)
                .toString()
        }

        @JavascriptInterface
        fun dismissAutostartReminder() {
            uiPrefs.edit().putString(KEY_LAST_SEEN_VERSION, appVersionName()).apply()
        }

        @JavascriptInterface
        fun openAutostartSettings() {
            runOnUiThread { openBydAutostartSettings() }
        }

        /** 启动/保活诊断日志（开机广播、服务启停、ADB 连接、闹钟拉起），供设置页排查重启后未上报。 */
        @JavascriptInterface
        fun getStartupLog(): String = runCatching {
            JSONObject().put("ok", true).put("lines", JSONArray(StartupLog.read(applicationContext))).toString()
        }.getOrElse {
            JSONObject().put("ok", false).put("lines", JSONArray()).toString()
        }
    }

    /** 跳转比亚迪自启动管理页；车机没有该页面时回退到本应用详情页并提示。 */
    private fun openBydAutostartSettings() {
        val opened = runCatching {
            val intent = Intent(Intent.ACTION_MAIN).apply {
                setClassName("com.byd.appstartmanagement", "com.byd.appstartmanagement.frame.AppStartManagement")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        }.isSuccess
        if (opened) return
        runCatching {
            val fallback = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(fallback)
        }
        Toast.makeText(this, "未找到比亚迪自启动管理，已打开应用详情，请手动允许自启动", Toast.LENGTH_LONG).show()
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

    /** 本应用的无障碍服务是否已在系统无障碍列表里启用（已连接也算，与恢复流程的判定一致）。 */
    private fun isAccessibilityServiceEnabled(): Boolean {
        if (AdbDialogAutoAllowService.isConnected) return true
        val am = getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager ?: return false
        val ours = ComponentName.unflattenFromString(AdbDialogAutoAllowService.COMPONENT) ?: return false
        return runCatching {
            am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                .any { ComponentName.unflattenFromString(it.id ?: "") == ours }
        }.getOrDefault(false)
    }

    /**
     * 设置页可见/轮询时兜底触发一次无障碍自愈（节流 30 秒）：重启后系统绑定可能晚于开机那次自愈，
     * 打开或停留在设置页时重新验证并尝试启用，状态会自动刷新为已开启。
     */
    private fun retryAccessibilityIfNeeded() {
        if (isAccessibilityServiceEnabled()) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastA11yHealAtMs < A11Y_HEAL_RETRY_MS) return
        lastA11yHealAtMs = now
        SlimApp.get(applicationContext).restoreManager.requestAccessibilitySelfHeal("page")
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
        private const val REQ_EXPORT = 1002
        private const val SETTINGS_URL = "file:///android_asset/settings.html"
        private const val PREFS_UI = "evreport_ui"
        private const val KEY_LAST_SEEN_VERSION = "last_seen_version"

        /** 导入配置文件的大小上限，避免误选大文件耗尽内存。 */
        private const val MAX_IMPORT_BYTES = 64 * 1024

        /** 等待页面吐出表单草稿的最长时间，超时即直接销毁 WebView。 */
        private const val DETACH_DRAFT_TIMEOUT_MS = 1_500L

        /** 设置页触发无障碍自愈的最小间隔，避免频繁写系统设置。 */
        private const val A11Y_HEAL_RETRY_MS = 30_000L
    }
}
