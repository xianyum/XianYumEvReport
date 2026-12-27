package cn.xianyum.evreport.adb

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import java.io.IOException

/**
 * 车载 ADB 通道：连接 DiLink 本机 adbd（127.0.0.1:5555），持久化 RSA 密钥完成鉴权，
 * 以 shell uid 执行只读的 autoservice 查询命令。
 */
class AdbOnDeviceClient(private val keyStore: AdbKeyStore) {

    @Volatile private var protocol: AdbProtocolClient? = null

    @Synchronized
    private fun ensureProtocol(): AdbProtocolClient =
        protocol ?: AdbProtocolClient(keyStore.loadOrGenerate()).also { protocol = it }

    suspend fun connect(): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val p = ensureProtocol()
            if (p.connect()) {
                Result.success(Unit)
            } else {
                Result.failure(IOException("ADB connect refused"))
            }
        } catch (e: Exception) {
            Log.w(TAG, "connect failed: ${e.message}")
            Result.failure(e)
        }
    }

    suspend fun isConnected(): Boolean = withContext(Dispatchers.IO) {
        protocol?.isConnected() ?: false
    }

    fun lastConnectFailure(): AdbConnectFailure? = protocol?.lastConnectFailure

    /**
     * 只读屏障：仅允许 `service call autoservice <5|7|9> i32 <dev> i32 <fid>`，
     * 拒绝 tx=6/8（写）及任意 shell 命令。
     */
    suspend fun exec(cmd: String): String? = withContext(Dispatchers.IO) {
        require(WRITE_BARRIER_REGEX.matches(cmd)) { "AdbOnDeviceClient: refused command: $cmd" }
        val p = protocol ?: return@withContext null
        try {
            runInterruptible { p.exec(cmd) }
        } catch (e: Exception) {
            Log.w(TAG, "exec failed: ${e.message}")
            null
        }
    }

    fun disconnect() {
        runCatching { protocol?.disconnect() }
    }

    /**
     * 重启后自动恢复 ADB 的激活步骤：趁经典 5555 通道还活着，通过 shell 给本应用自授予
     * `WRITE_SECURE_SETTINGS`（只允许本应用包名），重启后才能自行打开系统无线调试。
     * pm 成功时无输出；任何输出都视为失败。
     */
    suspend fun grantWriteSecureSettings(packageName: String): Boolean = withContext(Dispatchers.IO) {
        if (!PACKAGE_NAME_REGEX.matches(packageName)) {
            Log.w(TAG, "grantWriteSecureSettings: refused package $packageName")
            return@withContext false
        }
        val p = ensureProtocol()
        if (!p.connect()) return@withContext false
        val userId = userIdOf(android.os.Process.myUid())
        // 与 pmGrant 一致的命令格式，仅授权 WRITE_SECURE_SETTINGS 这一个权限
        val cmd = if (userId > 0) {
            "pm grant --user $userId $packageName android.permission.WRITE_SECURE_SETTINGS"
        } else {
            "pm grant $packageName android.permission.WRITE_SECURE_SETTINGS"
        }
        try {
            val out = runInterruptible { p.exec(cmd) }
            if (out == null) {
                Log.w(TAG, "grantWriteSecureSettings: transport error")
                return@withContext false
            }
            if (out.isNotBlank()) Log.w(TAG, "grantWriteSecureSettings: pm answered: ${out.trim().take(300)}")
            out.isBlank()
        } catch (e: Exception) {
            Log.w(TAG, "grantWriteSecureSettings failed: ${e.message}")
            false
        }
    }

    private fun userIdOf(uid: Int): Int = if (uid <= 0) 0 else uid / PER_USER_RANGE

    /**
     * 经经典通道的 shell uid 写入应用自用的无障碍 Secure 设置（对应原版 helper 守护进程的
     * `settings put secure` 路径），不依赖应用自身的 WRITE_SECURE_SETTINGS。
     * 仅允许两个固定 key 与安全字符组成的值；socket 未连接时不主动握手，避免弹出 ADB 授权框。
     */
    suspend fun putAccessibilitySecureSetting(key: String, value: String): Boolean = withContext(Dispatchers.IO) {
        if (key !in ACCESSIBILITY_SETTING_KEYS) {
            Log.w(TAG, "putAccessibilitySecureSetting: refused key $key")
            return@withContext false
        }
        if (value.length > MAX_SECURE_VALUE_LENGTH || !SECURE_VALUE_REGEX.matches(value)) {
            Log.w(TAG, "putAccessibilitySecureSetting: refused value for $key")
            return@withContext false
        }
        val p = protocol ?: return@withContext false
        if (!p.isConnected()) return@withContext false
        val cmd = "settings put secure $key '$value'"
        try {
            val out = runInterruptible { p.exec(cmd) }
            if (out == null) {
                Log.w(TAG, "putAccessibilitySecureSetting: transport error")
                return@withContext false
            }
            if (out.isNotBlank()) Log.w(TAG, "putAccessibilitySecureSetting: settings answered: ${out.trim().take(300)}")
            out.isBlank()
        } catch (e: Exception) {
            Log.w(TAG, "putAccessibilitySecureSetting failed: ${e.message}")
            false
        }
    }

    /**
     * 无障碍绑定卡死恢复（Android 10 mBindingServices 已知问题）：经经典端口先挂一个后台子 shell，
     * 1 秒后向已导出的 BootReceiver 发 RECOVER 广播（`--include-stopped-packages` 允许送达已停止应用，
     * `--receiver-foreground` 避免快速开机后广播排在其它应用 BOOT_COMPLETED 之后），
     * 再 force-stop 本应用清掉框架里的绑定残留。本进程会被立刻杀死，重启后由该广播拉起服务。
     */
    suspend fun forceStopAndRecover(packageName: String): Boolean = withContext(Dispatchers.IO) {
        if (!PACKAGE_NAME_REGEX.matches(packageName)) {
            Log.w(TAG, "forceStopAndRecover: refused package $packageName")
            return@withContext false
        }
        val p = protocol ?: return@withContext false
        if (!p.isConnected()) return@withContext false
        val cmd = "(nohup sh -c 'sleep 1; am broadcast --include-stopped-packages --receiver-foreground " +
            "-a $RECOVER_ACTION -n $packageName/.service.BootReceiver' >/dev/null 2>&1 &); " +
            "am force-stop $packageName"
        try {
            p.exec(cmd)
            true
        } catch (e: Exception) {
            Log.w(TAG, "forceStopAndRecover failed: ${e.message}")
            false
        }
    }

    companion object {
        private const val TAG = "AdbOnDevice"
        private const val PER_USER_RANGE = 100_000
        private const val MAX_SECURE_VALUE_LENGTH = 4096
        const val RECOVER_ACTION = "cn.xianyum.evreport.action.RECOVER"
        private val WRITE_BARRIER_REGEX = Regex("""^service call autoservice [579] i32 \d+ i32 -?\d+$""")
        private val PACKAGE_NAME_REGEX = Regex("""^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$""")
        private val ACCESSIBILITY_SETTING_KEYS = setOf("enabled_accessibility_services", "accessibility_enabled")
        // 组件列表（pkg/.Cls 或 pkg/pkg.Cls 以冒号连接）只含这些字符；单引号由命令模板包住，不接受引号
        private val SECURE_VALUE_REGEX = Regex("""^[A-Za-z0-9_.$/:]*$""")
    }
}
