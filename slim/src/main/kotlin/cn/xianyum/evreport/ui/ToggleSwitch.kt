package cn.xianyum.evreport.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/**
 * 自绘开关：与设置页 HTML 的胶囊开关样式一致，纯 Canvas 绘制，无动画与额外层级，开销极小。
 */
class ToggleSwitch(context: Context, private val ui: Ui, checked: Boolean = false) : View(context) {

    var checked: Boolean = checked
        set(value) {
            if (field == value) return
            field = value
            invalidate()
        }

    var onCheckedChange: ((Boolean) -> Unit)? = null

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val knobPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val trackW = ui.pick(46f, 54f, 60f).toFloat()
    private val trackH = ui.pick(26f, 30f, 34f).toFloat()
    private val inset = ui.dp(3f).toFloat()
    private val knobR = (trackH - inset * 2f) / 2f

    init {
        isClickable = true
        isFocusable = true
        setOnClickListener {
            this.checked = !this.checked
            onCheckedChange?.invoke(this.checked)
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // 视觉尺寸按档位放大，触控高度至少 48dp，轨道在其中垂直居中
        val touchH = maxOf(trackH.toInt(), ui.dp(48f))
        setMeasuredDimension(trackW.toInt(), touchH)
    }

    override fun onDraw(canvas: Canvas) {
        val top = (height - trackH) / 2f
        val radius = trackH / 2f
        trackPaint.color = if (checked) Palette.ACCENT_2 else Palette.SWITCH_TRACK
        canvas.drawRoundRect(0f, top, trackW, top + trackH, radius, radius, trackPaint)
        knobPaint.color = if (checked) Palette.WHITE else Palette.SWITCH_KNOB
        val cx = if (checked) trackW - inset - knobR else inset + knobR
        canvas.drawCircle(cx, top + trackH / 2f, knobR, knobPaint)
    }
}
