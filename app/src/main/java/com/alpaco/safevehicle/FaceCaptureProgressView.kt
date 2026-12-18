package com.alpaco.safevehicle

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.min

/**
 *  얼굴이 가이드 안에 정렬되고 안정적으로 유지되는 정도를 원형 진행 링으로 표시
 **/
class FaceCaptureProgressView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val strokeWidth = 7f * resources.displayMetrics.density
    private val ringBounds = RectF()
    private var progress = 0f
    private var animator: ValueAnimator? = null

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xE6FFFFFF.toInt()
        style = Paint.Style.STROKE

        strokeWidth = this@FaceCaptureProgressView.strokeWidth
        strokeCap = Paint.Cap.ROUND
    }

    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF16A6A1.toInt()
        style = Paint.Style.STROKE

        strokeWidth = this@FaceCaptureProgressView.strokeWidth
        strokeCap = Paint.Cap.ROUND
    }

    /** 새 진행률을 부드럽게 반영해 링의 채워진 정도를 갱신 */
    fun setProgress(value: Float) {
        val target = value.coerceIn(0f, 1f)

        if (kotlin.math.abs(target - progress) < 0.015f) {
            return
        }

        animator?.cancel()

        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration        = 180L
            interpolator    = DecelerateInterpolator()

            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /** 흰색 전체 트랙 위에 청록색 진행 호를 그려 얼굴 준비 정도를 표시 */
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val inset       = strokeWidth / 2f + 1f
        val diameter    = min(width, height).toFloat()
        val left        = (width - diameter) / 2f + inset
        val top         = (height - diameter) / 2f + inset
        val right       = (width + diameter) / 2f - inset
        val bottom      = (height + diameter) / 2f - inset

        ringBounds.set(left, top, right, bottom)

        canvas.drawArc(ringBounds, 0f, 360f, false, trackPaint)

        if (progress > 0f) {
            canvas.drawArc(ringBounds, -90f, progress * 360f, false, progressPaint)
        }
    }

    /** 화면에서 제거될 때 진행 애니메이션 자원을 정리 */
    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null

        super.onDetachedFromWindow()
    }
}
