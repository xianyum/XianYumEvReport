# XianYumEvReport

[简体中文](README.md)

A slim Android app for BYD DiLink head units that collects vehicle telemetry over local ADB and POSTs it to a custom Webhook: it reads `autoservice` data through on-device ADB, sends at an adaptive cadence (driving / charging / parked), supports boot auto-start and automatic recovery of ADB port 5555 after a head-unit reboot, and provides a native View settings page for all configuration and status.

![Settings page preview](docs/preview.png)

## Features

- **ADB channel and auto-recovery**
  - Connects directly to local `127.0.0.1:5555`, authenticates with an RSA key, and runs read-only `autoservice` queries (write operations and arbitrary shell commands are rejected)
  - On the first successful connection it automatically grants itself `WRITE_SECURE_SETTINGS`, enables the accessibility service, and disables the 7-day ADB key expiry
  - If port 5555 is gone after a reboot, it brings it back through the system "Wireless debugging"; the accessibility service auto-confirms the system dialog (requires the head unit to be connected to Wi-Fi)
- **Adaptive reporting cadence**
  - Driving 1 s / charging 8 s / parked 30 s; after a failure it cools down for 60 s before retrying; no queue, no backfill
- **Webhook reporting**
  - Supports any `http://` or `https://` URL; values are POSTed as-is
  - Custom headers: name / value on one row, multiple entries can be added dynamically
  - **Phone QR scan entry**: the head unit shows a QR code; scan it with a phone on the same Wi-Fi (or car hotspot), fill in the Webhook URL and headers on the phone page and submit; the head unit saves the config and enables Webhook automatically (a local page is started only while the dialog is open, valid for 5 minutes, zero idle overhead)
  - "Send test now" and "report log"; test sends update the last-send status just like real reports
  - The raw JSON of the latest report can be viewed in the "Data preview" dialog
- **Config export / import**
  - "Export config" in the settings page saves the current config as JSON through the system file picker; "Import config" restores it after reinstall (overwrites current settings)
- **Native View settings page**
  - No WebView: every screen is drawn with native Android views, with no Chromium kernel or render process overhead — low memory and low CPU
  - Two-column layout on wide screens (15.6" head units); styling, colors, font sizes and touch targets adapt at the 1200dp / 1800dp breakpoints
  - Status: ADB channel, vehicle data, Webhook reporting, cadence, last send, plus memory / CPU usage on the right of the title row (refreshed every 2 s)
  - ADB permissions: current permission, auto-recovery after reboot, accessibility service, boot auto-start, "Connect ADB (approve)" and the authorization guide dialog
  - Webhook settings: URL, custom headers, GPS coordinate toggle, battery capacity (default 61.4 kWh), license plate (optional; leave empty to omit `plate`)
- **Background keep-alive**
  - Foreground service + WAKELOCK polling; boot broadcast / app update restarts the service (`BootReceiver`)
  - When Webhook is disabled the service only idles and does not touch ADB

## Project structure

```text
.
├── build.gradle.kts              # Root build script (AGP 8.7.3 / Kotlin 2.1.0)
├── settings.gradle.kts           # Repository mirrors, rootProject = XianYumEvReport
├── gradle/wrapper/               # Gradle 8.9 wrapper (Tencent Cloud mirror)
├── docs/preview.png              # Settings page preview
├── docs/phone-scan.jpg           # Phone QR scan entry preview
└── slim/                         # The only app module (applicationId: cn.xianyum.evreport)
    ├── build.gradle.kts
    └── src/main/
        ├── AndroidManifest.xml
        ├── kotlin/cn/xianyum/evreport/
        │   ├── MainActivity.kt   # Native settings page host + business logic (save / ADB / test send / export-import)
        │   ├── ui/               # Native settings page: SettingsScreen (page), Dialogs (dialogs), Ui (colors & sizes), ToggleSwitch, QrCodeView
        │   ├── config/           # Phone QR scan entry: PhoneConfigServer (temporary HTTP server), PhoneConfigPage, LanAddress
        │   ├── SlimApp.kt        # Application entry and dependency wiring
        │   ├── SlimSettings.kt   # SharedPreferences config read/write and validation
        │   ├── SlimState.kt      # Runtime state snapshot (read by the settings page)
        │   ├── adb/              # On-device ADB protocol, keys, wireless debugging recovery, accessibility auto-confirm
        │   ├── vehicle/          # autoservice reading and field decoding (FidMap / ParamDecoder)
        │   ├── telemetry/        # Payload building, Webhook client, cadence control
        │   └── service/          # Foreground TelemetryService, BootReceiver
        └── res/                  # Icons, theme, network security config, accessibility config
```

## Requirements

| Item | Requirement |
| --- | --- |
| JDK | 17 |
| Android SDK | Platform 34, Build-Tools 34.0.0 |
| Gradle | 8.9 (Wrapper points to the Tencent Cloud mirror) |
| Android version | minSdk 29 (Android 10), targetSdk 29, compileSdk 34 |

## Build and run

**Android Studio**

1. Open the project root directory (the one containing `settings.gradle.kts`)
2. Set Gradle JDK to JDK 17 and wait for sync to finish
3. Choose `slim` as the run configuration, pick an emulator or a connected head unit / tablet, and click ▶ Run

**Command line**

```bash
# Build the debug APK (on Windows use your local Gradle 8.9 gradle.bat, or run gradle after installing Gradle)
gradle :slim:assembleDebug

# Generated APK (file name includes versionName, e.g. XianYumEvReport-v1.2.0.apk)
slim/build/outputs/apk/debug/XianYumEvReport-v1.2.0.apk

# Install and launch
adb install -r slim/build/outputs/apk/debug/XianYumEvReport-v1.2.0.apk
adb shell am start -n cn.xianyum.evreport/.MainActivity
```

> Note: only the Unix `gradlew` script is kept in the repo; on Windows build with Android Studio or a local Gradle 8.9.

## First-time setup

1. Install and open "XianYumEvReport" on the head unit / tablet and allow location permission (for `lat / lon / heading`)
2. Enable wireless ADB debugging in the head unit developer settings, tap "Connect ADB (approve)" on the settings page, then tap **Allow** and check "Always allow" in the dialog on the head unit
3. After connecting, the app automatically grants itself the permission and enables the accessibility service; "Auto-recover ADB after reboot", "Accessibility service" and "Boot auto-start" turn on
4. Fill in the Webhook URL (`http://` or `https://`), add custom headers, battery capacity and license plate as needed, turn on "Enable Webhook reporting" and save; alternatively tap "扫码录入" at the top-right of the Webhook card, scan the QR code with your phone, fill in the URL and headers, and submit — the head unit saves and enables Webhook automatically
5. Tap "Send test now" and check the latest reported JSON in "Data preview / field reference"

![Phone QR scan entry](docs/phone-scan.jpg)

> Phone QR scan entry: the head unit dialog shows a QR code; scan it with a phone on the same Wi-Fi (or car hotspot), fill in the Webhook URL and headers, and tap "Send to head unit" to save; the dialog closes automatically.

## Reported fields

Example of the reported JSON (fields that do not apply are omitted):

| Field | Meaning |
| --- | --- |
| `utc` | Sample time (Unix seconds) |
| `soc` | State of charge % |
| `speed` | Vehicle speed km/h |
| `power` | Power kW (positive = discharging, negative = charging) |
| `voltage` / `current` | HV battery voltage V / current A (negative = charging) |
| `hvac_setpoint` | AC setpoint temperature °C |
| `batt_temp` / `ext_temp` / `cabin_temp` | Battery / exterior / cabin temperature °C |
| `capacity` | Rated battery capacity kWh (from settings, default 61.4) |
| `odometer` | Total mileage km |
| `tire_pressure_fl/fr/rl/rr` | Tire pressure bar |
| `is_charging` / `is_parked` | Charging / parked flag (0/1) |
| `is_dcfc` / `kwh_charged` | DC fast charging flag / energy charged in this session kWh |
| `soh` | Battery state of health % |
| `plate` | License plate (omitted when left empty in settings) |
| `aux_voltage` | 12V battery voltage V |
| `fuel_percent` / `fuel_range_km` / `fuel_total_l` / `engine_rpm` / `ev_range_km` / `odometer_hev_km` / `odometer_ev_km` | Hybrid-only fields |
| `lat` / `lon` / `heading` | GPS coordinates and heading (reported when "Send GPS coordinates" is enabled) |

## FAQ

- **ADB auto-recovery after reboot fails**: make sure the head unit is connected to Wi-Fi and that "Accessibility service" and "Auto-recover ADB after reboot" are on in the settings page; you need to tap Allow once manually on the first ADB connection.
- **ADB channel stays "Connecting…" on a tablet**: ordinary tablets have no local `127.0.0.1:5555` adbd, so empty vehicle data is expected; the UI and Webhook pipeline can still be verified.
- **Logs**: all logs go to Android Logcat, there are no local log files; common tags: `TelemetryService`, `AdbRestore`, `AdbProtocolClient`, `AdbOnDevice`, `AdbKeyStore`, `AutoserviceClient`, `WebhookTelemetry`.
  ```bash
  adb logcat -s TelemetryService AdbRestore AdbProtocolClient AdbOnDevice WebhookTelemetry
  ```
- **Using `http://` URLs**: data is transmitted in cleartext; use `https://` for public endpoints.

## Disclaimer

- This app is only for collecting data from **your own or authorized vehicles**; please comply with local laws and vehicle warranty terms.
- The `WRITE_SECURE_SETTINGS` permission is used only to restore ADB debugging after boot and to enable this app's accessibility service.

## License

This project is a slimmed-down adaptation of [AndyShaman/BYDMate](https://github.com/AndyShaman/BYDMate) and remains under the PolyForm Noncommercial License 1.0.0 (non-commercial use); see [LICENSE](LICENSE).
