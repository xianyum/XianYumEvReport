package cn.xianyum.evreport.ui

import android.app.Activity
import android.app.Dialog
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import cn.xianyum.evreport.SlimSettings
import cn.xianyum.evreport.StartupLog
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min

/** 设置页交互回调：由 MainActivity 实现，原生直达业务逻辑（不再经过 JS 桥）。 */
interface SettingsActions {
    fun onRefresh()
    fun onConnectAdb()
    fun onSave(form: JSONObject)
    fun onTest(form: JSONObject)
    fun onExport()
    fun onImport()
    fun onPhoneConfig()
    fun onPickImport(uri: String)
    fun onOpenAutostart()
    fun onDismissAutostart()
    fun onReregisterGps()
}

/**
 * 原生实现原 webhook-settings.html 的全部界面：三张卡片 + 页脚，宽屏（≥700dp）左右两列布局，
 * 样式、配色、字号档位（1200dp / 1800dp 断点）与 HTML 保持一致。
 * 状态轮询只更新发生变化的 TextView / 圆点，不重建视图，CPU 与内存开销远低于 WebView。
 */
class SettingsScreen(
    private val activity: Activity,
    private val ui: Ui,
    private val actions: SettingsActions,
) {

    val root: FrameLayout

    private val match = ViewGroup.LayoutParams.MATCH_PARENT
    private val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

    private val dialogs = Dialogs(activity, ui)
    private val toastHandler = Handler(Looper.getMainLooper())
    private val hideToastRunnable = Runnable { toastView.visibility = View.GONE }
    private lateinit var toastView: TextView
    private val toastOkBg: GradientDrawable
    private val toastErrBg: GradientDrawable

    private var lastState: JSONObject? = null
    private var previewDialog: Dialogs.PreviewDialog? = null
    private var phoneConfigDialog: Dialog? = null
    private var lastVersionText: String? = null
    private var lastMemDot: String? = null
    private var lastMemText: String? = null
    private var lastCpuDot: String? = null
    private var lastCpuText: String? = null
    private var lastGpsVisible: Boolean? = null

    private lateinit var verBadge: TextView
    private lateinit var rowAdb: StatusRow
    private lateinit var rowPoll: StatusRow
    private lateinit var rowSend: StatusRow
    private lateinit var rowCadence: StatusRow
    private lateinit var rowGps: StatusRow
    private lateinit var gpsDivider: View
    private lateinit var rowLast: StatusRow
    private lateinit var rowAdb2: StatusRow
    private lateinit var rowRestore: StatusRow
    private lateinit var rowA11y: StatusRow
    private lateinit var rowAutostart: StatusRow
    private lateinit var memValue: TextView
    private lateinit var cpuValue: TextView
    private lateinit var memDotBg: GradientDrawable
    private lateinit var cpuDotBg: GradientDrawable
    private lateinit var lastError: TextView

    private lateinit var chkEnabled: ToggleSwitch
    private lateinit var chkGps: ToggleSwitch
    private lateinit var inUrl: Ui.InputField
    private lateinit var urlHint: TextView
    private lateinit var headerBox: LinearLayout
    private lateinit var chkShowHeaders: CheckBox
    private lateinit var inCapacity: Ui.InputField
    private lateinit var inModel: Ui.InputField
    private lateinit var saveStatus: TextView
    private lateinit var connectAdbButton: TextView
    private val busyButtons = ArrayList<TextView>()

    init {
        toastOkBg = ui.rounded(Palette.TOAST_BG, Palette.TOAST_OK_LINE, 1f, 10f)
        toastErrBg = ui.rounded(Palette.TOAST_BG, Palette.TOAST_ERR_LINE, 1f, 10f)
        root = FrameLayout(activity).apply { setBackgroundColor(Palette.BG) }
        toastView = buildToast()
        buildPage()
        root.addView(toastView)
    }

    /** Activity 销毁或页面重建时清理定时任务，并关闭手机扫码弹窗（同时停止其本地服务）。 */
    fun release() {
        toastHandler.removeCallbacksAndMessages(null)
        runCatching { phoneConfigDialog?.dismiss() }
        phoneConfigDialog = null
    }

    /* ---------- 页面骨架 ---------- */

    private fun buildToast(): TextView {
        val tv = ui.text("", 13.5f, Palette.TEXT).apply {
            gravity = Gravity.CENTER
            setPadding(ui.pick(16f, 22f, 26f), ui.pick(10f, 13f, 15f), ui.pick(16f, 22f, 26f), ui.pick(10f, 13f, 15f))
            maxWidth = min((ui.screenWidthPx * 0.9f).toInt(), ui.dp(460f))
            visibility = View.GONE
        }
        val lp = FrameLayout.LayoutParams(wrap, wrap, Gravity.CENTER)
        lp.leftMargin = ui.dp(16f)
        lp.rightMargin = ui.dp(16f)
        tv.layoutParams = lp
        return tv
    }

    private fun buildPage() {
        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val swDp = ui.widthDp
        val bodyHDp = when (ui.tier) {
            2 -> 40f
            1 -> 28f
            else -> 16f
        }
        val maxWrapDp = when (ui.tier) {
            2 -> 1960f
            1 -> 1680f
            else -> 1180f
        }
        val sideDp = if (swDp - 2 * bodyHDp > maxWrapDp) {
            bodyHDp + (swDp - 2 * bodyHDp - maxWrapDp) / 2f
        } else {
            bodyHDp
        }
        val page = ui.vertical().apply {
            setPadding(ui.dp(sideDp), ui.pick(18f, 24f, 32f), ui.dp(sideDp), ui.pick(40f, 48f, 60f))
        }

        // 顶部标题 + 版本徽章（紧跟标题，不再左右分布）
        val header = ui.horizontal().apply {
            setPadding(0, 0, 0, ui.pick(16f, 20f, 20f))
        }
        header.addView(ui.text("车机遥测", 20f, Palette.TEXT, bold = true))
        verBadge = ui.text("v—", 12f, Palette.MUTED, bold = true).apply {
            background = ui.rounded(Palette.CARD_2, Palette.LINE, 1f, 20f)
            setPadding(ui.pick(10f, 12f, 12f), ui.pick(4f, 6f, 6f), ui.pick(10f, 12f, 12f), ui.pick(4f, 6f, 6f))
            layoutParams = ui.lp(wrap, wrap, l = ui.pick(10f, 12f, 12f))
        }
        header.addView(verBadge)
        page.addView(header, ui.lp(match, wrap))

        val gap = ui.pick(14f, 20f, 24f)
        val statusCard = buildStatusCard()
        val adbCard = buildAdbCard()
        val webhookCard = buildWebhookCard()
        // 横屏宽屏（海豹 15.6 寸 1920×1080@1.5 → 1280dp）走左右两列；竖屏（约 720dp）保持单列更易读
        if (swDp >= 840) {
            // 左右两列（与 HTML 的 grid 1fr / 1.12fr 一致）
            val grid = ui.horizontal().apply { gravity = Gravity.TOP }
            val leftCol = ui.vertical().apply { layoutParams = ui.lp(0, wrap, weight = 1f) }
            val rightCol = ui.vertical().apply { layoutParams = ui.lp(0, wrap, weight = 1.12f, l = gap) }
            leftCol.addView(statusCard, ui.lp(match, wrap))
            leftCol.addView(adbCard, ui.lp(match, wrap, t = gap))
            rightCol.addView(webhookCard, ui.lp(match, wrap))
            grid.addView(leftCol)
            grid.addView(rightCol)
            page.addView(grid, ui.lp(match, wrap))
        } else {
            page.addView(statusCard, ui.lp(match, wrap))
            page.addView(adbCard, ui.lp(match, wrap, t = gap))
            page.addView(webhookCard, ui.lp(match, wrap, t = gap))
        }

        // 联系方式已移入「ADB 权限」卡片底部（求助场景更贴合，也让左列不至于过短）

        scroll.addView(page)
        root.addView(scroll, FrameLayout.LayoutParams(match, match))
    }

    private fun cardTitle(title: String, sub: String?): LinearLayout {
        val row = ui.horizontal()
        row.addView(ui.text(title, 15f, Palette.TEXT, bold = true))
        if (sub != null) {
            row.addView(ui.text(sub, 12f, Palette.MUTED).apply { layoutParams = ui.lp(wrap, wrap, l = ui.dp(8f)) })
        }
        return row
    }

    private fun hintText(text: String, color: Int = Palette.MUTED): TextView = ui.text(text, 12.5f, color).apply {
        layoutParams = ui.lp(match, wrap, t = ui.dp(6f))
        setLineSpacing(0f, 1.15f)
    }

    /* ---------- 状态圆点 ---------- */

    private inner class StatusRow(
        val root: LinearLayout,
        private val dotBg: GradientDrawable,
        private val valueView: TextView,
    ) {
        private var lastDot: String? = null
        private var lastCls: String? = null
        private var lastText: String? = null

        /** 仅在与上次状态不同时才改控件，轮询未变化时不触发重绘/重排。 */
        fun set(dotCls: String, text: String, textCls: String = "") {
            if (dotCls != lastDot) {
                lastDot = dotCls
                dotBg.setColor(dotColor(dotCls))
            }
            if (textCls != lastCls) {
                lastCls = textCls
                valueView.setTextColor(valueColor(textCls))
            }
            if (text != lastText) {
                lastText = text
                valueView.text = text
            }
        }
    }

    private fun dotColor(cls: String): Int = when (cls) {
        "ok" -> Palette.OK
        "warn" -> Palette.WARN
        "err" -> Palette.ERR
        else -> Palette.IDLE
    }

    private fun valueColor(cls: String): Int = when (cls) {
        "ok" -> Palette.OK
        "warn" -> Palette.WARN
        "err" -> Palette.ERR
        else -> Palette.TEXT
    }

    private fun statusRow(label: String): StatusRow {
        val row = ui.horizontal().apply {
            setPadding(0, ui.pick(9f, 12f, 14f), 0, ui.pick(9f, 12f, 14f))
        }
        val dotBg = ui.dot(Palette.IDLE)
        val dotSize = ui.pick(9f, 11f, 11f)
        row.addView(
            View(activity).apply {
                background = dotBg
                layoutParams = ui.lp(dotSize, dotSize, r = ui.pick(10f, 12f, 12f))
            }
        )
        row.addView(ui.text(label, 13.5f, Palette.MUTED).apply { layoutParams = ui.lp(wrap, wrap) })
        val valueView = ui.text("—", 13.5f, Palette.TEXT).apply {
            gravity = Gravity.RIGHT
            // 值占剩余宽度并可换行，避免长文案（如 ADB 授权提示）把左侧标签挤没
            layoutParams = ui.lp(0, wrap, weight = 1f, l = ui.pick(10f, 12f, 12f))
        }
        row.addView(valueView)
        return StatusRow(row, dotBg, valueView)
    }

    /* ---------- 运行状态卡片 ---------- */

    private fun buildStatusCard(): View {
        val card = ui.card()
        val head = cardTitle("运行状态", null)
        head.addView(View(activity), ui.lp(0, 1, weight = 1f))

        // 标题右侧：内存 / CPU
        val meta = ui.horizontal()
        memDotBg = ui.dot(Palette.IDLE)
        val resDotSize = ui.pick(8f, 10f, 11f)
        val memItem = ui.horizontal()
        memItem.addView(
            View(activity).apply {
                background = memDotBg
                layoutParams = ui.lp(resDotSize, resDotSize)
            }
        )
        memItem.addView(ui.text("内存：", 12.5f, Palette.MUTED).apply { layoutParams = ui.lp(wrap, wrap, l = ui.dp(6f)) })
        memValue = ui.text("—", 12.5f, Palette.TEXT)
        memItem.addView(memValue)
        meta.addView(memItem)

        cpuDotBg = ui.dot(Palette.OK)
        val cpuItem = ui.horizontal().apply {
            layoutParams = ui.lp(wrap, wrap, l = ui.pick(16f, 22f, 28f))
        }
        cpuItem.addView(
            View(activity).apply {
                background = cpuDotBg
                layoutParams = ui.lp(resDotSize, resDotSize)
            }
        )
        cpuItem.addView(ui.text("CPU：", 12.5f, Palette.MUTED).apply { layoutParams = ui.lp(wrap, wrap, l = ui.dp(6f)) })
        cpuValue = ui.text("—", 12.5f, Palette.TEXT)
        cpuItem.addView(cpuValue)
        meta.addView(cpuItem)
        head.addView(meta)
        card.addView(head, ui.lp(match, wrap, b = ui.pick(12f, 14f, 16f)))

        rowAdb = statusRow("ADB 通道")
        rowPoll = statusRow("车辆数据")
        rowSend = statusRow("Webhook 上报")
        rowCadence = statusRow("发送节奏")
        // 发送节奏说明：行尾小问号，点击弹出说明弹窗
        val markSize = ui.pick(18f, 20f, 22f)
        val rhythmHelp = ui.text("?", 11f, Palette.MUTED, bold = true).apply {
            gravity = Gravity.CENTER
            background = ui.rounded(Palette.CARD_2, Palette.LINE, 1f, 20f)
            layoutParams = ui.lp(markSize, markSize, l = ui.pick(8f, 10f, 12f))
            isClickable = true
            isFocusable = true
            setOnClickListener { dialogs.showRhythm() }
        }
        rowCadence.root.addView(rhythmHelp)
        rowGps = statusRow("GPS 坐标")
        val btnGpsReregister = ui.button("重新注册", compact = true) { actions.onReregisterGps() }
        btnGpsReregister.layoutParams = ui.lp(wrap, wrap, l = ui.pick(8f, 10f, 12f))
        rowGps.root.addView(btnGpsReregister)
        gpsDivider = ui.divider()
        rowLast = statusRow("最近一次发送")
        listOf(rowAdb, rowPoll, rowSend, rowCadence).forEach {
            card.addView(it.root, ui.lp(match, wrap))
            card.addView(ui.divider())
        }
        card.addView(rowGps.root, ui.lp(match, wrap))
        card.addView(gpsDivider)
        card.addView(rowLast.root, ui.lp(match, wrap))

        lastError = ui.text("", 12.5f, Palette.ERR).apply {
            visibility = View.GONE
            layoutParams = ui.lp(match, wrap, t = ui.dp(6f))
        }
        card.addView(lastError)

        val row = ui.horizontal()
        row.gravity = Gravity.CENTER_VERTICAL
        val gap = ui.pick(10f, 14f, 16f)
        val btnRefresh = ui.button("刷新状态") { actions.onRefresh() }
        val btnPreview = ui.button("上报记录") { openPreview() }
        val btnLog = ui.button("运行日志") { dialogs.showStartupLog(StartupLog.read(activity)) }
        listOf(btnRefresh, btnPreview, btnLog).forEachIndexed { i, b ->
            b.layoutParams = ui.lp(0, wrap, weight = 1f, r = if (i < 2) gap else 0)
            row.addView(b)
        }
        card.addView(row, ui.lp(match, wrap, t = ui.pick(14f, 18f, 22f)))
        return card
    }

    /* ---------- ADB 权限卡片 ---------- */

    private fun buildAdbCard(): View {
        val card = ui.card()
        card.addView(cardTitle("ADB 权限", "读取车辆数据的唯一通道"), ui.lp(match, wrap, b = ui.pick(12f, 14f, 16f)))

        rowAdb2 = statusRow("当前权限")
        rowRestore = statusRow("重启后自动恢复 ADB")
        rowA11y = statusRow("无障碍服务")
        rowAutostart = statusRow("开机自启")
        listOf(rowAdb2, rowRestore, rowA11y).forEach {
            card.addView(it.root, ui.lp(match, wrap))
            card.addView(ui.divider())
        }
        card.addView(rowAutostart.root, ui.lp(match, wrap))

        card.addView(
            hintText("固定开启（不可关闭）：DiLink 2606+ 固件重启会关闭 5555 端口，应用会自动通过系统无线调试重新拉起；需车机已连接 Wi-Fi。")
        )

        connectAdbButton = ui.button("连接 ADB（同意授权）", primary = true) { actions.onConnectAdb() }
        busyButtons.add(connectAdbButton)
        val btnHelp = ui.button("如何打开 ADB / 授权步骤", ghost = true) { dialogs.showAdbHelp() }
        val row = ui.horizontal()
        val gap = ui.pick(10f, 14f, 16f)
        connectAdbButton.layoutParams = ui.lp(0, wrap, weight = 1f, r = gap)
        btnHelp.layoutParams = ui.lp(0, wrap, weight = 1f)
        row.addView(connectAdbButton)
        row.addView(btnHelp)
        card.addView(row, ui.lp(match, wrap, t = ui.pick(14f, 18f, 22f)))
        return card
    }

    /* ---------- Webhook 设置卡片 ---------- */

    private fun buildWebhookCard(): View {
        val card = ui.card()
        val titleRow = cardTitle("Webhook 设置", "遥测数据 POST 到你的服务器")
        titleRow.addView(View(activity), ui.lp(0, 1, weight = 1f))
        // 手机扫码录入：在手机上填写 URL 与请求头后提交回车机（仅弹窗打开期间临时起一个本地页面）
        val btnScan = ui.button("扫码录入", compact = true) { actions.onPhoneConfig() }
        titleRow.addView(btnScan, ui.lp(wrap, wrap, l = ui.dp(8f)))
        // 下方开关行自带上下内边距，标题行不再额外加底部间距，避免中间空隙过大
        card.addView(titleRow, ui.lp(match, wrap))

        // 启用开关
        val (enabledRow, swEnabled) = ui.switchRow("启用 Webhook 上报", "关闭后仅轮询，不发送任何数据", false) { }
        chkEnabled = swEnabled
        card.addView(enabledRow, ui.lp(match, wrap))
        card.addView(ui.divider())

        // Webhook URL
        val urlField = ui.vertical().apply {
            layoutParams = ui.lp(match, wrap, t = ui.pick(12f, 16f, 18f))
        }
        urlField.addView(ui.text("Webhook URL", 13f, Palette.LABEL).apply { layoutParams = ui.lp(wrap, wrap, b = ui.dp(6f)) })
        inUrl = ui.input("https://example.com/telemetry", InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI)
        inUrl.edit.layoutParams = ui.lp(match, wrap)
        inUrl.edit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updateUrlHint()
            }
        })
        urlField.addView(inUrl.edit)
        urlHint = hintText("支持 http:// 或 https:// 开头的任意地址")
        urlField.addView(urlHint)
        card.addView(urlField)

        // 自定义请求头
        val headerSection = ui.vertical().apply {
            layoutParams = ui.lp(match, wrap, t = ui.pick(12f, 16f, 18f))
        }
        val labelRow = ui.horizontal()
        labelRow.addView(ui.text("自定义请求头（可选）", 13f, Palette.LABEL))
        labelRow.addView(View(activity), ui.lp(0, 1, weight = 1f))
        chkShowHeaders = CheckBox(activity).apply {
            text = "显示值"
            setTextColor(Palette.MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, ui.sp(12f))
            buttonTintList = ColorStateList.valueOf(Palette.ACCENT)
            setPadding(0, 0, 0, 0)
            minimumHeight = 0
            minimumWidth = 0
            setOnCheckedChangeListener { _, checked -> setHeaderValuesVisible(checked) }
        }
        labelRow.addView(chkShowHeaders, ui.lp(wrap, wrap, l = ui.dp(8f)))
        headerSection.addView(labelRow, ui.lp(match, wrap, b = ui.dp(6f)))
        headerBox = ui.vertical()
        headerSection.addView(headerBox, ui.lp(match, wrap))
        val addHeader = ui.button("＋ 添加请求头") { addHeaderRow("", "") }
        addHeader.layoutParams = ui.lp(wrap, wrap, t = ui.pick(10f, 12f, 14f))
        headerSection.addView(addHeader)
        headerSection.addView(hintText("名称和值原样发送，例如 Authorization → Bearer xxx；留空的行不会发送，值不会写入日志"))
        card.addView(headerSection)

        // GPS 开关
        val (gpsRow, swGps) = ui.switchRow("随数据发送 GPS 坐标", "开启后 JSON 额外包含 lat / lon / heading，默认开启", true) { }
        chkGps = swGps
        card.addView(gpsRow, ui.lp(match, wrap, t = ui.pick(8f, 8f, 10f)))
        card.addView(ui.divider())

        // 电池容量
        val capField = ui.vertical().apply {
            layoutParams = ui.lp(match, wrap, t = ui.pick(12f, 16f, 18f))
        }
        capField.addView(ui.text("电池额定容量（kWh）", 13f, Palette.LABEL).apply { layoutParams = ui.lp(wrap, wrap, b = ui.dp(6f)) })
        inCapacity = ui.input("61.4", InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        inCapacity.edit.layoutParams = ui.lp(match, wrap)
        capField.addView(inCapacity.edit)
        capField.addView(hintText("用于上报字段 capacity，按实际电池容量填写，默认 61.4"))
        card.addView(capField)

        // 车牌号
        val modelField = ui.vertical().apply {
            layoutParams = ui.lp(match, wrap, t = ui.pick(12f, 16f, 18f))
        }
        modelField.addView(ui.text("车牌号（可选）", 13f, Palette.LABEL).apply { layoutParams = ui.lp(wrap, wrap, b = ui.dp(6f)) })
        inModel = ui.input("选填，例如 陕ADR6666", InputType.TYPE_CLASS_TEXT)
        inModel.edit.layoutParams = ui.lp(match, wrap)
        modelField.addView(inModel.edit)
        modelField.addView(hintText("用于上报字段 plate，留空则不上报该字段"))
        card.addView(modelField)

        saveStatus = ui.text("", 12.5f, Palette.ERR).apply {
            visibility = View.GONE
            layoutParams = ui.lp(match, wrap, t = ui.dp(6f))
        }
        card.addView(saveStatus)

        val btnSave = ui.button("保存设置", primary = true) { actions.onSave(readForm()) }
        val btnTest = ui.button("立即测试发送") { actions.onTest(readForm()) }
        val btnExport = ui.button("导出配置") { actions.onExport() }
        val btnImport = ui.button("导入配置") { actions.onImport() }
        busyButtons.add(btnSave)
        busyButtons.add(btnTest)
        busyButtons.add(btnExport)
        busyButtons.add(btnImport)
        val gap = ui.pick(10f, 14f, 16f)
        val row = ui.horizontal()
        listOf(btnSave, btnTest, btnExport, btnImport).forEachIndexed { i, b ->
            b.layoutParams = ui.lp(0, wrap, weight = 1f, r = if (i < 3) gap else 0)
            row.addView(b)
        }
        card.addView(row, ui.lp(match, wrap, t = ui.pick(14f, 18f, 22f)))
        return card
    }

    private fun addHeaderRow(key: String, value: String) {
        val gap = ui.pick(6f, 8f, 10f)
        val row = ui.horizontal().apply {
            layoutParams = ui.lp(match, wrap, t = gap)
        }
        val keyField = ui.input("名称，如 Authorization", InputType.TYPE_CLASS_TEXT)
        keyField.edit.layoutParams = ui.lp(0, wrap, weight = 1f)
        keyField.edit.setText(key)
        // 值输入框始终使用普通文本类型，隐藏时用 TransformationMethod 显示为圆点；
        // 避免 setInputType 反复重建输入连接 / 键监听 / 输入法状态（频繁点「显示值」时很耗 CPU）
        val valueField = ui.input("值，如 Bearer xxx", InputType.TYPE_CLASS_TEXT)
        valueField.edit.layoutParams = ui.lp(0, wrap, weight = 1.3f, l = gap)
        valueField.edit.setText(value)
        valueField.edit.transformationMethod =
            if (chkShowHeaders.isChecked) null else PasswordTransformationMethod.getInstance()
        val del = ui.button("删除", ghost = true, compact = true) {
            (row.parent as? ViewGroup)?.removeView(row)
        }
        del.layoutParams = ui.lp(wrap, wrap, l = gap)
        row.addView(keyField.edit)
        row.addView(valueField.edit)
        row.addView(del)
        headerBox.addView(row)
    }

    private fun setHeaderValuesVisible(show: Boolean) {
        val method = if (show) null else PasswordTransformationMethod.getInstance()
        for (i in 0 until headerBox.childCount) {
            val row = headerBox.getChildAt(i) as? LinearLayout ?: continue
            val valueEdit = row.getChildAt(1) as? EditText ?: continue
            valueEdit.transformationMethod = method
        }
    }

    /* ---------- 表单读写 ---------- */

    fun bindForm(settings: JSONObject) {
        chkEnabled.checked = settings.optBoolean("enabled", false)
        inUrl.edit.setText(settings.optString("url", ""))
        chkGps.checked = settings.optBoolean("sendLocation", true)
        val rawCap = settings.optDouble("capacityKwh", SlimSettings.DEFAULT_BATTERY_CAPACITY)
        val cap = if (rawCap.isNaN() || rawCap <= 0.0) SlimSettings.DEFAULT_BATTERY_CAPACITY else rawCap
        inCapacity.edit.setText(formatNumber(cap))
        inModel.edit.setText(settings.optString("carModel", ""))
        headerBox.removeAllViews()
        settings.optJSONArray("headers")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                addHeaderRow(o.optString("key", ""), o.optString("value", ""))
            }
        }
        setSaveError(null)
        updateUrlHint()
    }

    fun readForm(): JSONObject {
        val headers = JSONArray()
        for (i in 0 until headerBox.childCount) {
            val row = headerBox.getChildAt(i) as? LinearLayout ?: continue
            val key = (row.getChildAt(0) as? EditText)?.text?.toString()?.trim().orEmpty()
            val value = (row.getChildAt(1) as? EditText)?.text?.toString()?.trim().orEmpty()
            if (key.isNotEmpty() || value.isNotEmpty()) {
                headers.put(JSONObject().put("key", key).put("value", value))
            }
        }
        val cap = inCapacity.edit.text.toString().trim().replace(',', '.').toDoubleOrNull()
        val capacity = if (cap != null && cap > 0.0) cap else SlimSettings.DEFAULT_BATTERY_CAPACITY
        return JSONObject()
            .put("enabled", chkEnabled.checked)
            .put("url", inUrl.edit.text.toString().trim())
            .put("headers", headers)
            .put("sendLocation", chkGps.checked)
            .put("capacityKwh", capacity)
            .put("carModel", inModel.edit.text.toString().trim())
    }

    private fun formatNumber(v: Double): String {
        val floor = Math.floor(v)
        return if (v == floor && !v.isInfinite()) floor.toLong().toString() else v.toString()
    }

    private fun updateUrlHint() {
        val url = inUrl.edit.text.toString().trim()
        if (url.isEmpty()) {
            inUrl.setInvalid(false)
            urlHint.text = "支持 http:// 或 https:// 开头的任意地址"
            urlHint.setTextColor(Palette.MUTED)
            return
        }
        val ok = SlimSettings.isAllowedUrl(url)
        inUrl.setInvalid(!ok)
        urlHint.text = if (ok) "支持 http:// 或 https:// 开头的任意地址" else "URL 需以 http:// 或 https:// 开头"
        urlHint.setTextColor(if (ok) Palette.MUTED else Palette.ERR)
    }

    fun setSaveError(msg: String?) {
        if (msg.isNullOrEmpty()) {
            saveStatus.visibility = View.GONE
            saveStatus.text = ""
        } else {
            saveStatus.text = msg
            saveStatus.visibility = View.VISIBLE
        }
    }

    fun setBusy(busy: Boolean) {
        for (b in busyButtons) {
            b.isEnabled = !busy
            b.alpha = if (busy) 0.5f else 1f
        }
    }

    /* ---------- 状态渲染 ---------- */

    fun render(state: JSONObject) {
        lastState = state
        val adb = state.optJSONObject("adb") ?: JSONObject()
        val svc = state.optJSONObject("service") ?: JSONObject()
        val settings = state.optJSONObject("settings") ?: JSONObject()

        val version = state.optString("version", "")
        val versionText = if (version.isNotEmpty()) "v$version" else "v—"
        if (versionText != lastVersionText) {
            lastVersionText = versionText
            verBadge.text = versionText
        }

        val adbStatus = adb.optString("status", "UNKNOWN")
        val adbLabel = adbLabel(adbStatus)
        rowAdb.set(adbLabel.second, adbLabel.first, adbLabel.second)
        rowAdb2.set(adbLabel.second, adbLabel.first, adbLabel.second)

        val running = svc.optBoolean("running", false)
        val lastPollAt = svc.optLong("lastPollAt", 0L)
        if (!running) {
            rowPoll.set("err", "服务未运行", "err")
        } else if (adbStatus == "OK" || lastPollAt > 0L) {
            rowPoll.set(
                "ok",
                if (lastPollAt > 0L) "正常 · ${fmtClock(lastPollAt)}（${fmtAgo(lastPollAt)}）" else "正常",
                "ok",
            )
        } else {
            rowPoll.set("warn", "等待数据", "warn")
        }

        val enabledWebhook = settings.optBoolean("enabled", false)
        val url = settings.optString("url", "")
        val lastHttpCode = svc.optInt("lastHttpCode", 0)
        val sendDot: String
        val sendText: String
        val sendCls: String
        when {
            !running -> {
                sendDot = "err"; sendText = "服务未运行"; sendCls = "err"
            }
            !enabledWebhook -> {
                sendDot = "idle"; sendText = "已关闭"; sendCls = ""
            }
            url.isEmpty() -> {
                sendDot = "warn"; sendText = "未填写 URL"; sendCls = "warn"
            }
            lastHttpCode in 200..299 -> {
                sendDot = "ok"; sendText = "正常（HTTP $lastHttpCode）"; sendCls = "ok"
            }
            lastHttpCode > 0 -> {
                sendDot = "err"; sendText = "失败（HTTP $lastHttpCode）"; sendCls = "err"
            }
            else -> {
                sendDot = "warn"; sendText = "已启用，等待首次发送"; sendCls = "warn"
            }
        }
        rowSend.set(sendDot, sendText, sendCls)

        val webhookReady = enabledWebhook && url.isNotEmpty()
        rowCadence.set(if (webhookReady) "ok" else "idle", cadenceText(svc.optString("cadence", "")), "")

        // GPS 坐标状态：仅在已保存设置开启「随数据发送 GPS 坐标」时显示（关闭时整行隐藏）
        val showGps = settings.optBoolean("sendLocation", true)
        if (showGps != lastGpsVisible) {
            lastGpsVisible = showGps
            val vis = if (showGps) View.VISIBLE else View.GONE
            rowGps.root.visibility = vis
            gpsDivider.visibility = vis
        }
        if (showGps) {
            val gpsPermission = svc.optBoolean("gpsPermission", false)
            val gpsRegistered = svc.optBoolean("gpsRegistered", false)
            val gpsFixAt = svc.optLong("gpsFixAt", 0L)
            when {
                !running -> rowGps.set("err", "服务未运行", "err")
                !webhookReady -> rowGps.set("idle", "Webhook 未启用", "")
                !gpsPermission -> rowGps.set("warn", "未授予定位权限", "warn")
                gpsFixAt > 0L && System.currentTimeMillis() - gpsFixAt <= GPS_FRESH_MS ->
                    rowGps.set("ok", "正常 · ${fmtClock(gpsFixAt)}（${fmtAgo(gpsFixAt)}）", "ok")
                gpsRegistered -> rowGps.set("warn", "等待 GPS 定位", "warn")
                else -> rowGps.set("warn", "GPS 监听未注册", "warn")
            }
        }

        val lastSendAt = svc.optLong("lastSendAt", 0L)
        if (lastSendAt > 0L) {
            val ok = lastHttpCode in 200..299
            rowLast.set(if (ok) "ok" else "err", "${fmtClock(lastSendAt)}（${fmtAgo(lastSendAt)}）", "")
        } else {
            rowLast.set("idle", "尚未发送", "")
        }

        // 资源占用（内存一位小数，值未变时不更新控件）
        val mem = svc.optDouble("memMb", 0.0)
        val memCls = when {
            mem > 400 -> "err"
            mem > 250 -> "warn"
            mem > 0 -> "ok"
            else -> "idle"
        }
        if (memCls != lastMemDot) {
            lastMemDot = memCls
            memDotBg.setColor(dotColor(memCls))
        }
        val memText = if (mem > 0) String.format(Locale.US, "%.1f MB", mem) else "—"
        if (memText != lastMemText) {
            lastMemText = memText
            memValue.text = memText
            memValue.setTextColor(if (memCls == "idle") Palette.TEXT else valueColor(memCls))
        }
        val cpu = svc.optDouble("cpuPercent", 0.0)
        val cpuCls = when {
            cpu > 60 -> "err"
            cpu > 30 -> "warn"
            else -> "ok"
        }
        if (cpuCls != lastCpuDot) {
            lastCpuDot = cpuCls
            cpuDotBg.setColor(dotColor(cpuCls))
            cpuValue.setTextColor(valueColor(cpuCls))
        }
        val cpuText = String.format(Locale.US, "%.1f%%", cpu)
        if (cpuText != lastCpuText) {
            lastCpuText = cpuText
            cpuValue.text = cpuText
        }

        // 错误提示
        val svcErr = svc.optString("lastError", "")
        val adbErr = adb.optString("lastError", "")
        val errText = when {
            svcErr.isNotEmpty() -> svcErr
            adbErr.isNotEmpty() -> "ADB: $adbErr"
            else -> ""
        }
        if (errText.isNotEmpty()) {
            if (lastError.text.toString() != errText) lastError.text = errText
            if (lastError.visibility != View.VISIBLE) lastError.visibility = View.VISIBLE
        } else if (lastError.visibility != View.GONE) {
            lastError.visibility = View.GONE
        }

        // ADB 权限卡片其余状态
        val restoreStatus = adb.optString("restoreStatus", "idle")
        val restoreCls = when (restoreStatus) {
            "ok" -> "ok"
            "warn" -> "warn"
            "err" -> "err"
            else -> ""
        }
        rowRestore.set(restoreStatus.ifEmpty { "idle" }, adb.optString("restoreNote", "已开启"), restoreCls)
        val a11y = adb.optBoolean("a11yEnabled", false)
        rowA11y.set(if (a11y) "ok" else "warn", if (a11y) "已开启" else "未开启", if (a11y) "ok" else "warn")
        val autoStart = adb.optBoolean("autoStart", false)
        rowAutostart.set(if (autoStart) "ok" else "err", if (autoStart) "已开启" else "未开启", if (autoStart) "ok" else "err")

        updatePreviewIfOpen()
    }

    private fun adbLabel(status: String): Pair<String, String> = when (status) {
        "OK" -> "已连接，可读取车辆数据" to "ok"
        "NOT_ENABLED" -> "ADB 未开启" to "warn"
        "OFF_AFTER_REBOOT" -> "重启后 ADB 已关闭" to "err"
        "NO_ACCESS" -> "需要授权（请点连接 ADB 并在车机上允许）" to "err"
        "HELPER_DOWN" -> "ADB 已连，数据服务未就绪" to "warn"
        "CONNECTING" -> "正在连接…" to "warn"
        else -> "未检测" to ""
    }

    private fun cadenceText(cadence: String): String = when (cadence) {
        "DRIVING" -> "行驶 1s"
        "CHARGING" -> "充电 8s"
        "PARKED" -> "停车 30s"
        "IDLE" -> "待机 30s"
        else -> cadence.ifEmpty { "—" }
    }

    /* ---------- 数据预览 ---------- */

    private fun openPreview() {
        if (previewDialog != null) return
        val (json, brief) = computePreview()
        val logs = lastState?.optJSONArray("logs")
        previewDialog = dialogs.openPreview(json, brief, logs) { previewDialog = null }
    }

    private fun updatePreviewIfOpen() {
        val dialog = previewDialog ?: return
        val (json, brief) = computePreview()
        dialog.update(json, brief, lastState?.optJSONArray("logs"))
    }

    /** 与 HTML renderPreview 一致：优先最近一次真实上报，没有时按当前表单投影。 */
    private fun computePreview(): Pair<String, String> {
        val state = lastState ?: return "暂无上报数据" to ""
        val svc = state.optJSONObject("service") ?: JSONObject()
        val sent = svc.optJSONObject("lastPayload") ?: JSONObject()
        val hasSent = sent.length() > 0
        val payload = if (hasSent) {
            JSONObject(sent.toString())
        } else {
            JSONObject((svc.optJSONObject("payload") ?: JSONObject()).toString())
        }
        if (!hasSent) {
            val cap = inCapacity.edit.text.toString().trim().replace(',', '.').toDoubleOrNull()
            if (cap != null && cap > 0.0) payload.put("capacity", cap)
            val model = inModel.edit.text.toString().trim()
            if (model.isNotEmpty()) payload.put("plate", model) else payload.remove("plate")
            if (!payload.has("utc")) payload.put("utc", System.currentTimeMillis() / 1000L)
            if (!chkGps.checked) {
                payload.remove("lat")
                payload.remove("lon")
                payload.remove("heading")
            }
        }
        val keys = payload.keys().asSequence().toList()
        if (keys.isEmpty()) return "暂无上报数据" to ""
        val sb = StringBuilder("{\n")
        keys.forEachIndexed { i, k ->
            sb.append("  \"").append(k).append("\": ").append(jsonValue(payload.opt(k)))
            if (i < keys.size - 1) sb.append(',')
            sb.append('\n')
        }
        sb.append('}')
        return sb.toString() to "（${keys.size} 个字段，点击展开 / 收起）"
    }

    private fun jsonValue(v: Any?): String = when (v) {
        null, JSONObject.NULL -> "null"
        is String -> JSONObject.quote(v)
        else -> v.toString()
    }

    /* ---------- 弹窗入口 ---------- */

    fun showPhoneConfig(
        initialConfig: JSONObject,
        onSubmit: (JSONObject) -> String?,
        onSaved: () -> Unit,
    ) {
        if (phoneConfigDialog?.isShowing == true) return
        phoneConfigDialog = dialogs.showPhoneConfig(
            initialConfig = initialConfig,
            onSubmit = onSubmit,
            onSaved = onSaved,
            // 关闭后释放引用，避免已 dismiss 的 Dialog 连同视图树和回调一直被设置页持有
            onDismissed = { phoneConfigDialog = null },
        )
    }

    fun showImportPicker(files: JSONArray) {
        dialogs.showImport(files) { uri -> actions.onPickImport(uri) }
    }

    fun showAutostartReminder() {
        dialogs.showAutostart(
            onOpen = { actions.onOpenAutostart() },
            onDismiss = { actions.onDismissAutostart() },
        )
    }

    /* ---------- 轻提示 ---------- */

    fun showToast(message: String, ok: Boolean = true) {
        toastView.background = if (ok) toastOkBg else toastErrBg
        toastView.text = message
        toastView.visibility = View.VISIBLE
        toastHandler.removeCallbacks(hideToastRunnable)
        toastHandler.postDelayed(hideToastRunnable, 2600L)
    }

    /* ---------- 时间格式 ---------- */

    private fun fmtClock(ts: Long): String =
        if (ts <= 0L) "—" else SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(ts))

    private fun fmtAgo(ts: Long): String {
        if (ts <= 0L) return ""
        val diff = ((System.currentTimeMillis() - ts) / 1000L).coerceAtLeast(0L)
        return when {
            diff < 5 -> "刚刚"
            diff < 60 -> "$diff 秒前"
            diff < 3600 -> "${diff / 60} 分钟前"
            else -> "${diff / 3600} 小时前"
        }
    }

    companion object {
        /** 与 TelemetryService 的定位新鲜度窗口一致（60 秒）。 */
        private const val GPS_FRESH_MS = 60_000L
    }
}
