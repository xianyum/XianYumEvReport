package cn.xianyum.evreport.telemetry

import android.location.Location
import cn.xianyum.evreport.SlimSettings
import cn.xianyum.evreport.SlimState
import cn.xianyum.evreport.vehicle.DiParsData
import cn.xianyum.evreport.vehicle.VehicleReader

/**
 * 把一次轮询快照按自适应节奏发给 Webhook：
 * 行驶 1s / 充电 8s / 停车 30s；失败后冷却 60s 再试。
 * 精简自原项目 LiveTelemetrySender（去掉 ABRP/Iternio 分支、单飞与统计）。
 */
class TelemetrySender(
    private val settings: SlimSettings,
    private val client: WebhookTelemetryClient,
) {
    enum class State { DRIVING, CHARGING, PARKED }

    @Volatile private var lastSendMs: Long = 0L
    @Volatile private var cooldownUntilMs: Long = 0L

    suspend fun onSample(reading: VehicleReader.Reading, location: Location?, nowMs: Long) {
        val data = reading.data
        val state = classify(data)
        SlimState.cadence = state.name

        val url = settings.webhookUrl.trim()
        val enabled = settings.webhookEnabled && url.isNotEmpty()

        // 每个 tick 都组一次 JSON：即便未发送，设置页也能预览最新数据
        val payload = TelemetryPayload.build(
            data = data,
            capacityKwh = settings.batteryCapacityKwh,
            carModel = settings.carModel,
            extras = reading.extras,
            location = location,
            sampleTimeMs = nowMs,
            hybrid = reading.isHybrid,
        ) ?: return
        SlimState.payloadJson = payload.toString()

        if (!enabled) return
        val intervalMs = intervalSec(state) * 1000L
        if (nowMs - lastSendMs < intervalMs) return
        if (nowMs < cooldownUntilMs) return

        SlimState.lastSentPayloadJson = payload.toString()
        when (val result = client.send(url, settings.webhookHeaders, payload)) {
            is WebhookResult.Success -> {
                lastSendMs = nowMs
                cooldownUntilMs = 0L
                SlimState.lastSendAt = System.currentTimeMillis()
                SlimState.lastHttpCode = result.code
                SlimState.lastError = ""
                SlimState.addLog(
                    SlimState.SendLog(System.currentTimeMillis(), result.code, true, result.latencyMs, "发送成功")
                )
            }
            is WebhookResult.Failure -> {
                // 固定 60s 冷却：用户的服务端要么在线要么离线，指数退避只会延迟恢复
                cooldownUntilMs = System.currentTimeMillis() + FAIL_COOLDOWN_MS
                SlimState.lastHttpCode = result.code
                SlimState.lastError = result.message
                SlimState.addLog(
                    SlimState.SendLog(System.currentTimeMillis(), result.code, false, 0L, result.message)
                )
            }
        }
    }

    companion object {
        private const val FAIL_COOLDOWN_MS = 60_000L
        private val CHARGING_GUN_STATES = setOf(2, 3, 4, 5)

        fun classify(data: DiParsData): State {
            if (data.chargeGunState in CHARGING_GUN_STATES) return State.CHARGING
            val gear = data.gear
            val parked = when {
                gear == 1 -> true
                gear != null -> false
                else -> (data.speed ?: 0) <= 0
            }
            return if (parked) State.PARKED else State.DRIVING
        }

        fun intervalSec(state: State): Int = when (state) {
            State.DRIVING -> 1
            State.CHARGING -> 8
            State.PARKED -> 30
        }
    }
}
