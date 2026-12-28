package cn.xianyum.evreport.ui

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.ceil

/** 与设置页 HTML（webhook-settings.html）一致的暗色配色。 */
object Palette {
    const val BG = 0xFF0D1117.toInt()
    const val CARD = 0xFF161B22.toInt()
    const val CARD_2 = 0xFF1C232D.toInt()
    const val CARD_PRESSED = 0xFF232C38.toInt()
    const val LINE = 0xFF2A3441.toInt()
    const val TEXT = 0xFFE6EDF3.toInt()
    const val MUTED = 0xFF8B98A8.toInt()
    const val ACCENT = 0xFF3B82F6.toInt()
    const val ACCENT_2 = 0xFF2563EB.toInt()
    const val OK = 0xFF34D399.toInt()
    const val WARN = 0xFFFBBF24.toInt()
    const val ERR = 0xFFF87171.toInt()
    const val IDLE = 0xFF6B7280.toInt()
    const val INPUT_BG = 0xFF0F141B.toInt()
    const val PANEL_BG = 0xFF121821.toInt()
    const val TOAST_BG = 0xFF1F2937.toInt()
    const val SWITCH_TRACK = 0xFF2C3744.toInt()
    const val SWITCH_KNOB = 0xFFCFD8E3.toInt()
    const val WHITE = 0xFFFFFFFF.toInt()
    const val LABEL = 0xFFC3CCD7.toInt()
    const val BODY = 0xFFB6C2D0.toInt()
    const val JSON_TEXT = 0xFFC9D6E5.toInt()
    const val CODE = 0xFFCFE0FF.toInt()
    const val LOG_IDX = 0xFF7D8B9C.toInt()
    const val STARTUP_LOG = 0xFF9FB0C3.toInt()
    const val CONTACT_ID = 0xFFA7F3D0.toInt()
    const val TOAST_OK_LINE = 0xFF1F6B4A.toInt()
    const val TOAST_ERR_LINE = 0xFF7F2D2D.toInt()
}

/**
 * 尺寸与视图工厂：按设置页 HTML 的三档断点（<1200dp / ≥1200dp / ≥1800dp）统一放大字号与间距，
 * 对应 15.6 寸与更高分辨率车机屏；所有视图用代码创建，避免额外 inflate 与第三方依赖。
 */
class Ui(val activity: Activity) {

    private val res = activity.resources
    private val dm = res.displayMetrics
    val density = dm.density
    val screenWidthPx = dm.widthPixels
    val screenHeightPx = dm.heightPixels
    val widthDp = res.configuration.screenWidthDp

    /** 0 = 基础档，1 = 15.6 寸车机（≥1200dp），2 = 高分辨率车机（≥1800dp）。 */
    val tier = when {
        widthDp >= 1800 -> 2
        widthDp >= 1200 -> 1
        else -> 0
    }
    val scale = when (tier) {
        2 -> 1.27f
        1 -> 1.13f
        else -> 1f
    }

    fun dp(v: Float): Int = (v * density + 0.5f).toInt()

    /** 按屏幕宽度档位取 dp 像素值（对应 CSS 的 base / 1200px / 1800px 三档）。 */
    fun pick(base: Float, md: Float, xl: Float): Int = dp(
        when (tier) {
            2 -> xl
            1 -> md
            else -> base
        }
    )

    fun sp(v: Float): Float = v * scale

    fun text(
        text: String = "",
        sizeSp: Float,
        color: Int = Palette.TEXT,
        bold: Boolean = false,
        mono: Boolean = false,
    ): TextView = TextView(activity).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp(sizeSp))
        setTextColor(color)
        typeface = when {
            mono -> Typeface.MONOSPACE
            bold -> Typeface.DEFAULT_BOLD
            else -> Typeface.DEFAULT
        }
        includeFontPadding = false
    }

    fun vertical(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
    }

    fun horizontal(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    fun lp(
        w: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        h: Int = ViewGroup.LayoutParams.WRAP_CONTENT,
        weight: Float = 0f,
        l: Int = 0,
        t: Int = 0,
        r: Int = 0,
        b: Int = 0,
    ): LinearLayout.LayoutParams = LinearLayout.LayoutParams(w, h).apply {
        this.weight = weight
        setMargins(l, t, r, b)
    }

    fun rounded(
        fill: Int,
        stroke: Int? = null,
        strokeDp: Float = 1f,
        radiusDp: Float = 10f,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(fill)
        cornerRadius = dp(radiusDp).toFloat()
        if (stroke != null) setStroke(dp(strokeDp).coerceAtLeast(1), stroke)
    }

    fun dot(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    /** 卡片：填充 + 1dp 描边 + 圆角，内边距按档位放大。 */
    fun card(): LinearLayout = vertical().apply {
        background = rounded(Palette.CARD, Palette.LINE, 1f, when (tier) {
            0 -> 14f
            else -> 16f
        })
        setPadding(
            pick(16f, 22f, 26f),
            pick(16f, 20f, 24f),
            pick(16f, 22f, 26f),
            pick(14f, 18f, 22f),
        )
    }

    fun button(
        text: String,
        primary: Boolean = false,
        ghost: Boolean = false,
        compact: Boolean = false,
        onClick: () -> Unit,
    ): TextView {
        val normalFill = when {
            primary -> Palette.ACCENT_2
            ghost -> android.graphics.Color.TRANSPARENT
            else -> Palette.CARD_2
        }
        val pressedFill = if (primary) Palette.ACCENT else Palette.CARD_PRESSED
        val stroke = if (primary) Palette.ACCENT_2 else Palette.LINE
        val states = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), rounded(pressedFill, stroke, 1f, 10f))
            addState(intArrayOf(), rounded(normalFill, stroke, 1f, 10f))
        }
        val hPad = if (compact) pick(10f, 12f, 14f) else pick(14f, 18f, 22f)
        val vPad = if (compact) pick(8f, 10f, 11f) else pick(10f, 12f, 14f)
        return text(text, if (compact) 13f else 14f, if (primary) Palette.WHITE else Palette.TEXT, bold = true).apply {
            gravity = Gravity.CENTER
            background = states
            setPadding(hPad, vPad, hPad, vPad)
            minimumHeight = if (compact) pick(36f, 40f, 46f) else pick(40f, 48f, 54f)
            minimumWidth = 0
            isClickable = true
            isFocusable = true
            setLines(1)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            val maxSp = ceil(sp(if (compact) 13f else 14f)).toInt()
            setAutoSizeTextTypeUniformWithConfiguration(9, maxSp, 1, TypedValue.COMPLEX_UNIT_SP)
            setOnClickListener { onClick() }
        }
    }

    class InputField(
        val edit: EditText,
        private val normalBg: StateListDrawable,
        private val invalidBg: StateListDrawable,
    ) {
        fun setInvalid(invalid: Boolean) {
            edit.background = if (invalid) invalidBg else normalBg
        }
    }

    fun input(hint: String, inputType: Int, mono: Boolean = false): InputField {
        val edit = EditText(activity).apply {
            this.hint = hint
            this.inputType = inputType
            setTextColor(Palette.TEXT)
            setHintTextColor(Palette.MUTED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sp(15f))
            setPadding(pick(12f, 14f, 16f), pick(11f, 13f, 14f), pick(12f, 14f, 16f), pick(11f, 13f, 14f))
            isSingleLine = true
            includeFontPadding = false
            if (mono) typeface = Typeface.MONOSPACE
        }
        val normal = inputStates(Palette.LINE, Palette.ACCENT)
        val invalid = inputStates(Palette.ERR, Palette.ERR)
        edit.background = normal
        return InputField(edit, normal, invalid)
    }

    private fun inputStates(stroke: Int, focusStroke: Int): StateListDrawable = StateListDrawable().apply {
        addState(intArrayOf(android.R.attr.state_focused), rounded(Palette.INPUT_BG, focusStroke, 1f, 10f))
        addState(intArrayOf(), rounded(Palette.INPUT_BG, stroke, 1f, 10f))
    }

    fun divider(): View = View(activity).apply {
        setBackgroundColor(Palette.LINE)
        layoutParams = lp(ViewGroup.LayoutParams.MATCH_PARENT, dp(1f).coerceAtLeast(1))
    }

    /** 开关行：左侧标题+说明，右侧自绘开关，底部细分隔线。返回行容器与开关。 */
    fun switchRow(title: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit): Pair<LinearLayout, ToggleSwitch> {
        val row = horizontal().apply {
            setPadding(0, pick(10f, 12f, 14f), 0, pick(10f, 12f, 14f))
        }
        val texts = vertical().apply { layoutParams = lp(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight = 1f) }
        texts.addView(text(title, 14f, Palette.TEXT))
        texts.addView(text(desc, 12f, Palette.MUTED).apply { layoutParams = lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, t = dp(1f)) })
        val sw = ToggleSwitch(activity, this, checked).apply {
            layoutParams = lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, l = pick(12f, 12f, 14f))
            onCheckedChange = onChange
        }
        row.addView(texts)
        row.addView(sw)
        return row to sw
    }
}
