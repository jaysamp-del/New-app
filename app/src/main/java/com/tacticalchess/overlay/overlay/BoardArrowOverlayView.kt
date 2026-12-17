package com.tacticalchess.overlay.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import com.tacticalchess.overlay.engine.MoveCandidate
import com.tacticalchess.overlay.vision.BoardCalibration

/**
 * Touch-passthrough overlay that draws color-coded outer-rim square frames
 * and rank tags strictly within the outer 15% margin of each square so
 * MediaProjection vision always sees an unobstructed inner 60% of every square.
 */
class BoardArrowOverlayView(context: Context) : View(context) {

    private var calibration: BoardCalibration = BoardCalibration()
    private var candidates: List<MoveCandidate> = emptyList()
    private var arrowMode: Int = 3

    private val toRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }
    private val fromRimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        pathEffect = DashPathEffect(floatArrayOf(12f, 8f), 0f)
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(230, 15, 23, 42)
        style = Paint.Style.FILL
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    fun updateState(cal: BoardCalibration, moves: List<MoveCandidate>, mode: Int) {
        post {
            calibration = cal
            candidates = moves
            arrowMode = mode
            invalidate()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (arrowMode == 0 || candidates.isEmpty()) return

        val rect = calibration.toPixelRect(width, height)
        val sqW = rect.width() / 8f
        val sqH = rect.height() / 8f
        if (sqW < 8f || sqH < 8f) return

        val toDraw = candidates.take(arrowMode).reversed()
        for (cand in toDraw) {
            val color = when (cand.rank) {
                1 -> Color.argb(235, 16, 185, 129) // Emerald #1 Best
                2 -> Color.argb(200, 56, 189, 248) // Sky Blue #2 Alt
                else -> Color.argb(180, 245, 158, 11) // Amber #3 Alt
            }
            val stroke = when (cand.rank) {
                1 -> (sqW * 0.065f).coerceAtLeast(3.5f)
                2 -> (sqW * 0.055f).coerceAtLeast(3f)
                else -> (sqW * 0.045f).coerceAtLeast(2.5f)
            }
            val inset = stroke * 0.55f

            // Source square: dashed outer rim
            val fromRect = squareRect(cand.fromSq, rect.left, rect.top, sqW, sqH, inset)
            fromRimPaint.color = color
            fromRimPaint.strokeWidth = stroke * 0.85f
            canvas.drawRoundRect(fromRect, 6f, 6f, fromRimPaint)

            // Destination square: solid outer rim
            val toRect = squareRect(cand.toSq, rect.left, rect.top, sqW, sqH, inset)
            toRimPaint.color = color
            toRimPaint.strokeWidth = stroke
            canvas.drawRoundRect(toRect, 6f, 6f, toRimPaint)

            // Compact rank tag strictly inside the outer top 15% of the destination square
            val rawTo = squareRect(cand.toSq, rect.left, rect.top, sqW, sqH, 0f)
            val tagW = sqW * 0.28f
            val tagH = sqH * 0.145f
            val tagRect = RectF(
                rawTo.left + 2f,
                rawTo.top + 2f,
                rawTo.left + 2f + tagW,
                rawTo.top + 2f + tagH
            )
            canvas.drawRoundRect(tagRect, 4f, 4f, badgeBgPaint)
            badgeTextPaint.color = color
            badgeTextPaint.textSize = (sqH * 0.125f).coerceAtLeast(10f)
            val baseline = tagRect.centerY() - (badgeTextPaint.descent() + badgeTextPaint.ascent()) / 2f
            canvas.drawText("#${cand.rank}", tagRect.centerX(), baseline, badgeTextPaint)
        }
    }

    private fun squareRect(sq: Int, left: Float, top: Float, sqW: Float, sqH: Float, inset: Float): RectF {
        val rank = sq / 8
        val file = sq % 8
        val screenRow = if (calibration.playerIsWhite) rank else 7 - rank
        val screenCol = if (calibration.playerIsWhite) file else 7 - file
        val l = left + screenCol * sqW + inset
        val t = top + screenRow * sqH + inset
        return RectF(l, t, l + sqW - inset * 2f, t + sqH - inset * 2f)
    }
}
