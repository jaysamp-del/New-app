package com.tacticalchess.overlay.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.tacticalchess.overlay.chess.EvalMath
import com.tacticalchess.overlay.engine.AnalysisSnapshot

@SuppressLint("ViewConstructor")
class HudPillOverlayView(
    context: Context,
    private val onDragDelta: (dx: Int, dy: Int) -> Unit,
    private val onCalibrateClick: () -> Unit,
    private val onNewGameClick: () -> Unit,
    private val onCycleArrowsClick: () -> Unit,
    private val onUndoClick: () -> Unit,
    private val onSaveAndStopClick: () -> Unit
) : LinearLayout(context) {

    private val headerStatus: TextView
    private val evalBadge: TextView
    private val lastMoveFeedback: TextView
    private val candidatesContainer: LinearLayout
    private val arrowBtn: TextView
    private var collapsed = false

    private var touchStartX = 0f
    private var touchStartY = 0f

    init {
        orientation = VERTICAL
        val padH = dp(12)
        val padV = dp(8)
        setPadding(padH, padV, padH, padV)

        background = GradientDrawable().apply {
            setColor(Color.argb(232, 15, 23, 42))
            cornerRadius = dp(16).toFloat()
            setStroke(dp(1), Color.argb(180, 51, 65, 85))
        }

        val topRow = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        headerStatus = TextView(context).apply {
            text = "TACTICAL HUD | Ready"
            setTextColor(Color.rgb(226, 232, 240))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.DEFAULT_BOLD
            layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f)
        }

        evalBadge = TextView(context).apply {
            text = "0.0"
            setTextColor(Color.rgb(16, 185, 129))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = GradientDrawable().apply {
                setColor(Color.argb(200, 30, 41, 59))
                cornerRadius = dp(8).toFloat()
            }
        }

        val toggleBtn = makeChip("-") {
            collapsed = !collapsed
            candidatesContainer.visibility = if (collapsed) View.GONE else View.VISIBLE
            lastMoveFeedback.visibility = if (collapsed) View.GONE else View.VISIBLE
        }

        topRow.addView(headerStatus)
        topRow.addView(evalBadge)
        topRow.addView(toggleBtn)
        addView(topRow)

        topRow.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - touchStartX).toInt()
                    val dy = (event.rawY - touchStartY).toInt()
                    touchStartX = event.rawX
                    touchStartY = event.rawY
                    onDragDelta(dx, dy)
                    true
                }
                else -> false
            }
        }

        lastMoveFeedback = TextView(context).apply {
            text = "Tap Grid to align board, then play a bot move"
            setTextColor(Color.rgb(148, 163, 184))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(0, dp(3), 0, dp(4))
        }
        addView(lastMoveFeedback)

        candidatesContainer = LinearLayout(context).apply {
            orientation = VERTICAL
        }
        addView(candidatesContainer)

        val controls = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }
        arrowBtn = makeChip("Arr:3") { onCycleArrowsClick() }
        controls.addView(makeChip("Grid") { onCalibrateClick() })
        controls.addView(makeChip("New") { onNewGameClick() })
        controls.addView(arrowBtn)
        controls.addView(makeChip("Undo") { onUndoClick() })
        controls.addView(makeChip("Save/X", bg = Color.rgb(153, 27, 27)) { onSaveAndStopClick() })
        addView(controls)
    }

    fun render(
        statusText: String,
        feedbackText: String,
        snapshot: AnalysisSnapshot?,
        arrowMode: Int
    ) {
        post {
            headerStatus.text = statusText
            lastMoveFeedback.text = feedbackText
            arrowBtn.text = when (arrowMode) {
                0 -> "Arr:Off"
                1 -> "Arr:1"
                else -> "Arr:3"
            }

            if (snapshot != null) {
                evalBadge.text = EvalMath.formatScore(snapshot.whiteEvalCp, snapshot.whiteMateIn)
                val color = when {
                    snapshot.whiteEvalCp >= 60 -> Color.rgb(52, 211, 153)
                    snapshot.whiteEvalCp <= -60 -> Color.rgb(248, 113, 113)
                    else -> Color.rgb(226, 232, 240)
                }
                evalBadge.setTextColor(color)

                candidatesContainer.removeAllViews()
                for (c in snapshot.candidates.take(4)) {
                    val row = LinearLayout(context).apply {
                        orientation = HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(6), dp(3), dp(6), dp(3))
                        val lp = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
                        lp.bottomMargin = dp(2)
                        layoutParams = lp
                        background = GradientDrawable().apply {
                            val bg = if (c.rank == 1) Color.argb(90, 16, 185, 129) else Color.argb(120, 30, 41, 59)
                            setColor(bg)
                            cornerRadius = dp(8).toFloat()
                        }
                    }

                    val rankColor = when (c.rank) {
                        1 -> Color.rgb(52, 211, 153)
                        2 -> Color.rgb(56, 189, 248)
                        3 -> Color.rgb(251, 191, 36)
                        else -> Color.rgb(148, 163, 184)
                    }

                    val moveTv = TextView(context).apply {
                        text = "#${c.rank} ${c.san}"
                        setTextColor(rankColor)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        typeface = Typeface.DEFAULT_BOLD
                        layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.1f)
                    }

                    val effTv = TextView(context).apply {
                        text = "${c.effectivenessPct.toInt()}% Eff"
                        setTextColor(Color.WHITE)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = Typeface.MONOSPACE
                        layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.0f)
                    }

                    val winTv = TextView(context).apply {
                        text = "${c.winPct.toInt()}% W | ${c.tag}"
                        setTextColor(Color.rgb(203, 213, 225))
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        gravity = Gravity.END
                        layoutParams = LayoutParams(0, LayoutParams.WRAP_CONTENT, 1.4f)
                    }

                    row.addView(moveTv)
                    row.addView(effTv)
                    row.addView(winTv)
                    candidatesContainer.addView(row)
                }
            }
        }
    }

    private fun makeChip(label: String, bg: Int = Color.rgb(30, 41, 59), onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(4), dp(8), dp(4))
            val lp = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
            lp.marginStart = dp(4)
            layoutParams = lp
            background = GradientDrawable().apply {
                setColor(bg)
                cornerRadius = dp(8).toFloat()
            }
            setOnClickListener { onClick() }
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()
}
