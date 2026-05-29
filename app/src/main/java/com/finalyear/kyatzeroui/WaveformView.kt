package com.finalyear.kyatzeroui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import kotlin.math.sin
import kotlin.random.Random

class WaveformView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val barCount = 8
    private val barHeights = FloatArray(barCount) { 0.35f }
    private val paintActive = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.accent_gold)
        style = Paint.Style.FILL
    }
    private val paintIdle = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.waveform_inactive)
        style = Paint.Style.FILL
    }
    private val rect = RectF()

    var animating = false
        set(value) {
            field = value
            if (!value) {
                for (i in barHeights.indices) barHeights[i] = 0.35f
            }
            invalidate()
        }

    private var phase = 0f

    fun tick() {
        if (!animating) return
        phase += 0.35f
        for (i in barHeights.indices) {
            val wave = (sin(phase + i * 0.9f) + 1f) / 2f
            val jitter = Random.nextFloat() * 0.15f
            barHeights[i] = 0.25f + wave * 0.65f + jitter
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val gap = width * 0.03f
        val barWidth = (width - gap * (barCount + 1)) / barCount
        val maxBarHeight = height * 0.9f

        for (i in 0 until barCount) {
            val left = gap + i * (barWidth + gap)
            val barHeight = maxBarHeight * barHeights[i].coerceIn(0.2f, 1f)
            val top = height - barHeight
            rect.set(left, top, left + barWidth, height.toFloat())
            canvas.drawRoundRect(rect, barWidth / 2f, barWidth / 2f, if (animating) paintActive else paintIdle)
        }
    }
}
