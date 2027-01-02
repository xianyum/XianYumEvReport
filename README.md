# XianYum车机上报（XianYumEvReport）

[English](README.en.md)

比亚迪 DiLink 车机遥感数据采集与 Webhook 上报精简版 Android 应用：通过本机 ADB 读取车辆 `autoservice` 数据，按行驶 / 充电 / 停车自适应节奏 POST 到自定义 Webhook；支持开机自启、车机重启后自动恢复 ADB 5555 端口，并提供原生 View 设置页完成全部配置与状态查看。

![设置页预览](docs/preview.png)

## 功能特性

- **ADB 通道与自动恢复**
  - 应用内直连本机 `127.0.0.1:5555`，通过 RSA 鉴权后执行只读 `autoservice` 查询（拒绝任何写操作与任意 shell 命令）
  - 首次连接成功自动完成：自授予 `WRITE_SECURE_SETTINGS`、启用无障碍服务、关闭 ADB 密钥 7 天过期
  - 车机重启后 5555 端口失效时，自动通过系统「无线调试」重新拉起 5555；无障碍服务自动确认系统弹窗（需车机已连接 Wi-Fi）
- **自适应上报节奏**
  - 行驶 1 秒 / 充电 8 秒 / 停车 30 秒，失败后冷却 60 秒再试，无队列、无补发
- **Webhook 上报**
  - 支持任意 `http://` 或 `https://` 地址，值按原样 POST
  - 自定义请求头：名称 / 值一行展示，可动态添加多组
  - **手机扫码录入**：车机显示二维码，手机连接同一 Wi-Fi（或车机热点）后扫码，在手机页面填写 Webhook URL 与请求头并提交，车机自动保存并开启 Webhook（仅弹窗打开期间临时起本地页面，5 分钟有效，无常驻开销）
  - 「立即测试发送」与「上报记录」查看，测试发送与正式上报同样更新最近一次发送状态
  - 最近一次上报的原始 JSON 可在「数据预览」弹窗中查看
- **配置导出 / 导入**
  - 设置页「导出配置」经系统文件选择器把已保存的配置存为 JSON；卸载重装后「导入配置」恢复（覆盖当前设置）
- **原生 View 设置页**
  - 不使用 WebView，全部界面由 Android 原生控件绘制，无 Chromium 内核与渲染进程开销，低内存低 CPU
  - 宽屏（15.6 寸车机）左右两列布局，样式、配色、字号与触控尺寸按 1200dp / 1800dp 两档断点适配
  - 运行状态：ADB 通道、车辆数据、Webhook 上报、发送节奏、最近一次发送，以及标题行右侧的内存 / CPU 占用（每 2 秒刷新）
  - ADB 权限：当前权限、重启后自动恢复 ADB、无障碍服务状态、开机自启状态，「连接 ADB（同意授权）」「打开 ADB 设置」与授权步骤弹窗
  - Webhook 配置：URL、自定义请求头、GPS 坐标开关、电池额定容量（默认 61.4 kWh）、车牌号（选填，留空则不上报 `plate` 字段）
- **后台常驻**
  - 前台服务 + WAKELOCK 持续轮询；开机广播 / 应用更新后自动拉起服务（`BootReceiver`）
  - 未启用 Webhook 时服务仅空转，不访问 ADB

## 目录结构

```text
.
├── build.gradle.kts              # 根构建脚本（AGP 8.7.3 / Kotlin 2.1.0）
├── settings.gradle.kts           # 仓库镜像配置，rootProject = XianYumEvReport
├── gradle/wrapper/               # Gradle 8.9 封装（腾讯云镜像）
├── docs/preview.png              # 设置页预览图
├── docs/phone-scan.jpg           # 手机扫码录入 Webhook 预览图
└── slim/                         # 唯一应用模块（applicationId: cn.xianyum.evreport）
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        ├── kotlin/cn/xianyum/evreport/
        │   ├── MainActivity.kt   # 原生设置页宿主 + 业务逻辑（保存 / ADB / 测试发送 / 导出导入）
        │   ├── ui/               # 原生设置页：SettingsScreen（页面）、Dialogs（弹窗）、Ui（配色尺寸）、ToggleSwitch、QrCodeView
        │   ├── config/           # 手机扫码录入：PhoneConfigServer（临时 HTTP 服务）、PhoneConfigPage、LanAddress
        │   ├── SlimApp.kt        # 应用入口与依赖装配
        │   ├── SlimSettings.kt   # SharedPreferences 配置读写与校验
        │   ├── SlimState.kt      # 运行状态快照（供设置页读取）
        │   ├── adb/              # 本机 ADB 协议、密钥、无线调试恢复、无障碍自动确认
        │   ├── vehicle/          # autoservice 读取与字段解码（FidMap / ParamDecoder）
        │   ├── telemetry/        # 上报载荷组装、Webhook 客户端、发送节奏控制
        │   └── service/          # 前台常驻服务 TelemetryService、BootReceiver
        └── res/                  # 图标、主题、网络安全配置、无障碍配置
```

## 环境要求

| 项目 | 要求 |
| --- | --- |
| JDK | 17 |
| Android SDK | Platform 34、Build-Tools 34.0.0 |
| Gradle | 8.9（Wrapper 已指向腾讯云镜像） |
| Android 版本 | minSdk 29（Android 10）、targetSdk 29、compileSdk 34 |

## 构建与运行

**Android Studio**

1. Open 项目根目录（包含 `settings.gradle.kts` 的目录）
2. Gradle JDK 选择 JDK 17，等待同步完成
3. 运行配置选择 `slim`，设备选择模拟器或已连接的车机 / 平板，点击 ▶ 运行

**命令行**

```bash
# 构建调试包（Windows 上请使用本机 Gradle 8.9 的 gradle.bat，或安装 Gradle 后执行 gradle）
gradle :slim:assembleDebug

# 生成的 APK（文件名带 versionName，如 XianYumEvReport-v1.2.0.apk）
slim/build/outputs/apk/debug/XianYumEvReport-v1.2.0.apk

# 安装并启动
adb install -r slim/build/outputs/apk/debug/XianYumEvReport-v1.2.0.apk
adb shell am start -n cn.xianyum.evreport/.MainActivity
```

> 注意：仓库只保留了 Unix 版 `gradlew`，Windows 下可直接用 Android Studio 或本机 Gradle 8.9 构建。

## 首次使用步骤

1. 在车机 / 平板安装并打开「XianYum车机上报」，允许定位权限（用于 `lat / lon / heading`）
2. 在车机开发者设置中打开无线 ADB 调试，点击设置页「连接 ADB（同意授权）」，在车机弹出的对话框中点 **Allow** 并勾选始终允许
3. 连接成功后应用会自动完成自授权与无障碍服务启用，可看到「重启后自动恢复 ADB」「无障碍服务」「开机自启」变为已开启
4. 填写 Webhook URL（`http://` 或 `https://`），按需添加自定义请求头、电池容量、车牌号，打开「启用 Webhook 上报」并保存；也可点 Webhook 卡片右上角「扫码录入」，用手机扫码填写 URL 与请求头，提交后车机自动保存并开启 Webhook
5. 点击「立即测试发送」，在「数据预览 / 字段说明」中确认最近一次上报的 JSON

![手机扫码录入 Webhook](docs/phone-scan.jpg)

> 手机扫码录入：车机弹窗显示二维码，手机连接同一 Wi-Fi（或车机热点）扫码后填写 Webhook URL 与请求头，点「发送到车机」即保存，弹窗自动关闭。

## 上报字段

上报 JSON 字段示例（不适用的字段不会出现）：

| 字段 | 含义 |
| --- | --- |
| `utc` | 采样时间（Unix 秒） |
| `soc` | 电量 % |
| `speed` | 车速 km/h |
| `power` | 功率 kW（正=放电，负=充电） |
| `voltage` / `current` | 高压电池电压 V / 电流 A（负=充电） |
| `hvac_setpoint` | 空调设定温度 °C |
| `batt_temp` / `ext_temp` / `cabin_temp` | 电池 / 车外 / 车内温度 °C |
| `capacity` | 电池额定容量 kWh（设置页填写，默认 61.4） |
| `odometer` | 总里程 km |
| `tire_pressure_fl/fr/rl/rr` | 四轮胎压 bar |
| `is_charging` / `is_parked` | 是否充电 / 是否驻车（0/1） |
| `is_dcfc` / `kwh_charged` | 是否直流快充 / 本次充电量 kWh |
| `soh` | 电池健康度 % |
| `plate` | 车牌号（设置页留空则不上报） |
| `aux_voltage` | 12V 蓄电池电压 V |
| `fuel_percent` / `fuel_range_km` / `fuel_total_l` / `engine_rpm` / `ev_range_km` / `odometer_hev_km` / `odometer_ev_km` | 混动车型相关字段 |
| `lat` / `lon` / `heading` | GPS 坐标与航向（开启「随数据发送 GPS 坐标」时上报） |

## 常见问题

- **车机上重启后 ADB 自动恢复失败**：确认车机已连接 Wi-Fi，且设置页「无障碍服务」「重启后自动恢复 ADB」为开启状态；首次连接 ADB 时需手动点一次 Allow。
- **平板上 ADB 通道一直「正在连接…」**：普通平板没有本机 `127.0.0.1:5555` 的 adbd，车辆数据为空属正常，界面与 Webhook 链路仍可验证。
- **查看日志**：日志全部输出到 Android Logcat，无本地日志文件，常用标签：`TelemetryService`、`AdbRestore`、`AdbProtocolClient`、`AdbOnDevice`、`AdbKeyStore`、`AutoserviceClient`、`WebhookTelemetry`。
  ```bash
  adb logcat -s TelemetryService AdbRestore AdbProtocolClient AdbOnDevice WebhookTelemetry
  ```
- **使用 `http://` 地址**：数据为明文传输，公网地址建议使用 `https://`。

## 声明

- 本应用仅用于采集**本人或已获授权车辆**的数据，请遵守当地法律法规与车辆保修条款。
- 应用申请的 `WRITE_SECURE_SETTINGS` 仅用于自身开机后恢复 ADB 调试与启用本应用无障碍服务。

## 许可证

本项目基于 [AndyShaman/BYDMate](https://github.com/AndyShaman/BYDMate) 精简改造，沿用 PolyForm Noncommercial License 1.0.0（非商业用途），详见 [LICENSE](LICENSE)。
