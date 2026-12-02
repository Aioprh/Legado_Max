package io.legado.app.ui.book.read.page.entities.column

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import io.legado.app.ui.book.read.page.ContentTextView
import io.legado.app.ui.book.read.page.entities.TextLine
import io.legado.app.ui.book.read.page.entities.TextLine.Companion.emptyTextLine
import io.legado.app.utils.dpToPx

/** 正文中的视频占位卡片，点击后交由内置视频播放器播放。 */
data class VideoColumn(
    override var start: Float,
    override var end: Float,
    val url: String,
    val title: String = "正文视频",
    val poster: String? = null
) : BaseColumn {
    override var textLine: TextLine = emptyTextLine

    private val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(35, 38, 43)
    }
    private val playPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 14f.dpToPx()
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    override fun draw(view: ContentTextView, canvas: Canvas) {
        val height = textLine.height.coerceAtLeast(1f)
        val rect = RectF(start, 0f, end, height)
        canvas.drawRoundRect(rect, 10f.dpToPx(), 10f.dpToPx(), backgroundPaint)
        val centerX = rect.centerX()
        val centerY = rect.centerY()
        val radius = 23f.dpToPx()
        canvas.drawCircle(centerX, centerY, radius, playPaint)
        playPaint.color = Color.rgb(35, 38, 43)
        val path = android.graphics.Path().apply {
            moveTo(centerX - 6f.dpToPx(), centerY - 10f.dpToPx())
            lineTo(centerX + 11f.dpToPx(), centerY)
            lineTo(centerX - 6f.dpToPx(), centerY + 10f.dpToPx())
            close()
        }
        canvas.drawPath(path, playPaint)
        playPaint.color = Color.WHITE
        textPaint.textAlign = Paint.Align.CENTER
        canvas.drawText(
            title.ifBlank { "正文视频" }.take(42),
            centerX,
            (rect.bottom - 12f.dpToPx()).coerceAtLeast(centerY + radius + textPaint.textSize),
            textPaint
        )
    }

    override fun isTouch(x: Float): Boolean = x >= start && x <= end
}
