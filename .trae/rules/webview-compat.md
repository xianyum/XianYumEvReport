# 设置页 WebView 兼容规则（车机旧内核）

## 适用范围

- 设置页源码：根目录 `webhook-settings.html`（构建时由 `syncSettingsHtml` 自动复制为 `slim/src/main/assets/settings.html`，**不要直接改 assets 下的文件**）。
- 运行环境：DiLink 车机内置 Android WebView，内核很旧（**低于 Chromium 84/87**，大致 Chrome 66~83 区间）。
- 目标：所有页面改动必须在旧内核上表现正常；桌面现代浏览器（Chrome/Edge）能正常渲染不代表车机能用。

## 目标平台：Android 10（API 29，DiLink 3.0/4.0）

- 车机系统按 **Android 10（API 29）** 开发与验证（`minSdk = 29`、`targetSdk = 29`）；不要按 Android 11+ 的 API 或行为做假设（如无线调试配对、强制分区存储、PackageInstaller 新接口等）。
- 已知 Android 10 系统行为，写代码时必须考虑：
  1. **无障碍绑定卡死**：应用进程在无障碍已绑定状态下被杀（覆盖安装、系统清理、重启）后，`AccessibilityManagerService` 会把组件卡在 `mBindingServices`，重写 Secure 设置无效，只能通过 `force-stop` 自身（`PackageMonitor.onHandleForceStop` 清理）或包更新/重启解除；恢复流程需 force-stop 后延迟发 `RECOVER` 广播重新拉起（带 `--include-stopped-packages --receiver-foreground`）。
  2. **重启后无障碍常见状态**：`listed=true enabled=1` 但系统不绑定，需靠自愈 + 自恢复兜底，不能只依赖“写设置成功”。
  3. **经典 ADB 5555 端口**：重启后通常仍可用，是重启恢复 ADB、自授予 `WRITE_SECURE_SETTINGS`、执行 `force-stop`/`am broadcast` 自恢复的通道；恢复逻辑必须保证经典端口可连。
  4. **系统文件选择器可能缺失**：部分固件裁掉了 DocumentsUI，`ACTION_OPEN_DOCUMENT`/`ACTION_CREATE_DOCUMENT` 可能弹不出或只显示相册；导出/导入要能走公共下载目录（`requestLegacyExternalStorage="true"` + MediaStore/直接文件扫描），不要强依赖 SAF。
  5. **后台限制**：应用被用户「强行停止 / 一键清理」后闹钟与广播被系统清除，普通应用无法自救；开机自启依赖比亚迪自启动管理白名单，不能假设 force-stop 后还能靠广播拉起。
  6. **WebView 内核旧**：Android 10 出厂 WebView 约 Chrome 74~83，页面必须遵循下文 CSS/JS 限制。

## 已踩过的坑（旧内核实测症状）

| 写法 | 旧内核表现 | 实际症状 |
| --- | --- | --- |
| flex 容器 `gap` | 不支持（Chrome 84+ 才支持），间距全部为 0 | 内存与 CPU 紧挨、按钮贴在一起、卡片上下贴边、标题与副标题重叠 |
| `inset: 0` | 不支持（Chrome 87+） | 弹窗定位失效打不开；开关只显示圆点、没有胶囊轨道 |
| `width: min(...)` 等 CSS 数学函数 | 不支持（Chrome 79+） | 宽度声明被整条丢弃 |

## 禁止使用的 CSS 特性

1. **禁止 flex 容器的 `gap` / `row-gap` / `column-gap`**。间距一律用 margin 实现：
   - 横向排列：`.parent > * + * { margin-left: 12px; }`
   - 纵向排列：`.parent > * + * { margin-top: 14px; }`
   - 可换行的按钮行：` .btn-row { display: flex; flex-wrap: wrap; margin: 14px -10px -10px 0; }` + `.btn-row .btn { flex: 1 1 auto; margin: 0 10px 10px 0; }`
   - 响应式断点里改间距时，同步改对应 margin 值（base / 1200px / 1800px 三档都要覆盖）。
2. **禁止 `inset` 简写**（含 `inset: 0`），固定定位一律写全 `top: 0; right: 0; bottom: 0; left: 0;`。
3. **禁止直接依赖 `min()` / `max()` / `clamp()`**：确需使用时必须先写一条普通声明兜底，再写现代声明渐进增强，例如：
   ```css
   .modal { width: 92vw; max-width: 720px; width: min(92vw, 720px); }
   ```
4. **禁止使用**（旧内核不支持或仅部分支持）：`aspect-ratio`、`backdrop-filter`、`color-mix()`、`:has()`、CSS 嵌套（nesting）、`@container`、`dvh/svh`、`translate`/`scale` 独立属性、`overflow: clip`、`accent-color`（可写但不可作为唯一视觉手段）、`:focus-visible`（可写但不可依赖）。
5. **可以放心使用**：CSS 变量（`--x` / `var()`）、CSS Grid 及其 `gap`（Grid gap 自 Chrome 66 起支持，当前页面的 `.grid` 和 `.header-row` 即依赖它）、flex 基础属性、`calc()`、`transform`、`transition`、`details/summary`。
6. 需要 `flex` 布局加间距时，不要图省事写 `gap` 再指望断点覆盖——旧内核上所有断点的 gap 都会失效。

## 禁止使用的 JS 特性

- 脚本保持 ES5 风格：使用 `var`、`function`，**禁止**箭头函数、模板字符串、可选链 `?.`、空值合并 `??`、展开运算符 `...`、`class`、`async/await`、`Array.prototype.includes`（用 `indexOf` 代替）。
- 可用：`Promise`、`fetch`（仅 http 模式）、`URL`、`classList`、`Object.assign`、`Array.prototype.forEach/map/filter`。
- 不要依赖 `navigator.clipboard`（需自带 `execCommand` 回退），不要依赖 `inputmode` / `autocapitalize` 等属性生效。
- 渲染函数 `render()` 中引用的每个元素 id 必须真实存在：任一 `$('id')` 返回 null 都会抛错，导致整页按钮点击全部失效。删除按钮或元素时，必须同步清理 `bindForm()`、`render()` 和契约注释中的引用。

## 弹窗与交互约定

- 弹窗遮罩统一用 `.modal-mask`（`position: fixed; top: 0; right: 0; bottom: 0; left: 0;`），显示/隐藏通过切换 `show` 类（`display: none` ↔ `display: flex`）。
- 居中轻提示 `#toast` 用 `left: 50%; top: 50%; transform: translate(-50%, -50%)`，不要改成 `inset`。
- JS 桥接调用（`window.AndroidBridge.*`）运行在 WebView 后台线程，可同步阻塞（如 `connectAdb`、`testSend`），但调用前要先 `render()` 出「正在连接…」等中间态。

## 修改后必须做的验证

1. 用无头浏览器按车机常见 CSS 视口 **1280×720** 与 **1920×1080** 各截图检查一次（车机 1920×1080 屏在 1.5 倍密度下 CSS 视口约 1280×720，命中 `@media (min-width: 1200px)`；高密度屏命中 1800px 断点）。
2. 检查改动区域是否还有 `gap:` 出现在 flex 容器、是否还有 `inset:`、是否还有未加兜底的 `min()/max()`。
3. 校验 JS 语法（`new Function(scriptContent)` 可快速发现语法错误）与 CSS 花括号配对。
4. 弹窗类改动要单独验证展开状态（临时给 `.modal-mask` 加 `show` 类截图确认居中显示）。
