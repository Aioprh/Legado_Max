package io.legado.app.ui.widget.image

import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatImageView
import io.legado.app.utils.dpToPx
import kotlin.math.roundToInt

/**
 * 段评图片控件。
 *
 * 段评里的配图有两种排布：
 * - [Mode.SINGLE]：单图按原图宽高比自适应高度（例如 16:9 的剧照就是 16:9），
 *   只受 [maxHeight] 约束，不会再被压成固定高度的横条把画面裁掉；
 * - [Mode.GRID]：2~3 张并排时固定为正方形，保证网格整齐不参差。
 *
 * 宽高比由调用方在图片加载完成后通过 [setAspectRatio] 传入（见 ParagraphCommentAdapter），
 * 未拿到真实比例前使用 4:3 占位，避免首帧高度跳变过大。
 */
class CommentImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : AppCompatImageView(context, attrs) {

    enum class Mode { SINGLE, GRID }

    var mode: Mode = Mode.SINGLE
        set(value) {
            if (field != value) {
                field = value
                requestLayout()
            }
        }

    /** 图片宽高比（宽 / 高），0 表示未知，按默认值处理 */
    private var aspectRatio = DEFAULT_ASPECT_RATIO

    /** 单图最大高度（px），0 表示不限制 */
    private var maxHeightPx = 0

    private val clipPath = Path()
    private val cornerRadius = CORNER_RADIUS_DP.dpToPx().toFloat()

    init {
        scaleType = ScaleType.CENTER_CROP
    }

    fun setAspectRatio(ratio: Float) {
        val safe = if (ratio.isFinite() && ratio > 0f) {
            ratio.coerceIn(MIN_ASPECT_RATIO, MAX_ASPECT_RATIO)
        } else {
            DEFAULT_ASPECT_RATIO
        }
        if (safe != aspectRatio) {
            aspectRatio = safe
            requestLayout()
        }
    }

    fun resetAspectRatio() {
        setAspectRatio(DEFAULT_ASPECT_RATIO)
    }

    /** 单图最大高度，单位 dp */
    fun setMaxHeightDp(dp: Int) {
        val px = dp.dpToPx()
        if (maxHeightPx != px) {
            maxHeightPx = px
            requestLayout()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val availableWidth = MeasureSpec.getSize(widthMeasureSpec)
        if (availableWidth <= 0) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
            return
        }
        if (mode == Mode.GRID) {
            // 网格模式：正方形
            setMeasuredDimension(availableWidth, availableWidth)
            return
        }
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        var width = availableWidth
        var height = (width / aspectRatio).roundToInt()
        if (maxHeightPx > 0 && height > maxHeightPx) {
            height = maxHeightPx
            // 父级已锁定宽度时只能压缩高度（centerCrop 处理轻微裁切），否则等比缩小
            if (widthMode != MeasureSpec.EXACTLY) {
                width = (height * aspectRatio).roundToInt()
            }
        }
        setMeasuredDimension(width, height)
    }

    override fun onDraw(canvas: Canvas) {
        if (cornerRadius > 0f && width > 0 && height > 0) {
            clipPath.reset()
            clipPath.addRoundRect(
                0f, 0f, width.toFloat(), height.toFloat(),
                cornerRadius, cornerRadius, Path.Direction.CW
            )
            canvas.clipPath(clipPath)
        }
        super.onDraw(canvas)
    }

    companion object {
        private const val CORNER_RADIUS_DP = 8
        private const val DEFAULT_ASPECT_RATIO = 4f / 3f
        private const val MIN_ASPECT_RATIO = 0.5f
        private const val MAX_ASPECT_RATIO = 3f
    }
}
