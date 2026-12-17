package com.tacticalchess.overlay.overlay

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import com.tacticalchess.overlay.engine.MoveCandidate
import com.tacticalchess.overlay.vision.BoardCalibration
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

class BoardArrowOverlayView(context: Context) : View(context) {

    private var calibration: BoardCalibration = BoardCalibration()
    private var candidates: List<MoveCandidate> = emptyList()
    private var arrowMode: Int = 3

    private val shaftPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val headPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(220, 15, 23, 42)
        style = Paint.Style.FILL
    }
    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    fun updateState(cal: BoardCalibration, moves: List<MoveCandidate>, mode: Int) {
        calibration = cal
        candidates = moves
        arrowMode = mode
        postInvalidate()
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
            val (fx, fy) = squareCenter(cand.fromSq, rect.left, rect.top, sqW, sqH)
            val (tx, ty) = squareCenter(cand.toSq, rect.left, rect.top, sqW, sqH)

            val color = when (cand.rank) {
                1 -> Color.argb(215, 16, 185, 129)
                2 -> Color.argb(175, 56, 189, 248)
                else -> Color.argb(150, 245, 158, 11)
            }
            val stroke = when (cand.rank) {
                1 -> sqW * 0.16f
                2 -> sqW * 0.11f
                else -> sqW * 0.085f
            }

            drawArrow(canvas, fx, fy, tx, ty, color, stroke, sqW * 0.34f)

            if (cand.rank <= 2) {
                val label = "${cand.effectivenessPct.toInt()}%"
                badgeTextPaint.textSize = sqW * 0.24f
                val bx = tx
                val by = ty - sqH * 0.22f
                val padX = sqW * 0.24f
                val padY = sqH * 0.15f
                canvas.drawRoundRect(
                    bx - padX,
                    by - padY,
                    bx + padX,
                    by + padY,
                    12f,
                    12f,
                    badgeBgPaint
                )
                val baseline = by - (badgeTextPaint.descent() + badgeTextPaint.ascent()) / 2f
                canvas.drawText(label, bx, baseline, badgeTextPaint)
            }
        }
    }

    private fun squareCenter(sq: Int, left: Float, top: Float, sqW: Float, sqH: Float): Pair<Float, Float> {
        val rank = sq / 8
        val file = sq % 8
        val screenRow = if (calibration.playerIsWhite) rank else 7 - rank
        val screenCol = if (calibration.playerIsWhite) file else 7 - file
        return (left + (screenCol + 0.5f) * sqW) to (top + (screenRow + 0.5f) * sqH)
    }

    private fun drawArrow(
        canvas: Canvas,
        fx: Float,
        fy: Float,
        tx: Float,
        ty: Float,
        color: Int,
        strokeWidth: Float,
        headLen: Float
    ) {
        val angle = atan2((ty - fy).toDouble(), (tx - fx).toDouble())
        val endX = tx - (headLen * 0.65f * cos(angle)).toFloat()
        val endY = ty - (headLen * 0.65f * sin(angle)).toFloat()

        shaftPaint.color = color
        shaftPaint.strokeWidth = strokeWidth
        canvas.drawLine(fx, fy, endX, endY, shaftPaint)

        headPaint.color = color
        val path = Path().apply {
            moveTo(tx, ty)
            lineTo(
                tx - (headLen * cos(angle - Math.PI / 6.0)).toFloat(),
                ty - (headLen * sin(angle - Math.PI / 6.0)).toFloat()
            )
            lineTo(
                tx - (headLen * cos(angle + Math.PI / 6.0)).toFloat(),
                ty - (headLen * sin(angle + Math.PI / 6.0)).toFloat()
            )
            close()
        }
        canvas.drawPath(path, headPaint)
    }
}
