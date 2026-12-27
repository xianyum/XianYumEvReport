package cn.xianyum.evreport

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * 精简版设置存储：SharedPreferences。
 * 键名沿用原 BYDMate SettingsRepository 的命名，便于后续迁移/对照。
 */
class SlimSettings(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("slim_settings", Context.MODE_PRIVATE)

    init {
        // 旧版本把示例车牌作为默认值存进了配置，升级后清理一次，恢复为默认留空
        if (!prefs.getBoolean(KEY_PLATE_LEGACY_CLEARED, false)) {
            if (prefs.getString(KEY_CAR_MODEL, null) == LEGACY_PLATE_DEFAULT) {
                prefs.edit().remove(KEY_CAR_MODEL).apply()
            }
            prefs.edit().putBoolean(KEY_PLATE_LEGACY_CLEARED, true).apply()
        }
    }

    var webhookEnabled: Boolean
        get() = prefs.getString(KEY_WEBHOOK_ENABLED, "false") == "true"
        set(value) { prefs.edit().putString(KEY_WEBHOOK_ENABLED, value.toString()).apply() }

    var webhookUrl: String
        get() = prefs.getString(KEY_WEBHOOK_URL, "") ?: ""
        set(value) { prefs.edit().putString(KEY_WEBHOOK_URL, value).apply() }

    var webhookHeaders: List<Pair<String, String>>
        get() = runCatching {
            val arr = JSONArray(prefs.getString(KEY_WEBHOOK_HEADERS, "[]") ?: "[]")
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val key = o.optString("key", "").trim()
                val value = o.optString("value", "").trim()
                if (key.isEmpty() && value.isEmpty()) null else key to value
            }
        }.getOrDefault(emptyList())
        set(value) { prefs.edit().putString(KEY_WEBHOOK_HEADERS, headersToJson(value).toString()).apply() }

    var webhookSendLocation: Boolean
        get() = prefs.getString(KEY_WEBHOOK_SEND_LOCATION, "true") == "true"
        set(value) { prefs.edit().putString(KEY_WEBHOOK_SEND_LOCATION, value.toString()).apply() }

    var batteryCapacityKwh: Double
        get() = prefs.getString(KEY_BATTERY_CAPACITY, "")
            ?.replace(',', '.')?.trim()?.toDoubleOrNull()
            ?: DEFAULT_BATTERY_CAPACITY
        set(value) { prefs.edit().putString(KEY_BATTERY_CAPACITY, value.toString()).apply() }

    var carModel: String
        get() = prefs.getString(KEY_CAR_MODEL, DEFAULT_CAR_MODEL) ?: DEFAULT_CAR_MODEL
        set(value) { prefs.edit().putString(KEY_CAR_MODEL, value).apply() }

    fun toJson(): JSONObject = JSONObject()
        .put("enabled", webhookEnabled)
        .put("url", webhookUrl)
        .put("headers", headersToJson(webhookHeaders))
        .put("sendLocation", webhookSendLocation)
        .put("capacityKwh", batteryCapacityKwh)
        .put("carModel", carModel)

    /** 从设置页 JSON 写入设置；返回校验错误信息，null 表示成功。 */
    fun applyJson(json: JSONObject): String? {
        val enabled = json.optBoolean("enabled", false)
        val url = json.optString("url", "").trim()
        val headers = headersFromJson(json.optJSONArray("headers"))
        val sendLocation = json.optBoolean("sendLocation", true)
        val rawCapacity = json.optDouble("capacityKwh", DEFAULT_BATTERY_CAPACITY)
        val capacity = if (rawCapacity.isNaN()) DEFAULT_BATTERY_CAPACITY else rawCapacity
        val model = json.optString("carModel", "").trim()

        if (url.isNotEmpty() && !isAllowedUrl(url)) {
            return "URL 需以 http:// 或 https:// 开头"
        }
        if (enabled && url.isEmpty()) return "启用 Webhook 前请先填写 URL"
        validateHeaders(headers)?.let { return it }
        if (capacity < 10.0 || capacity > 200.0) return "电池容量需在 10–200 kWh 之间"

        webhookEnabled = enabled
        webhookUrl = url
        webhookHeaders = headers
        webhookSendLocation = sendLocation
        batteryCapacityKwh = capacity
        carModel = model
        return null
    }

    companion object {
        const val KEY_WEBHOOK_ENABLED = "webhook_enabled"
        const val KEY_WEBHOOK_URL = "webhook_url"
        const val KEY_WEBHOOK_HEADERS = "webhook_headers"
        const val KEY_WEBHOOK_SEND_LOCATION = "webhook_send_location"
        const val KEY_BATTERY_CAPACITY = "battery_capacity_kwh"
        const val KEY_CAR_MODEL = "car_model"
        const val DEFAULT_BATTERY_CAPACITY = 61.4
        const val DEFAULT_CAR_MODEL = ""
        private const val LEGACY_PLATE_DEFAULT = "陕ADR6666"
        private const val KEY_PLATE_LEGACY_CLEARED = "plate_legacy_cleared"
        private val HEADER_NAME_REGEX = Regex("""^[A-Za-z0-9._-]+$""")

        private fun headersToJson(headers: List<Pair<String, String>>): JSONArray =
            JSONArray().apply {
                for ((key, value) in headers) {
                    put(JSONObject().put("key", key).put("value", value))
                }
            }

        private fun headersFromJson(arr: JSONArray?): List<Pair<String, String>> {
            if (arr == null) return emptyList()
            val list = ArrayList<Pair<String, String>>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val key = o.optString("key", "").trim()
                val value = o.optString("value", "").trim()
                if (key.isNotEmpty() || value.isNotEmpty()) list.add(key to value)
            }
            return list
        }

        /** 名称和值需成对填写、名称合法且不重复；返回错误信息，null 表示通过。 */
        private fun validateHeaders(headers: List<Pair<String, String>>): String? {
            val seen = HashSet<String>()
            for ((key, value) in headers) {
                if (key.isEmpty() && value.isEmpty()) continue
                if (key.isEmpty()) return "填写了请求头的值时请同时填写名称"
                if (value.isEmpty()) return "填写请求头名称「$key」时请同时填写值"
                if (!HEADER_NAME_REGEX.matches(key)) return "请求头名称「$key」只能包含字母、数字和 - _ ."
                if (!seen.add(key.lowercase())) return "请求头名称「$key」重复"
            }
            return null
        }

        /** 只校验协议：只要以 http:// 或 https:// 开头且主机非空即放行。 */
        fun isAllowedUrl(raw: String): Boolean = runCatching {
            val uri = Uri.parse(raw)
            val scheme = uri.scheme?.lowercase() ?: return@runCatching false
            (scheme == "http" || scheme == "https") && !uri.host.isNullOrEmpty()
        }.getOrDefault(false)
    }
}
