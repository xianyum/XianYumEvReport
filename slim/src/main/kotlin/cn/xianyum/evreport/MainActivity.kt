package cn.xianyum.evreport

import android.Manifest
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.ActivityManager
import android.content.ComponentName
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import cn.xianyum.evreport.adb.AdbConnectFailure
import cn.xianyum.evreport.adb.AdbDialogAutoAllowService
import cn.xianyum.evreport.service.BootReceiver
import cn.xianyum.evreport.service.TelemetryService
import cn.xianyum.evreport.telemetry.WebhookResult
import cn.xianyum.evreport.ui.SettingsActions
import cn.xianyum.evreport.ui.SettingsScreen
import cn.xianyum.evreport.ui.Ui
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.coroutines.cancellation.CancellationException

/**
 * 应用唯一的界面：原生 View 实现的设置页（等价迁移原 webhook-settings.html，不再使用 WebView）。
 * 原生直连业务逻辑，状态轮询只做局部刷新；离开页面不占用任何渲染资源。
 */
class MainActivity : Activity(), SettingsActions {

    private lateinit var screen: SettingsScreen
    private val mainHandler = Handler(Looper.getMainLooper())

    /** 上次由设置页触发无障碍自愈的时间（elapsedRealtime），用于节流。 */
    @Volatile private var lastA11yHealAtMs = 0L

    /** 设置页 UI 状态偏好（上次提醒过的应用版本号等）。 */
    private val uiPrefs by lazy { getSharedPreferences(PREFS_UI, MODE_PRIVATE) }

    private var resumed = false
    private var busy = false
    private var autostartChecked = false
    private var lastRefreshClickAt = 0L
    private var lastExportClickAt = 0L
    private var lastGpsReregisterClickAt = 0L

    /** 状态轮询：仅在页面可见期间每 2 秒刷新一次（与 HTML 的 setInterval(refreshState, 2000) 一致）。 */
    private val pollRunnable = object : Runnable {
        override fun run() {
            if (!resumed) return
            refreshState()
            mainHandler.postDelayed(this, POLL_INTERVAL_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestRuntimePermissions()
        TelemetryService.start(this)
        screen = SettingsScreen(this, Ui(this), this)
        setContentView(screen.root)
        screen.bindForm(SlimApp.get(applicationContext).settings.toJson())
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        retryAccessibilityIfNeeded()
        refreshState()
        mainHandler.removeCallbacks(pollRunnable)
        mainHandler.postDelayed(pollRunnable, POLL_INTERVAL_MS)
        if (!autostartChecked) {
            autostartChecked = true
            if (shouldShowAutostartReminder()) screen.showAutostartReminder()
        }
    }

    override fun onPause() {
        resumed = false
        mainHandler.removeCallbacks(pollRunnable)
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        screen.release()
        super.onDestroy()
    }

    /**
     * manifest 配置了 configChanges（旋转不重建 Activity），海豹 15.6 寸屏幕旋转后
     * 宽高档位会变化（横屏两列 ↔ 竖屏单列），这里按新尺寸重建页面并保留未保存的表单内容。
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        val form = if (::screen.isInitialized) screen.readForm() else null
        screen.release()
        screen = SettingsScreen(this, Ui(this), this)
        setContentView(screen.root)
        screen.bindForm(form ?: SlimApp.get(applicationContext).settings.toJson())
        refreshState()
    }

    /* ---------- 状态采集 ---------- */

    private fun refreshState() {
        retryAccessibilityIfNeeded()
        val app = SlimApp.get(applicationContext)
        val state = SlimState.stateJson(
            app.settings,
            app.restoreManager.state.value,
            isAccessibilityServiceEnabled(),
            isBootAutoStartEnabled(),
            currentMemoryMb(),
            currentCpuPercent(),
            appVersionName(),
            gpsPermission = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED,
        )
        screen.render(state)
    }

    private fun setBusy(value: Boolean) {
        busy = value
        screen.setBusy(value)
    }

    /* ---------- SettingsActions ---------- */

    override fun onRefresh() {
        // 防连点：刷新会查询无障碍列表、广播接收器和进程内存（binder），节流避免连续触发
        val now = SystemClock.elapsedRealtime()
        if (now - lastRefreshClickAt < REFRESH_CLICK_MS) return
        lastRefreshClickAt = now
        refreshState()
        screen.showToast("状态已刷新", true)
    }

    override fun onConnectAdb() {
        if (busy) return
        val app = SlimApp.get(applicationContext)
        SlimState.adbStatus = "CONNECTING"
        SlimState.adbError = ""
        setBusy(true)
        refreshState()
        SlimApp.scope.launch {
            // runCatching 只负责防崩；getOrElse 把外层剥掉，result 就是 connect() 的真实结果
            val result = runCatching { app.adbClient.connect() }.getOrElse { t -> if (t is CancellationException) throw t else Result.failure(t) }
            val failure = app.adbClient.lastConnectFailure()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                setBusy(false)
                if (result.isSuccess) {
                    SlimState.adbStatus = "OK"
                    SlimState.adbError = ""
                    // 经典端口刚连通：触发一次恢复流程（自授予 WRITE_SECURE_SETTINGS、启用无障碍、关闭密钥过期）
                    app.restoreManager.requestAttempt("settings")
                    app.restoreManager.requestAccessibilitySelfHeal("adb_connected")
                    screen.showToast("ADB 已连接", true)
                } else {
                    val message = when (failure) {
                        AdbConnectFailure.AUTH_REJECTED -> "车机拒绝了 ADB 授权，请重新点击连接并在弹窗中点 Allow"
                        AdbConnectFailure.UNREACHABLE -> "ADB 端口 5555 未开启，已尝试自动恢复，请查看「重启后自动恢复 ADB」状态"
                        null -> "ADB 连接失败：" + (result.exceptionOrNull()?.message ?: "未知错误")
                    }
                    SlimState.adbStatus = when (failure) {
                        AdbConnectFailure.AUTH_REJECTED -> "NO_ACCESS"
                        AdbConnectFailure.UNREACHABLE -> "NOT_ENABLED"
                        null -> "UNKNOWN"
                    }
                    SlimState.adbError = message
                    if (failure == AdbConnectFailure.UNREACHABLE) {
                        app.restoreManager.requestAttempt("settings")
                    }
                    screen.showToast(message, false)
                }
                refreshState()
            }
        }
    }

    override fun onSave(form: JSONObject) {
        val app = SlimApp.get(applicationContext)
        val error = app.settings.applyJson(form)
        if (error != null) {
            screen.setSaveError(error)
            return
        }
        TelemetryService.start(applicationContext)
        screen.bindForm(app.settings.toJson())
        screen.setSaveError(null)
        screen.showToast("保存成功", true)
        refreshState()
    }

    override fun onTest(form: JSONObject) {
        if (busy) return
        val url = form.optString("url", "").trim()
        if (url.isEmpty()) {
            screen.showToast("请先填写 Webhook URL", false)
            return
        }
        if (!SlimSettings.isAllowedUrl(url)) {
            screen.showToast("URL 需以 http:// 或 https:// 开头", false)
            return
        }
        val app = SlimApp.get(applicationContext)
        val headers = parseHeaders(form.optJSONArray("headers"))
        val payload = buildTestPayload(form)
        SlimState.lastSentPayloadJson = payload.toString()
        setBusy(true)
        SlimApp.scope.launch {
            val result = try {
                app.webhook.send(url, headers, payload)
            } catch (e: Exception) {
                WebhookResult.Failure(0, e.message ?: "测试发送失败")
            }
            val now = System.currentTimeMillis()
            when (result) {
                is WebhookResult.Success -> {
                    SlimState.lastSendAt = now
                    SlimState.lastHttpCode = result.code
                    SlimState.lastError = ""
                    SlimState.addLog(SlimState.SendLog(now, result.code, true, result.latencyMs, "测试发送成功"))
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        setBusy(false)
                        screen.showToast("测试发送成功", true)
                        refreshState()
                    }
                }
                is WebhookResult.Failure -> {
                    SlimState.lastHttpCode = result.code
                    SlimState.lastError = result.message
                    SlimState.addLog(SlimState.SendLog(now, result.code, false, 0L, result.message))
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        setBusy(false)
                        screen.showToast(result.message, false)
                        refreshState()
                    }
                }
            }
        }
    }

    override fun onExport() {
        // 防连点：避免重复拉起系统文件选择器 / 重复写文件
        val now = SystemClock.elapsedRealtime()
        if (now - lastExportClickAt < EXPORT_CLICK_MS) return
        lastExportClickAt = now
        startConfigExport()
    }

    override fun onImport() {
        if (busy) return
        // 扫描下载目录期间置忙，避免连点导致多次并发扫描或弹出多个导入弹窗
        setBusy(true)
        SlimApp.scope.launch {
            val result = runCatching { collectImportFiles() }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                setBusy(false)
                val obj = result.getOrNull()
                if (obj == null) {
                    screen.showToast("读取下载目录失败", false)
                    return@runOnUiThread
                }
                val files = obj.optJSONArray("files") ?: JSONArray()
                if (files.length() == 0) {
                    screen.showToast("下载目录里没有找到 evreport-settings-*.json", false)
                    return@runOnUiThread
                }
                screen.showImportPicker(files)
            }
        }
    }

    override fun onPhoneConfig() {
        val app = SlimApp.get(applicationContext)
        val initial = JSONObject()
            .put("url", app.settings.webhookUrl)
            .put("headers", app.settings.toJson().optJSONArray("headers") ?: JSONArray())
        screen.showPhoneConfig(
            initialConfig = initial,
            onSubmit = { config ->
                // 覆盖 URL 与请求头，并自动开启 Webhook；其余已保存设置保持不变，校验规则复用 applyJson
                val merged = app.settings.toJson()
                merged.put("enabled", true)
                merged.put("url", config.optString("url", "").trim())
                merged.put("headers", config.optJSONArray("headers") ?: JSONArray())
                app.settings.applyJson(merged)
            },
            onSaved = {
                if (isFinishing || isDestroyed) return@showPhoneConfig
                TelemetryService.start(applicationContext)
                screen.bindForm(app.settings.toJson())
                screen.showToast("手机配置已保存", true)
                refreshState()
            },
        )
    }

    override fun onPickImport(uriText: String) {
        SlimApp.scope.launch {
            val uri = runCatching { Uri.parse(uriText) }.getOrNull()
            val imported = uri?.let { readSettingsImport(it) }
            val invalid = imported == null || (!imported.has("url") && !imported.has("headers"))
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (invalid) {
                    screen.showToast("导入失败：文件不是有效的配置文件", false)
                    return@runOnUiThread
                }
                val app = SlimApp.get(applicationContext)
                val error = app.settings.applyJson(imported!!)
                if (error != null) {
                    screen.showToast("导入失败：$error", false)
                    return@runOnUiThread
                }
                TelemetryService.start(applicationContext)
                screen.bindForm(app.settings.toJson())
                screen.showToast("配置已导入", true)
                refreshState()
            }
        }
    }

    override fun onOpenAutostart() {
        openBydAutostartSettings()
    }

    override fun onDismissAutostart() {
        uiPrefs.edit().putString(KEY_LAST_SEEN_VERSION, appVersionName()).apply()
    }

    /** 设置页「重新注册」按钮：手动强制重注册 GPS 定位监听并给出结果提示。 */
    override fun onReregisterGps() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastGpsReregisterClickAt < REREGISTER_CLICK_MS) return
        lastGpsReregisterClickAt = now
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            screen.showToast("请先授予定位权限", false)
            requestRuntimePermissions()
            return
        }
        val result = TelemetryService.reregisterLocationNow()
        screen.showToast(result, result.startsWith("已"))
        refreshState()
    }

    /* ---------- 配置导出 / 导入 ---------- */

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        when (requestCode) {
            REQ_EXPORT -> SlimApp.scope.launch {
                val error = writeSettingsExport(uri)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    screen.showToast(error ?: "配置已导出", error == null)
                }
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
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (saved != null) {
                    screen.showToast("已导出到 $saved", true)
                } else {
                    screen.showToast("导出失败：没有可用的存储位置", false)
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

    /* ---------- 自启动提醒 ---------- */

    /** 首次安装或版本更新后首次打开时提示一次去比亚迪自启动管理允许自启动。 */
    private fun shouldShowAutostartReminder(): Boolean {
        val version = appVersionName()
        val lastSeen = uiPrefs.getString(KEY_LAST_SEEN_VERSION, "")
        return version.isNotEmpty() && lastSeen != version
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

    /* ---------- 权限与进程指标 ---------- */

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

    /** 应用版本号，取自 build.gradle.kts 的 versionName，由设置页标题栏展示。 */
    @Suppress("DEPRECATION")
    private fun appVersionName(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull().orEmpty()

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

    /* ---------- 测试发送载荷 ---------- */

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
        private const val PREFS_UI = "evreport_ui"
        private const val KEY_LAST_SEEN_VERSION = "last_seen_version"

        /** 导入配置文件的大小上限，避免误选大文件耗尽内存。 */
        private const val MAX_IMPORT_BYTES = 64 * 1024

        /** 设置页触发无障碍自愈的最小间隔，避免频繁写系统设置。 */
        private const val A11Y_HEAL_RETRY_MS = 30_000L

        /** 设置页状态轮询间隔（仅页面可见时运行）。 */
        private const val POLL_INTERVAL_MS = 2_000L

        /** 「刷新状态」按钮防连点间隔。 */
        private const val REFRESH_CLICK_MS = 400L

        /** 「导出配置」按钮防连点间隔。 */
        private const val EXPORT_CLICK_MS = 800L

        /** 「重新注册 GPS」按钮防连点间隔。 */
        private const val REREGISTER_CLICK_MS = 800L
    }
}
