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
    private val onResyncClick: () -> Unit,
    private val onFlipTurnClick: () -> Unit,
    private val onToggleSideClick: () -> Unit,
    private val onCycleArrowsClick: () -> Unit,
    private val onUndoClick: () -> Unit,
    private val onSaveAndStopClick: () -> Unit
) : LinearLayout(context) {

    private val headerStatus: TextView
    private val evalBadge: TextView
    private val lastMoveFeedback: TextView
    private val candidatesContainer: LinearLayout
    private val refreshBtn: TextView
    private val turnBtn: TextView
    private val sideBtn: TextView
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
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }

        headerStatus = TextView(context).apply {
            text = "HUD v3 | Ready"
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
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

        lateinit var toggleBtn: TextView
        toggleBtn = makeChip("-") {
            collapsed = !collapsed
            toggleBtn.text = if (collapsed) "+" else "-"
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
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(Color.rgb(148, 163, 184))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(0, dp(3), 0, dp(4))
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        addView(lastMoveFeedback)

        candidatesContainer = LinearLayout(context).apply {
            orientation = VERTICAL
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        addView(candidatesContainer)

        val controlsRow1 = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        refreshBtn = makeChip("Refresh", bg = Color.rgb(13, 148, 136), weight = 1f) { onResyncClick() }
        turnBtn = makeChip("Turn:W", bg = Color.rgb(30, 41, 59), weight = 1f) { onFlipTurnClick() }
        sideBtn = makeChip("You:W", bg = Color.rgb(30, 41, 59), weight = 1f) { onToggleSideClick() }
        val undoBtn = makeChip("Undo", bg = Color.rgb(30, 41, 59), weight = 1f) { onUndoClick() }
        controlsRow1.addView(refreshBtn)
        controlsRow1.addView(turnBtn)
        controlsRow1.addView(sideBtn)
        controlsRow1.addView(undoBtn)
        addView(controlsRow1)

        val controlsRow2 = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, 0)
            layoutParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT)
        }
        arrowBtn = makeChip("Arr:3", bg = Color.rgb(30, 41, 59), weight = 1f) { onCycleArrowsClick() }
        controlsRow2.addView(makeChip("Grid", bg = Color.rgb(30, 41, 59), weight = 1f) { onCalibrateClick() })
        controlsRow2.addView(makeChip("New", bg = Color.rgb(30, 41, 59), weight = 1f) { onNewGameClick() })
        controlsRow2.addView(arrowBtn)
        controlsRow2.addView(makeChip("Save/X", bg = Color.rgb(153, 27, 27), weight = 1f) { onSaveAndStopClick() })
        addView(controlsRow2)
    }

    fun render(
        statusText: String,
        feedbackText: String,
        snapshot: AnalysisSnapshot?,
        arrowMode: Int,
        playerIsWhite: Boolean,
        whiteToMove: Boolean
    ) {
        post {
            headerStatus.text = statusText
            lastMoveFeedback.text = feedbackText
            sideBtn.text = if (playerIsWhite) "You:W" else "You:B"
            turnBtn.text = if (whiteToMove) "Turn:W" else "Turn:B"
            (turnBtn.background as? GradientDrawable)?.setColor(
                if (whiteToMove == playerIsWhite) Color.rgb(37, 99, 235) else Color.rgb(30, 41, 59)
            )
            arrowBtn.text = when (arrowMode) {
                0 -> "Arr:Off"
                1 -> "Arr:1"
                else -> "Arr:3"
            }

            candidatesContainer.removeAllViews()
            if (snapshot != null && snapshot.candidates.isNotEmpty()) {
                evalBadge.text = EvalMath.formatScore(snapshot.whiteEvalCp, snapshot.whiteMateIn)
                val playerCp = if (playerIsWhite) snapshot.whiteEvalCp else -snapshot.whiteEvalCp
                val color = when {
                    playerCp >= 60 -> Color.rgb(52, 211, 153)
                    playerCp <= -60 -> Color.rgb(248, 113, 113)
                    else -> Color.rgb(226, 232, 240)
                }
                evalBadge.setTextColor(color)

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
            } else {
                evalBadge.text = "--"
                evalBadge.setTextColor(Color.rgb(148, 163, 184))
            }
        }
    }

    private fun makeChip(
        label: String,
        bg: Int = Color.rgb(30, 41, 59),
        weight: Float = 0f,
        onClick: () -> Unit
    ): TextView {
        return TextView(context).apply {
            text = label
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(6), dp(5), dp(6), dp(5))
            val lp = if (weight > 0f) {
                LayoutParams(0, LayoutParams.WRAP_CONTENT, weight).apply {
                    marginStart = dp(2)
                    marginEnd = dp(2)
                }
            } else {
                LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
                    marginStart = dp(4)
                }
            }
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
