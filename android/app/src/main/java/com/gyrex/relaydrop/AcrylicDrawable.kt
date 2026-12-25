package com.gyrex.relaydrop

import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable

/**
 * Translucent acrylic-style glass drawable with vertical tint gradient,
 * deterministic tiled micro-noise grain, and crisp frosted rim stroke.
 */
class AcrylicDrawable(
    private val topColor: Int,
    private val bottomColor: Int,
    private val borderColor: Int,
    private val cornerRadiusPx: Float,
    private val strokeWidthPx: Float,
    private val isDark: Boolean,
    private val splitHighlightActive: Boolean = false,
    private val splitVertical: Boolean = false,
    private val splitIsLocal: Boolean = false,
    private val splitActiveColor: Int = 0
) : Drawable() {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val noisePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        shader = BitmapShader(
            noiseBitmap(isDark),
            Shader.TileMode.REPEAT,
            Shader.TileMode.REPEAT
        )
        alpha = if (isDark) 13 else 11
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx
        color = borderColor
    }
    private val splitFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val splitDividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeWidthPx.coerceAtLeast(1.5f)
    }

    private val rectF = RectF()
    private val borderRectF = RectF()
    private val clipPath = Path()

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        rectF.set(bounds)
        val halfStroke = strokeWidthPx * 0.5f
        borderRectF.set(
            bounds.left + halfStroke,
            bounds.top + halfStroke,
            bounds.right - halfStroke,
            bounds.bottom - halfStroke
        )

        bgPaint.shader = LinearGradient(
            0f,
            bounds.top.toFloat(),
            0f,
            bounds.bottom.toFloat(),
            topColor,
            bottomColor,
            Shader.TileMode.CLAMP
        )

        clipPath.reset()
        clipPath.addRoundRect(rectF, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW)
    }

    override fun draw(canvas: Canvas) {
        if (bounds.isEmpty) return

        canvas.drawRoundRect(rectF, cornerRadiusPx, cornerRadiusPx, bgPaint)

        canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawRect(rectF, noisePaint)
        if (splitHighlightActive && splitActiveColor != 0) {
            splitFillPaint.color = (splitActiveColor and 0x00FFFFFF) or (0x38 shl 24)
            splitDividerPaint.color = (splitActiveColor and 0x00FFFFFF) or (0x99 shl 24)
            if (splitVertical) {
                val midY = rectF.centerY()
                if (splitIsLocal) {
                    canvas.drawRect(rectF.left, midY, rectF.right, rectF.bottom, splitFillPaint)
                } else {
                    canvas.drawRect(rectF.left, rectF.top, rectF.right, midY, splitFillPaint)
                }
                canvas.drawLine(rectF.left, midY, rectF.right, midY, splitDividerPaint)
            } else {
                val midX = rectF.centerX()
                if (splitIsLocal) {
                    canvas.drawRect(rectF.left, rectF.top, midX, rectF.bottom, splitFillPaint)
                } else {
                    canvas.drawRect(midX, rectF.top, rectF.right, rectF.bottom, splitFillPaint)
                }
                canvas.drawLine(midX, rectF.top, midX, rectF.bottom, splitDividerPaint)
            }
        }
        canvas.restore()

        val borderRadius = (cornerRadiusPx - strokeWidthPx * 0.5f).coerceAtLeast(0f)
        canvas.drawRoundRect(borderRectF, borderRadius, borderRadius, borderPaint)
    }

    override fun setAlpha(alpha: Int) {
        bgPaint.alpha = alpha
        borderPaint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        bgPaint.colorFilter = colorFilter
        borderPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

    companion object {
        private const val NOISE_SIZE = 32

        @Volatile
        private var lightNoise: Bitmap? = null

        @Volatile
        private var darkNoise: Bitmap? = null

        private fun noiseBitmap(isDark: Boolean): Bitmap {
            val cached = if (isDark) darkNoise else lightNoise
            if (cached != null && !cached.isRecycled) return cached
            synchronized(this) {
                val rechecked = if (isDark) darkNoise else lightNoise
                if (rechecked != null && !rechecked.isRecycled) return rechecked
                val bmp = generateNoiseBitmap(isDark)
                if (isDark) darkNoise = bmp else lightNoise = bmp
                return bmp
            }
        }

        private fun generateNoiseBitmap(isDark: Boolean): Bitmap {
            val pixels = IntArray(NOISE_SIZE * NOISE_SIZE)
            var state = if (isDark) 0x5E2D7A91 else 0x3A8C1F47
            for (i in pixels.indices) {
                state = state * 1664525 + 1013904223
                val alpha = (state ushr 24) and 0xFF
                pixels[i] = if (isDark) {
                    Color.argb(alpha, 255, 255, 255)
                } else {
                    Color.argb(alpha, 18, 28, 45)
                }
            }
            return Bitmap.createBitmap(pixels, NOISE_SIZE, NOISE_SIZE, Bitmap.Config.ARGB_8888)
        }
    }
}
