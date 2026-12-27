package cn.xianyum.evreport

import cn.xianyum.evreport.adb.AdbRestoreState
import cn.xianyum.evreport.adb.displayCls
import cn.xianyum.evreport.adb.displayText
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 精简版运行时状态（单进程共享）：服务写入，设置页通过 JS 桥读取。
 * adbStatus 取值与设置页 HTML 的 ADB_LABELS 一致：
 * OK / NOT_ENABLED / OFF_AFTER_REBOOT / NO_ACCESS / HELPER_DOWN / CONNECTING / UNKNOWN
 */
object SlimState {

    @Volatile var adbStatus: String = "UNKNOWN"
    @Volatile var adbError: String = ""
    @Volatile var serviceRunning: Boolean = false
    @Volatile var lastPollAt: Long = 0L
    @Volatile var lastSendAt: Long = 0L
    @Volatile var lastHttpCode: Int = 0
    @Volatile var lastError: String = ""
    @Volatile var cadence: String = "IDLE"
    @Volatile var payloadJson: String = "{}"
    @Volatile var lastSentPayloadJson: String = "{}"
    @Volatile var lastLat: Double? = null
    @Volatile var lastLon: Double? = null
    @Volatile var lastHeading: Double? = null

    data class SendLog(
        val ts: Long,
        val code: Int,
        val ok: Boolean,
        val latencyMs: Long,
        val msg: String,
    )

    private val logs = CopyOnWriteArrayList<SendLog>()

    fun addLog(entry: SendLog) {
        logs.add(0, entry)
        while (logs.size > MAX_LOGS) logs.removeAt(logs.size - 1)
    }

    private fun logsJson(): JSONArray = JSONArray().apply {
        for (l in logs) {
            put(
                JSONObject()
                    .put("ts", l.ts)
                    .put("code", l.code)
                    .put("ok", l.ok)
                    .put("latencyMs", l.latencyMs)
                    .put("msg", l.msg)
            )
        }
    }

    private fun parseObject(raw: String): JSONObject =
        runCatching { JSONObject(raw) }.getOrDefault(JSONObject())

    fun stateJson(
        settings: SlimSettings,
        restore: AdbRestoreState? = null,
        accessibilityEnabled: Boolean = false,
        autoStartEnabled: Boolean = false,
        memoryMb: Double = 0.0,
        cpuPercent: Double = 0.0,
        appVersion: String = "",
    ): JSONObject {
        val adb = JSONObject()
            .put("status", adbStatus)
            .put("connected", adbStatus == "OK")
            .put("lastError", adbError)
            // 重启后自动恢复 ADB 固定开启，前端仅展示状态、不可关闭
            .put("restoreEnabled", true)
            .put("restoreNote", restore?.displayText() ?: "已开启")
            .put("restoreStatus", restore?.displayCls() ?: "idle")
            .put("a11yEnabled", accessibilityEnabled)
            .put("autoStart", autoStartEnabled)
        val service = JSONObject()
            .put("running", serviceRunning)
            .put("lastPollAt", lastPollAt)
            .put("lastSendAt", lastSendAt)
            .put("lastHttpCode", lastHttpCode)
            .put("lastError", lastError)
            .put("cadence", cadence)
            .put("memMb", memoryMb)
            .put("cpuPercent", cpuPercent)
            .put("payload", parseObject(payloadJson))
            .put("lastPayload", parseObject(lastSentPayloadJson))
        return JSONObject()
            .put("version", appVersion)
            .put("adb", adb)
            .put("service", service)
            .put("settings", settings.toJson())
            .put("logs", logsJson())
    }

    private const val MAX_LOGS = 6
}
