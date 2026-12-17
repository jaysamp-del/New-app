package com.tacticalchess.overlay.chess

import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp

object EvalMath {
    fun cpToWinPercent(cp: Int): Float {
        val clamped = cp.coerceIn(-10000, 10000).toDouble()
        val raw = 50.0 + 50.0 * (2.0 / (1.0 + exp(-0.00368208 * clamped)) - 1.0)
        return raw.toFloat().coerceIn(0f, 100f)
    }

    fun mateToCp(mateIn: Int): Int {
        return if (mateIn > 0) 10000 - mateIn * 10 else -10000 - mateIn * 10
    }

    fun effectivenessPercent(bestWinPct: Float, moveWinPct: Float): Float {
        val delta = (bestWinPct - moveWinPct).coerceAtLeast(0f).toDouble()
        if (delta <= 0.1) return 100f
        val acc = 103.1668 * exp(-0.04354 * delta) - 3.1669
        return acc.toFloat().coerceIn(0f, 100f)
    }

    fun classifyMove(effectiveness: Float): String = when {
        effectiveness >= 95f -> "Best"
        effectiveness >= 85f -> "Good"
        effectiveness >= 70f -> "Inaccuracy"
        effectiveness >= 50f -> "Mistake"
        else -> "Blunder"
    }

    fun formatScore(cp: Int, mateIn: Int?): String {
        if (mateIn != null) {
            return if (mateIn > 0) "M$mateIn" else "-M${abs(mateIn)}"
        }
        val pawns = cp / 100.0
        return if (pawns >= 0) String.format(Locale.US, "+%.1f", pawns) else String.format(Locale.US, "%.1f", pawns)
    }

    fun tacticalTag(board: ChessBoard, move: ChessMove): String {
        val next = board.makeMove(move)
        if (next.isInCheck(next.whiteToMove)) {
            return if (next.generateLegalMoves().isEmpty()) "Mate" else "Check"
        }
        if (move.isCastleKing || move.isCastleQueen) return "King Safety"
        if (move.promotion != null) return "Promotion"
        val isCapture = board.board[move.to] != '.' || move.isEnPassant
        if (isCapture) return "Capture"
        val piece = board.board[move.from].lowercaseChar()
        val toRank = move.to / 8
        val toFile = move.to % 8
        if ((piece == 'n' || piece == 'b') && (move.from / 8 == 0 || move.from / 8 == 7)) {
            return "Develop"
        }
        if (toRank in 3..4 && toFile in 2..5) return "Center"
        return "Positional"
    }
}
