package cn.xianyum.evreport.adb

/** 连接车载 adbd 失败的原因。 */
enum class AdbConnectFailure {
    /** 端口无应答：socket 拒绝/重置，或握手响应异常。 */
    UNREACHABLE,

    /** adbd 有响应并要求鉴权，但我们的密钥被拒绝或授权弹窗超时。 */
    AUTH_REJECTED,
}
