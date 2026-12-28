# 车机平台约束（Android 10 / DiLink）

## 现状

- 设置页已从 WebView + 单 HTML 迁移为原生 View 实现（`slim/src/main/kotlin/cn/xianyum/evreport/ui/`），**不再使用 WebView**，原 `webhook-settings.html` 与构建同步任务已移除。
- 原生设置页样式参考原始 HTML 设计：暗色卡片、三张卡片 + 页脚、宽屏（≥700dp，含 15.6 寸车机）左右两列布局；字号与间距按 1200dp / 1800dp 两档断点放大（见 `Ui.kt`）。
- 一组改动涉及设置页时：只更新发生变化的 TextView / 圆点，不重建视图；轮询只在页面可见期间运行（`MainActivity` 的 `pollRunnable`）。

## 目标平台：Android 10（API 29，DiLink 3.0/4.0）

- 车机系统按 **Android 10（API 29）** 开发与验证（`minSdk = 29`、`targetSdk = 29`）；不要按 Android 11+ 的 API 或行为做假设（如无线调试配对、强制分区存储、PackageInstaller 新接口等）。
- 已知 Android 10 系统行为，写代码时必须考虑：
  1. **无障碍绑定卡死**：应用进程在无障碍已绑定状态下被杀（覆盖安装、系统清理、重启）后，`AccessibilityManagerService` 会把组件卡在 `mBindingServices`，重写 Secure 设置无效，只能通过 `force-stop` 自身（`PackageMonitor.onHandleForceStop` 清理）或包更新/重启解除；恢复流程需 force-stop 后延迟发 `RECOVER` 广播重新拉起（带 `--include-stopped-packages --receiver-foreground`）。
  2. **重启后无障碍常见状态**：`listed=true enabled=1` 但系统不绑定，需靠自愈 + 自恢复兜底，不能只依赖“写设置成功”。
  3. **经典 ADB 5555 端口**：重启后通常仍可用，是重启恢复 ADB、自授予 `WRITE_SECURE_SETTINGS`、执行 `force-stop`/`am broadcast` 自恢复的通道；恢复逻辑必须保证经典端口可连。
  4. **系统文件选择器可能缺失**：部分固件裁掉了 DocumentsUI，`ACTION_OPEN_DOCUMENT`/`ACTION_CREATE_DOCUMENT` 可能弹不出或只显示相册；导出/导入要能走公共下载目录（`requestLegacyExternalStorage="true"` + MediaStore/直接文件扫描），不要强依赖 SAF。
  5. **后台限制**：应用被用户「强行停止 / 一键清理」后闹钟与广播被系统清除，普通应用无法自救；开机自启依赖比亚迪自启动管理白名单，不能假设 force-stop 后还能靠广播拉起。
  6. **旧设备性能有限**：避免高频轮询、避免无变化重绘、避免引入重型第三方 UI 框架；设置页保持纯原生 View 实现。

## 禁止在命令行执行 Gradle 构建（IDE 环境约束）

- **禁止**通过 Shell/终端执行任何 Gradle 构建或编译命令（包括 `gradle` / `gradlew` 的 `assembleDebug`、`compileDebugKotlin`、`test` 等），也禁止用 `--no-daemon` 规避。
- 原因：命令行构建会在受限环境启动 Gradle / Kotlin 编译守护进程并残留（如 `%LOCALAPPDATA%\kotlin\daemon\*.run`、项目 `.kotlin/sessions`、`.kotlin/errors`），导致 Android Studio 复用该守护进程失败（`Could not connect to Kotlin compile daemon` / `AccessDeniedException ... kotlin-daemon-client-tsmarker*.tmp`），项目同步失败、**Run 按钮变灰**，只能由用户清理并重启 IDE 恢复。
- 构建、同步、打包、安装一律由用户在 Android Studio 中完成；AI 改完代码后只做静态检查（读代码核对语法、括号配对、引用完整性），不再运行编译验证。
- 若历史残留已导致 IDE 异常，清理步骤：结束 `KotlinCompileDaemon` 的 java 进程 → 删除 `%LOCALAPPDATA%\kotlin\daemon` 下的 `.run` 文件、项目 `.kotlin\errors` 与 `.kotlin\sessions` 残留 → 用户在 Android Studio 执行 **Sync Project with Gradle Files**，仍异常则 **Invalidate Caches and Restart**。
