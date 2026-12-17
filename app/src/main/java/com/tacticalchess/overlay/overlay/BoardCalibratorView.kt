package com.tacticalchess.overlay.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View
import com.tacticalchess.overlay.vision.BoardCalibration
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

@SuppressLint("ViewConstructor")
class BoardCalibratorView(
    context: Context,
    initial: BoardCalibration,
    private val onConfirmed: (BoardCalibration) -> Unit,
    private val onCancelled: () -> Unit
) : View(context) {

    private var leftNorm = initial.leftNorm
    private var topNorm = initial.topNorm
    private var rightNorm = initial.rightNorm
    private var bottomNorm = initial.bottomNorm
    private val playerIsWhite = initial.playerIsWhite

    private var activeDrag = 0
    private var lastX = 0f
    private var lastY = 0f

    private val dimPaint = Paint().apply { color = Color.argb(120, 0, 0, 0) }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(16, 185, 129)
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(180, 52, 211, 153)
        style = Paint.Style.STROKE
        strokeWidth = 2f
    }
    private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(16, 185, 129)
        style = Paint.Style.FILL
    }
    private val handleStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val btnConfirmPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(16, 185, 129)
    }
    private val btnCancelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(51, 65, 85)
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        textSize = 42f
    }
    private val bannerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 15, 23, 42)
    }

    private var confirmRect = RectF()
    private var cancelRect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val l = leftNorm * w
        val t = topNorm * h
        val r = rightNorm * w
        val b = bottomNorm * h

        canvas.drawRect(0f, 0f, w, t, dimPaint)
        canvas.drawRect(0f, b, w, h, dimPaint)
        canvas.drawRect(0f, t, l, b, dimPaint)
        canvas.drawRect(r, t, w, b, dimPaint)

        val sqW = (r - l) / 8f
        val sqH = (b - t) / 8f
        for (i in 1..7) {
            canvas.drawLine(l + i * sqW, t, l + i * sqW, b, gridPaint)
            canvas.drawLine(l, t + i * sqH, r, t + i * sqH, gridPaint)
        }
        canvas.drawRect(l, t, r, b, borderPaint)

        val radius = 34f
        canvas.drawCircle(l, t, radius, handlePaint)
        canvas.drawCircle(l, t, radius, handleStroke)
        canvas.drawCircle(r, b, radius, handlePaint)
        canvas.drawCircle(r, b, radius, handleStroke)

        canvas.drawRoundRect(36f, 120f, w - 36f, 250f, 24f, 24f, bannerPaint)
        textPaint.textSize = 38f
        canvas.drawText("Align 8x8 Grid to Chess.com Board", w / 2f, 178f, textPaint)
        textPaint.textSize = 30f
        canvas.drawText("Drag green corners or slide center, then tap Lock", w / 2f, 224f, textPaint)

        val btnY = h - 220f
        cancelRect = RectF(48f, btnY, w * 0.44f, btnY + 120f)
        confirmRect = RectF(w * 0.48f, btnY, w - 48f, btnY + 120f)

        canvas.drawRoundRect(cancelRect, 24f, 24f, btnCancelPaint)
        canvas.drawRoundRect(confirmRect, 24f, 24f, btnConfirmPaint)

        textPaint.textSize = 38f
        canvas.drawText("Cancel", cancelRect.centerX(), cancelRect.centerY() + 14f, textPaint)
        canvas.drawText("Lock Board Grid", confirmRect.centerX(), confirmRect.centerY() + 14f, textPaint)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val w = width.toFloat().coerceAtLeast(1f)
        val h = height.toFloat().coerceAtLeast(1f)
        val l = leftNorm * w
        val t = topNorm * h
        val r = rightNorm * w
        val b = bottomNorm * h

        when (event.action) {
            MotionEvent.ACTION_DOWN -> {
                val x = event.x
                val y = event.y
                if (confirmRect.contains(x, y)) {
                    onConfirmed(BoardCalibration(leftNorm, topNorm, rightNorm, bottomNorm, playerIsWhite))
                    return true
                }
                if (cancelRect.contains(x, y)) {
                    onCancelled()
                    return true
                }
                val hit = 90f
                activeDrag = when {
                    hypot(x - l, y - t) <= hit -> 1
                    hypot(x - r, y - b) <= hit -> 2
                    x in l..r && y in t..b -> 3
                    else -> 0
                }
                lastX = x
                lastY = y
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (event.x - lastX) / w
                val dy = (event.y - lastY) / h
                lastX = event.x
                lastY = event.y

                when (activeDrag) {
                    1 -> {
                        leftNorm = (leftNorm + dx).coerceIn(0f, rightNorm - 0.25f)
                        topNorm = (topNorm + dy).coerceIn(0.04f, bottomNorm - 0.15f)
                    }
                    2 -> {
                        rightNorm = (rightNorm + dx).coerceIn(leftNorm + 0.25f, 1f)
                        bottomNorm = (bottomNorm + dy).coerceIn(topNorm + 0.15f, 0.94f)
                    }
                    3 -> {
                        val bw = rightNorm - leftNorm
                        val bh = bottomNorm - topNorm
                        val nl = (leftNorm + dx).coerceIn(0f, 1f - bw)
                        val nt = (topNorm + dy).coerceIn(0.04f, 0.94f - bh)
                        leftNorm = nl
                        rightNorm = nl + bw
                        topNorm = nt
                        bottomNorm = nt + bh
                    }
                }
                if (activeDrag == 1 || activeDrag == 2) {
                    val pxW = (rightNorm - leftNorm) * w
                    val targetH = pxW / h
                    bottomNorm = min(0.95f, max(topNorm + 0.15f, topNorm + targetH))
                }
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                activeDrag = 0
                return true
            }
        }
        return super.onTouchEvent(event)
    }
}
