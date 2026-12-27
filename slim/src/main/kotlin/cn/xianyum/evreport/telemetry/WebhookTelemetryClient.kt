package cn.xianyum.evreport.telemetry

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

sealed class WebhookResult {
    data class Success(val code: Int, val latencyMs: Long) : WebhookResult()
    data class Failure(val code: Int, val message: String) : WebhookResult()
}

/**
 * 把遥测 JSON POST 到用户配置的 Webhook 地址。
 * 无队列无重试：实时数据补发无意义；失败后的冷却交给调用方（TelemetrySender）。
 */
class WebhookTelemetryClient(private val httpClient: OkHttpClient) {

    suspend fun send(url: String, headers: List<Pair<String, String>>, telemetry: JSONObject): WebhookResult =
        withContext(Dispatchers.IO) {
            val httpUrl = url.trim().toHttpUrlOrNull()
            if (httpUrl == null || !isAllowedWebhookUrl(httpUrl)) {
                return@withContext WebhookResult.Failure(0, "非法的 Webhook URL")
            }
            try {
                val startedAt = System.currentTimeMillis()
                val request = Request.Builder()
                    .url(httpUrl)
                    .post(telemetry.toString().toRequestBody(JSON_MEDIA_TYPE))
                    .apply {
                        for ((rawKey, rawValue) in headers) {
                            val key = rawKey.trim()
                            val value = rawValue.trim()
                            if (key.isNotEmpty() && value.isNotEmpty()) header(key, value)
                        }
                    }
                    .build()
                httpClient.newCall(request).execute().use { response ->
                    if (!response.isSuccessful) {
                        // 不打印响应体：用户的服务端可能把请求头回显出来
                        Log.w(TAG, "HTTP ${response.code}")
                        return@withContext WebhookResult.Failure(response.code, "HTTP ${response.code}")
                    }
                    WebhookResult.Success(response.code, System.currentTimeMillis() - startedAt)
                }
            } catch (e: Exception) {
                Log.w(TAG, "send failed: ${e.message}")
                WebhookResult.Failure(0, e.message ?: "网络错误")
            }
        }

    companion object {
        private const val TAG = "WebhookTelemetry"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /** 支持 http / https 任意地址。 */
        fun isAllowedWebhookUrl(url: HttpUrl): Boolean =
            url.scheme == "http" || url.scheme == "https"
    }
}
