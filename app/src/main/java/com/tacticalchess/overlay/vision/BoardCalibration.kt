package com.tacticalchess.overlay.vision

import android.content.Context
import android.graphics.RectF

data class BoardCalibration(
    val leftNorm: Float = 0.0f,
    val topNorm: Float = 0.245f,
    val rightNorm: Float = 1.0f,
    val bottomNorm: Float = 0.706f,
    val playerIsWhite: Boolean = true
) {
    fun toPixelRect(screenW: Int, screenH: Int): RectF = RectF(
        leftNorm * screenW,
        topNorm * screenH,
        rightNorm * screenW,
        bottomNorm * screenH
    )

    companion object {
        private const val PREFS = "chess_hud_calibration"
        private const val K_LEFT = "left_norm"
        private const val K_TOP = "top_norm"
        private const val K_RIGHT = "right_norm"
        private const val K_BOTTOM = "bottom_norm"
        private const val K_WHITE = "player_is_white"

        fun load(context: Context): BoardCalibration {
            val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            return BoardCalibration(
                leftNorm = sp.getFloat(K_LEFT, 0.0f),
                topNorm = sp.getFloat(K_TOP, 0.245f),
                rightNorm = sp.getFloat(K_RIGHT, 1.0f),
                bottomNorm = sp.getFloat(K_BOTTOM, 0.706f),
                playerIsWhite = sp.getBoolean(K_WHITE, true)
            )
        }

        fun save(context: Context, cal: BoardCalibration) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putFloat(K_LEFT, cal.leftNorm.coerceIn(0f, 0.9f))
                .putFloat(K_TOP, cal.topNorm.coerceIn(0f, 0.9f))
                .putFloat(K_RIGHT, cal.rightNorm.coerceIn(0.1f, 1f))
                .putFloat(K_BOTTOM, cal.bottomNorm.coerceIn(0.1f, 1f))
                .putBoolean(K_WHITE, cal.playerIsWhite)
                .apply()
        }
    }
}
