package cn.xianyum.evreport.ui

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import cn.xianyum.evreport.R
import cn.xianyum.evreport.StartupLog
import cn.xianyum.evreport.config.LanAddress
import cn.xianyum.evreport.config.PhoneConfigServer
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min

/**
 * 设置页各弹窗（ADB 教程 / 数据预览 / 保活日志 / 自启动提醒 / 导入选择）。
 * 统一暗色卡片样式，长内容弹窗标题固定、内容区限制高度后内部滚动，对应 HTML 的 modal 约定。
 */
class Dialogs(private val activity: Activity, private val ui: Ui) {

    private val match = ViewGroup.LayoutParams.MATCH_PARENT
    private val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

    /** 高度上限由外部控制（AT_MOST），内容不足时自适应收缩，超出时内部滚动。 */
    private class MaxHeightScrollView(context: Context, private val maxHeightPx: Int) : ScrollView(context) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec(maxHeightPx, MeasureSpec.AT_MOST))
        }
    }

    private fun modalCard(): LinearLayout = ui.card().apply {
        setPadding(
            ui.pick(16f, 22f, 22f),
            ui.pick(16f, 22f, 22f),
            ui.pick(16f, 22f, 22f),
            ui.pick(16f, 22f, 22f),
        )
    }

    private fun header(title: String, sub: String?, onClose: () -> Unit): LinearLayout {
        val row = ui.horizontal()
        row.addView(ui.text(title, 15f, Palette.TEXT, bold = true))
        if (sub != null) {
            row.addView(
                ui.text(sub, 12f, Palette.MUTED).apply {
                    layoutParams = ui.lp(wrap, wrap, l = ui.dp(8f))
                }
            )
        }
        row.addView(View(activity), ui.lp(0, 1, weight = 1f))
        val close = ui.button("关闭", ghost = true, compact = true) { onClose() }
        close.layoutParams = ui.lp(wrap, wrap, l = ui.dp(10f))
        row.addView(close)
        return row
    }

    private fun showDialog(content: View): Dialog {
        val dialog = Dialog(activity, R.style.Theme_Slim_Dialog)
        dialog.setContentView(content)
        dialog.setCanceledOnTouchOutside(true)
        dialog.show()
        val widthFraction = when (ui.tier) {
            2 -> 0.80f
            1 -> 0.86f
            else -> 0.92f
        }
        val maxWidthDp = when (ui.tier) {
            2 -> 1140f
            1 -> 980f
            else -> 720f
        }
        val width = min((ui.screenWidthPx * widthFraction).toInt(), ui.dp(maxWidthDp))
        dialog.window?.setLayout(width, wrap)
        return dialog
    }

    private fun paragraph(lead: String, rest: String, sizeSp: Float = 13f): TextView {
        val ssb = SpannableStringBuilder()
        if (lead.isNotEmpty()) {
            val start = ssb.length
            ssb.append(lead)
            ssb.setSpan(StyleSpan(Typeface.BOLD), start, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        ssb.append(rest)
        return ui.text("", sizeSp, Palette.BODY).apply {
            setText(ssb, TextView.BufferType.SPANNABLE)
            setLineSpacing(0f, 1.15f)
            layoutParams = ui.lp(match, wrap, t = ui.dp(6f))
        }
    }

    /* ---------- 如何打开 ADB / 授权步骤 ---------- */

    fun showAdbHelp() {
        var dialog: Dialog? = null
        val card = modalCard()
        card.addView(header("如何打开 ADB / 授权步骤", null) { dialog?.dismiss() }, ui.lp(match, wrap, b = ui.dp(8f)))
        val scroll = MaxHeightScrollView(activity, (ui.screenHeightPx * 0.76f).toInt())
        val body = ui.vertical()
        body.addView(paragraph("首次连接：", "点「连接 ADB」后，DiLink 会弹出「Allow ADB debugging?」对话框，点 Allow，并勾选 Always allow from this computer。之后应用会自动复用 RSA 密钥，不再询问。"))
        body.addView(paragraph("DiLink 3 / 4：", "进入 设置 → Version Management，连续点按 Reset to factory default 文字 10 次，打开 Debug Mode when USB is Connected 和 Wireless adb debug switch。"))
        body.addView(paragraph("DiLink 5.0：", "ADB 被锁定，需通过车机屏幕上的二维码远程解锁工程菜单后再开启。"))
        body.addView(paragraph("重启后失效（2606+ 固件）：", "「重启后自动恢复 ADB」固定开启。应用会通过 Android 无线调试重新拉起 5555 端口；首次在某个 Wi-Fi 网络下会弹出「Allow wireless debugging on this network?」，应用的无障碍服务会自动勾选 Always allow on this network 并点 ALLOW。前提：车机 Wi-Fi 已连接任意可用网络（Android 系统限制，无法绕过）。"))
        body.addView(paragraph("状态含义：", "OK 可正常读取；未开启 端口未监听；需要授权 改用「连接 ADB」点 Allow；重启后失效 用自动恢复；无法访问 检查固件/网络。"))
        body.addView(paragraph("联系微信：", "80616059"))
        scroll.addView(body)
        card.addView(scroll, ui.lp(match, wrap))
        dialog = showDialog(card)
    }

    /* ---------- 发送节奏说明 ---------- */

    fun showRhythm() {
        var dialog: Dialog? = null
        val card = modalCard()
        card.addView(header("发送节奏", "无队列、无补发") { dialog?.dismiss() }, ui.lp(match, wrap, b = ui.dp(8f)))
        val scroll = MaxHeightScrollView(activity, (ui.screenHeightPx * 0.6f).toInt())
        val body = ui.vertical()
        body.addView(paragraph("当前节奏：", "行驶 1s · 充电 8s · 停车 30s。服务会根据车辆状态自动识别行驶 / 充电 / 停车，无需手动切换。"))
        body.addView(paragraph("失败重试：", "发送失败后冷却 60 秒再试，不会连续重试。"))
        body.addView(paragraph("数据策略：", "无队列、无补发，只上报当前实时数据；不适用的字段不会出现在 JSON 中。"))
        scroll.addView(body)
        card.addView(scroll, ui.lp(match, wrap))
        dialog = showDialog(card)
    }

    /* ---------- 启动 / 运行日志 ---------- */

    fun showStartupLog(entries: List<StartupLog.Entry>) {
        var dialog: Dialog? = null
        val card = modalCard()
        card.addView(header("启动 / 运行日志", "最多 200 条（最新在底部）") { dialog?.dismiss() }, ui.lp(match, wrap, b = ui.dp(10f)))

        val logView = ui.text("", 11.5f, Palette.STARTUP_LOG, mono = true).apply {
            setLineSpacing(0f, 1.4f)
        }
        val selectedBg = ui.rounded(Palette.CARD_2, Palette.ACCENT, 1f, 10f)
        val normalBg = ui.rounded(android.graphics.Color.TRANSPARENT, Palette.LINE, 1f, 10f)
        val categories = listOf(
            "全部",
            StartupLog.CAT_SERVICE,
            StartupLog.CAT_ADB,
            StartupLog.CAT_GPS,
            StartupLog.CAT_A11Y,
        )
        val chips = ArrayList<Pair<TextView, String>>()
        fun applyFilter(selected: String) {
            val shown = if (selected == "全部") entries else entries.filter { it.category == selected }
            logView.text = shown.joinToString("\n") { it.line }.ifEmpty { "该分类暂无记录" }
            for ((chip, cat) in chips) {
                val active = cat == selected
                chip.background = if (active) selectedBg else normalBg
                chip.setTextColor(if (active) Palette.TEXT else Palette.MUTED)
            }
        }
        val filterRow = ui.horizontal()
        val chipGap = ui.pick(6f, 8f, 10f)
        categories.forEachIndexed { i, cat ->
            val chip = ui.button(cat, compact = true, ghost = true) { applyFilter(cat) }
            chip.layoutParams = ui.lp(0, wrap, weight = 1f, r = if (i < categories.size - 1) chipGap else 0)
            chips.add(chip to cat)
            filterRow.addView(chip)
        }
        card.addView(filterRow, ui.lp(match, wrap, b = ui.dp(10f)))

        val scroll = MaxHeightScrollView(activity, (ui.screenHeightPx * 0.68f).toInt())
        scroll.addView(logView)
        card.addView(scroll, ui.lp(match, wrap))
        applyFilter("全部")
        dialog = showDialog(card)
    }

    /* ---------- 自启动提醒 ---------- */

    fun showAutostart(onOpen: () -> Unit, onDismiss: () -> Unit) {
        var dialog: Dialog? = null
        val card = modalCard()
        card.addView(header("建议允许自启动", null) { dialog?.dismiss() }, ui.lp(match, wrap, b = ui.dp(8f)))
        val body = ui.vertical()
        body.addView(paragraph("", "为保证车机重启后「车机遥测」能自动在后台运行，请在比亚迪自启动管理中允许本应用自启动，并关闭后台限制："))
        body.addView(paragraph("DiLink 设置 → General → Disable background Apps → 车机遥测 → OFF", ""))
        body.addView(paragraph("", "如果自启动被禁止，车机可能结束后台服务，导致数据停止上报。"))
        card.addView(body)
        val row = ui.horizontal()
        val open = ui.button("打开自启动设置", primary = true) {
            dialog?.dismiss()
            onOpen()
        }
        open.layoutParams = ui.lp(0, wrap, weight = 1f)
        row.addView(open)
        card.addView(row, ui.lp(match, wrap, t = ui.pick(14f, 18f, 22f)))
        val d = showDialog(card)
        dialog = d
        d.setOnDismissListener { onDismiss() }
    }

    /* ---------- 导入配置选择 ---------- */

    fun showImport(files: JSONArray, onPick: (String) -> Unit) {
        var dialog: Dialog? = null
        val card = modalCard()
        card.addView(header("选择要导入的配置", "下载目录中的 evreport-settings-*.json") { dialog?.dismiss() }, ui.lp(match, wrap, b = ui.dp(12f)))
        val scroll = MaxHeightScrollView(activity, (ui.screenHeightPx * 0.7f).toInt())
        val list = ui.vertical()
        val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        for (i in 0 until files.length()) {
            val f = files.optJSONObject(i) ?: continue
            val uri = f.optString("uri", "")
            val name = f.optString("name", "")
            val time = f.optLong("time", 0L)
            val item = ui.horizontal().apply {
                background = ui.rounded(Palette.PANEL_BG, Palette.LINE, 1f, 8f)
                setPadding(ui.pick(10f, 12f, 12f), ui.pick(7f, 9f, 9f), ui.pick(10f, 12f, 12f), ui.pick(7f, 9f, 9f))
                isClickable = true
                setOnClickListener {
                    dialog?.dismiss()
                    onPick(uri)
                }
            }
            val nameView = ui.text(name, 12f, Palette.LABEL, mono = true).apply {
                layoutParams = ui.lp(0, wrap, weight = 1f)
            }
            val timeView = ui.text(if (time > 0) timeFmt.format(Date(time)) else "", 12.5f, Palette.LOG_IDX).apply {
                layoutParams = ui.lp(wrap, wrap, l = ui.dp(8f))
            }
            item.addView(nameView)
            item.addView(timeView)
            list.addView(item, ui.lp(match, wrap, t = if (i > 0) ui.pick(6f, 8f, 8f) else 0))
        }
        scroll.addView(list)
        card.addView(scroll, ui.lp(match, wrap))
        dialog = showDialog(card)
    }

    /* ---------- 手机扫码录入 Webhook ---------- */

    /**
     * 车机显示二维码，手机扫码打开临时页面填写 Webhook URL 与请求头。
     * 仅在弹窗打开期间启动本地服务，关闭弹窗 / 保存成功 / 5 分钟超时都会立即停止。
     * [onSubmit] 在服务线程执行，返回 null 表示保存成功，否则返回错误文案回显到手机页面。
     */
    fun showPhoneConfig(
        initialConfig: JSONObject,
        onSubmit: (JSONObject) -> String?,
        onSaved: () -> Unit,
        onDismissed: () -> Unit = {},
    ): Dialog {
        var dialog: Dialog? = null
        var server: PhoneConfigServer? = null
        var sessionId = 0
        val mainHandler = Handler(Looper.getMainLooper())
        val card = modalCard()
        card.addView(header("手机扫码录入 Webhook", "手机扫码填写 URL 与请求头") { dialog?.dismiss() }, ui.lp(match, wrap, b = ui.pick(10f, 12f, 14f)))

        val host = LanAddress.find()
        if (host == null) {
            card.addView(
                paragraph("", "车机当前没有可用的局域网地址。请先把车机连接到 Wi-Fi，或打开车机热点并让手机连上，再重新打开本弹窗；也可以关闭后直接在车机上手动填写。")
            )
            val ok = ui.button("知道了", primary = true) { dialog?.dismiss() }
            card.addView(ok, ui.lp(match, wrap, t = ui.pick(14f, 18f, 22f)))
            val d = showDialog(card)
            dialog = d
            d.setOnDismissListener { onDismissed() }
            return d
        }

        val qrSize = ui.pick(190f, 230f, 280f)
        val qrView = QrCodeView(activity).apply { layoutParams = ui.lp(qrSize, qrSize) }
        val urlText = ui.text("", 12f, Palette.CODE, mono = true).apply { setLineSpacing(0f, 1.25f) }
        val statusText = ui.text("", 13f, Palette.MUTED).apply { setLineSpacing(0f, 1.2f) }
        val info = ui.vertical().apply {
            layoutParams = ui.lp(0, wrap, weight = 1f, l = ui.pick(14f, 18f, 22f))
        }
        info.addView(ui.text("操作步骤", 13.5f, Palette.TEXT, bold = true))
        info.addView(
            ui.text(
                "1. 手机连接与车机相同的 Wi-Fi（或车机热点）\n2. 用手机相机 / 浏览器扫描左侧二维码\n3. 在打开的页面填写 Webhook URL 与请求头，点「发送到车机」\n4. 车机收到后自动保存并关闭本弹窗",
                12.5f,
                Palette.BODY,
            ).apply {
                setLineSpacing(0f, 1.3f)
                layoutParams = ui.lp(match, wrap, t = ui.dp(6f))
            }
        )
        info.addView(
            ui.text("扫码打不开？可在手机浏览器手动输入：", 12f, Palette.MUTED).apply {
                layoutParams = ui.lp(match, wrap, t = ui.pick(10f, 12f, 14f))
            }
        )
        info.addView(urlText, ui.lp(match, wrap, t = ui.dp(4f)))
        info.addView(statusText, ui.lp(match, wrap, t = ui.pick(10f, 12f, 14f)))

        fun startSession() {
            val old = server
            server = null
            old?.stop()
            val id = ++sessionId
            val session = PhoneConfigServer(
                initialConfig = initialConfig.toString(),
                onSubmit = onSubmit,
                onEnded = { reason ->
                    mainHandler.post {
                        if (id != sessionId) return@post
                        when (reason) {
                            PhoneConfigServer.EndReason.SAVED -> {
                                statusText.text = "已保存"
                                statusText.setTextColor(Palette.OK)
                                dialog?.dismiss()
                                onSaved()
                            }
                            PhoneConfigServer.EndReason.TIMEOUT -> {
                                qrView.setText(null)
                                urlText.text = "—"
                                statusText.text = "二维码已过期，请点「刷新二维码」"
                                statusText.setTextColor(Palette.WARN)
                            }
                            PhoneConfigServer.EndReason.ERROR -> {
                                qrView.setText(null)
                                urlText.text = "—"
                                statusText.text = "服务异常，请点「刷新二维码」重试"
                                statusText.setTextColor(Palette.ERR)
                            }
                            PhoneConfigServer.EndReason.CLOSED -> {
                                qrView.setText(null)
                                urlText.text = "—"
                                statusText.text = "会话已关闭，请点「刷新二维码」重试"
                                statusText.setTextColor(Palette.WARN)
                            }
                        }
                    }
                },
            )
            server = session
            if (session.start()) {
                val url = session.url(host)
                qrView.setText(url)
                urlText.text = url
                statusText.text = "等待手机提交…（5 分钟内有效）"
                statusText.setTextColor(Palette.MUTED)
            } else {
                qrView.setText(null)
                urlText.text = "—"
                statusText.text = "服务启动失败，请点「刷新二维码」重试"
                statusText.setTextColor(Palette.ERR)
            }
        }

        var lastRefreshAt = 0L
        val btnRefresh = ui.button("刷新二维码", compact = true) {
            // 防连点：重启会话会重建 socket / 线程，500ms 内忽略重复点击
            val now = SystemClock.elapsedRealtime()
            if (now - lastRefreshAt < 500L) return@button
            lastRefreshAt = now
            startSession()
        }
        val btnCancel = ui.button("取消", ghost = true, compact = true) { dialog?.dismiss() }
        val btnRow = ui.horizontal()
        btnRefresh.layoutParams = ui.lp(0, wrap, weight = 1f, r = ui.pick(8f, 10f, 12f))
        btnCancel.layoutParams = ui.lp(0, wrap, weight = 1f)
        btnRow.addView(btnRefresh)
        btnRow.addView(btnCancel)
        info.addView(btnRow, ui.lp(match, wrap, t = ui.pick(12f, 14f, 16f)))

        val body = ui.horizontal().apply { gravity = Gravity.TOP }
        body.addView(qrView)
        body.addView(info)
        card.addView(body, ui.lp(match, wrap))

        val d = showDialog(card)
        dialog = d
        // 避免误触外部区域关闭导致会话中断
        d.setCanceledOnTouchOutside(false)
        d.setOnDismissListener {
            sessionId++
            val s = server
            server = null
            s?.stop()
            mainHandler.removeCallbacksAndMessages(null)
            onDismissed()
        }
        startSession()
        return d
    }

    /* ---------- 数据预览 ---------- */

    inner class PreviewDialog internal constructor(
        private val dialog: Dialog,
        private val briefView: TextView,
        private val jsonText: TextView,
        private val logBox: LinearLayout,
    ) {
        private var lastJson: String? = null
        private var lastBrief: String? = null
        private var lastLogsKey: String? = null

        /** 只在内容真正变化时更新对应控件，轮询刷新不触发无意义的重绘。 */
        fun update(json: String, brief: String, logs: JSONArray?) {
            if (lastJson != json) {
                lastJson = json
                jsonText.text = json
            }
            if (lastBrief != brief) {
                lastBrief = brief
                briefView.text = brief
            }
            val key = logs?.toString() ?: ""
            if (lastLogsKey != key) {
                lastLogsKey = key
                renderLogs(logBox, logs)
            }
        }

        fun dismiss() {
            dialog.dismiss()
        }
    }

    fun openPreview(
        json: String,
        brief: String,
        logs: JSONArray?,
        onDismissed: () -> Unit,
    ): PreviewDialog {
        var dialog: Dialog? = null
        val card = modalCard()
        card.addView(header("数据预览", "最近一次上报的 JSON") { dialog?.dismiss() }, ui.lp(match, wrap, b = ui.dp(12f)))

        val scroll = MaxHeightScrollView(activity, (ui.screenHeightPx * 0.78f).toInt())
        val content = ui.vertical()

        // 最近一次上报的 JSON：默认折叠，展开后限制高度内部滚动
        val fold = ui.vertical().apply {
            background = ui.rounded(Palette.PANEL_BG, Palette.LINE, 1f, 10f)
        }
        val summary = ui.horizontal().apply {
            setPadding(ui.pick(12f, 14f, 14f), ui.pick(10f, 12f, 12f), ui.pick(12f, 14f, 14f), ui.pick(10f, 12f, 12f))
            isClickable = true
        }
        val arrow = ui.text("▸", 13f, Palette.MUTED).apply { layoutParams = ui.lp(wrap, wrap, r = ui.dp(8f)) }
        summary.addView(arrow)
        summary.addView(ui.text("最近一次上报的 JSON", 13f, Palette.LABEL))
        val briefView = ui.text("", 13f, Palette.MUTED).apply { layoutParams = ui.lp(wrap, wrap, l = ui.dp(6f)) }
        summary.addView(briefView)
        val foldBody = ui.vertical().apply {
            visibility = View.GONE
            setPadding(ui.pick(12f, 14f, 14f), 0, ui.pick(12f, 14f, 14f), ui.pick(12f, 14f, 14f))
        }
        val jsonText = ui.text("暂无上报数据", 12.5f, Palette.JSON_TEXT, mono = true).apply {
            background = ui.rounded(Palette.INPUT_BG, Palette.LINE, 1f, 10f)
            setPadding(ui.pick(12f, 14f, 14f), ui.pick(12f, 14f, 14f), ui.pick(12f, 14f, 14f), ui.pick(12f, 14f, 14f))
            setLineSpacing(0f, 1.3f)
        }
        // 用独立的 ScrollView 承载 JSON：高度限制为 38vh，超出部分在 JSON 区域内滚动。
        // 触摸时禁止外层弹窗 ScrollView 抢手势，否则外层会拦截拖动导致 JSON 无法上下滑动。
        val jsonScroll = MaxHeightScrollView(activity, (ui.screenHeightPx * 0.38f).toInt())
        jsonScroll.addView(jsonText, FrameLayout.LayoutParams(match, wrap))
        jsonScroll.isVerticalScrollBarEnabled = true
        jsonScroll.setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE ->
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                    v.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
        foldBody.addView(jsonScroll, ui.lp(match, wrap))
        fold.addView(summary, ui.lp(match, wrap))
        fold.addView(foldBody, ui.lp(match, wrap))
        var expanded = false
        summary.setOnClickListener {
            expanded = !expanded
            arrow.rotation = if (expanded) 90f else 0f
            foldBody.visibility = if (expanded) View.VISIBLE else View.GONE
        }
        content.addView(fold, ui.lp(match, wrap))

        val logBox = ui.vertical()
        content.addView(logBox, ui.lp(match, wrap, t = ui.dp(12f)))

        // 字段说明：静态内容，同样默认折叠
        val fieldFold = ui.vertical().apply {
            background = ui.rounded(Palette.PANEL_BG, Palette.LINE, 1f, 10f)
        }
        val fieldSummary = ui.horizontal().apply {
            setPadding(ui.pick(12f, 14f, 14f), ui.pick(10f, 12f, 12f), ui.pick(12f, 14f, 14f), ui.pick(10f, 12f, 12f))
            isClickable = true
        }
        val fieldArrow = ui.text("▸", 13f, Palette.MUTED).apply { layoutParams = ui.lp(wrap, wrap, r = ui.dp(8f)) }
        fieldSummary.addView(fieldArrow)
        fieldSummary.addView(ui.text("字段说明", 13f, Palette.LABEL))
        val fieldBody = ui.vertical().apply {
            visibility = View.GONE
            setPadding(ui.pick(12f, 14f, 14f), 0, ui.pick(12f, 14f, 14f), ui.pick(12f, 14f, 14f))
        }
        fieldFold.addView(fieldSummary, ui.lp(match, wrap))
        fieldFold.addView(fieldBody, ui.lp(match, wrap))
        var fieldExpanded = false
        fieldSummary.setOnClickListener {
            fieldExpanded = !fieldExpanded
            // 字段表共 20 行，首次展开时才构建，避免每次打开数据预览都创建大量 TextView
            if (fieldExpanded && fieldBody.childCount == 0) {
                fieldBody.addView(buildFieldTable())
                fieldBody.addView(
                    ui.text("没有数据或不适用的字段不会出现在 JSON 中。", 13f, Palette.BODY).apply {
                        layoutParams = ui.lp(match, wrap, t = ui.dp(10f))
                    }
                )
            }
            fieldArrow.rotation = if (fieldExpanded) 90f else 0f
            fieldBody.visibility = if (fieldExpanded) View.VISIBLE else View.GONE
        }
        content.addView(fieldFold, ui.lp(match, wrap, t = ui.dp(12f)))

        scroll.addView(content)
        card.addView(scroll, ui.lp(match, wrap))
        val d = showDialog(card)
        dialog = d
        d.setOnDismissListener { onDismissed() }
        val handle = PreviewDialog(d, briefView, jsonText, logBox)
        handle.update(json, brief, logs)
        return handle
    }

    private fun buildFieldTable(): LinearLayout {
        val table = ui.vertical()
        val fields = listOf(
            "utc" to "采样时间，Unix 秒",
            "soc" to "电量，%",
            "speed" to "车速，km/h",
            "power" to "功率，kW（正=放电，负=充电）",
            "voltage / current" to "高压电池电压 V / 电流 A（负=充电）",
            "hvac_setpoint" to "空调设定温度，°C",
            "batt_temp / ext_temp / cabin_temp" to "电池 / 车外 / 车内温度，°C",
            "capacity" to "电池额定容量，kWh",
            "odometer" to "总里程，km",
            "tire_pressure_fl/fr/rl/rr" to "四轮胎压，bar",
            "is_charging / is_parked" to "0/1 标志",
            "is_dcfc / kwh_charged" to "是否直流快充 0/1 / 本次充电量 kWh",
            "soh" to "电池健康度，%",
            "plate" to "车牌号",
            "aux_voltage" to "12V 蓄电池电压，V",
            "fuel_percent / fuel_range_km" to "混动：油量 % / 燃油续航 km",
            "fuel_total_l / engine_rpm" to "混动：累计油耗 L / 发动机转速 rpm",
            "ev_range_km" to "混动：纯电续航 km",
            "odometer_hev_km / odometer_ev_km" to "混动：燃油 / 纯电里程 km",
            "lat / lon / heading" to "GPS 坐标与航向（仅在开启开关时出现）",
        )
        val headRow = ui.horizontal()
        headRow.addView(ui.text("字段", 12.5f, Palette.MUTED).apply { layoutParams = ui.lp(0, wrap, weight = 1.35f) })
        headRow.addView(ui.text("含义 / 单位", 12.5f, Palette.MUTED).apply { layoutParams = ui.lp(0, wrap, weight = 1f) })
        table.addView(headRow)
        table.addView(ui.divider())
        fields.forEach { (name, desc) ->
            val row = ui.horizontal().apply {
                setPadding(0, ui.pick(6f, 8f, 8f), 0, ui.pick(6f, 8f, 8f))
            }
            row.addView(
                ui.text(name, 12.5f, Palette.CODE, mono = true).apply {
                    layoutParams = ui.lp(0, wrap, weight = 1.35f, r = ui.dp(6f))
                }
            )
            row.addView(ui.text(desc, 12.5f, Palette.BODY).apply { layoutParams = ui.lp(0, wrap, weight = 1f) })
            table.addView(row)
            table.addView(ui.divider())
        }
        return table
    }

    private fun renderLogs(box: LinearLayout, logs: JSONArray?) {
        box.removeAllViews()
        if (logs == null || logs.length() == 0) {
            val item = ui.horizontal().apply {
                background = ui.rounded(Palette.PANEL_BG, Palette.LINE, 1f, 8f)
                setPadding(ui.pick(10f, 12f, 12f), ui.pick(7f, 9f, 9f), ui.pick(10f, 12f, 12f), ui.pick(7f, 9f, 9f))
            }
            item.addView(ui.text("暂无发送记录", 12.5f, Palette.LABEL))
            box.addView(item, ui.lp(match, wrap))
            return
        }
        val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
        for (i in 0 until logs.length()) {
            val l = logs.optJSONObject(i) ?: continue
            val ok = l.optBoolean("ok", false)
            val code = l.optInt("code", 0)
            val latency = l.optLong("latencyMs", 0L)
            val codeText = if (ok) {
                "HTTP $code" + (if (latency > 0) " · ${latency}ms" else "")
            } else if (code > 0) {
                "HTTP $code"
            } else {
                "失败"
            }
            val ts = l.optLong("ts", 0L)
            val item = ui.horizontal().apply {
                background = ui.rounded(Palette.PANEL_BG, Palette.LINE, 1f, 8f)
                setPadding(ui.pick(10f, 12f, 12f), ui.pick(7f, 9f, 9f), ui.pick(10f, 12f, 12f), ui.pick(7f, 9f, 9f))
            }
            item.addView(
                ui.text(if (ts > 0) clock.format(Date(ts)) else "", 12.5f, Palette.LOG_IDX).apply {
                    layoutParams = ui.lp(wrap, wrap, r = ui.dp(8f))
                }
            )
            item.addView(
                ui.text(l.optString("msg", ""), 12.5f, Palette.LABEL).apply {
                    layoutParams = ui.lp(0, wrap, weight = 1f, r = ui.dp(8f))
                }
            )
            item.addView(ui.text(codeText, 12.5f, if (ok) Palette.OK else Palette.ERR, bold = true))
            box.addView(item, ui.lp(match, wrap, t = if (i > 0) ui.pick(6f, 8f, 8f) else 0))
        }
    }
}
