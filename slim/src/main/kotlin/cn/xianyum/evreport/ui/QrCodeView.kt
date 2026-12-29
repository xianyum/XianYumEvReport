package cn.xianyum.evreport.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import io.nayuki.qrcodegen.QrCode

/** 极简二维码 View：直接用 Canvas 绘制模块，不创建 Bitmap，避免额外内存占用。 */
class QrCodeView(context: Context) : View(context) {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val fgPaint = Paint().apply { color = Color.BLACK }
    private val bgRect = RectF()
    private var qr: QrCode? = null

    /** 传入 null 或空串时清空二维码（如会话过期）。 */
    fun setText(text: String?) {
        qr = if (text.isNullOrEmpty()) {
            null
        } else {
            runCatching { QrCode.encodeText(text, QrCode.Ecc.MEDIUM) }.getOrNull()
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val radius = minOf(w, h) * 0.06f
        bgRect.set(0f, 0f, w, h)
        canvas.drawRoundRect(bgRect, radius, radius, bgPaint)
        val code = qr ?: return
        val side = minOf(w, h)
        val originX = (w - side) / 2f
        val originY = (h - side) / 2f
        val cell = side / (code.size + QUIET_ZONE * 2)
        for (y in 0 until code.size) {
            for (x in 0 until code.size) {
                if (!code.getModule(x, y)) continue
                val left = originX + (x + QUIET_ZONE) * cell
                val top = originY + (y + QUIET_ZONE) * cell
                // 少量重叠避免相邻模块间出现抗锯齿缝隙
                canvas.drawRect(left, top, left + cell + 0.5f, top + cell + 0.5f, fgPaint)
            }
        }
    }

    companion object {
        private const val QUIET_ZONE = 4
    }
}
