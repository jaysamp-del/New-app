package com.tacticalchess.overlay.vision

import com.tacticalchess.overlay.chess.ChessBoard
import com.tacticalchess.overlay.chess.ChessMove
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.sqrt

data class SquareFeature(
    val edgeGrid: FloatArray,
    val lumaGrid: FloatArray,
    val edgeEnergy: Float,
    val centerLuma: Float
)

data class BoardFrame(
    val squares: Array<SquareFeature>
)

sealed class VisionResult {
    data object Calibrated : VisionResult()
    data object NoChange : VisionResult()
    data object UnstableOrOccluded : VisionResult()
    data class MovesDetected(val moves: List<ChessMove>, val confidence: Float) : VisionResult()
}

class BoardVisionTracker {

    private var emptyEdgeBaseline: Float = 5f
    private var occupiedEdgeBaseline: Float = 22f
    private var pieceTemplates: MutableMap<Char, FloatArray> = HashMap()
    private var lastCommittedFrame: BoardFrame? = null
    private var lastRawFrame: BoardFrame? = null
    private var stableCount: Int = 0
    private var unmatchedStableFrames: Int = 0
    var isCalibrated: Boolean = false
        private set

    fun reset() {
        pieceTemplates.clear()
        lastCommittedFrame = null
        lastRawFrame = null
        stableCount = 0
        unmatchedStableFrames = 0
        isCalibrated = false
    }

    fun extractBoardFrame(
        buffer: ByteBuffer,
        imgW: Int,
        imgH: Int,
        pixelStride: Int,
        rowStride: Int,
        cal: BoardCalibration
    ): BoardFrame {
        val bx = (cal.leftNorm * imgW).toInt().coerceIn(0, imgW - 8)
        val by = (cal.topNorm * imgH).toInt().coerceIn(0, imgH - 8)
        val bw = ((cal.rightNorm - cal.leftNorm) * imgW).toInt().coerceIn(8, imgW - bx)
        val bh = ((cal.bottomNorm - cal.topNorm) * imgH).toInt().coerceIn(8, imgH - by)

        val sqW = bw / 8f
        val sqH = bh / 8f
        val features = Array(64) {
            SquareFeature(FloatArray(GRID * GRID), FloatArray(GRID * GRID), 0f, 0f)
        }

        for (screenRow in 0..7) {
            for (screenCol in 0..7) {
                val sqIndex = if (cal.playerIsWhite) {
                    screenRow * 8 + screenCol
                } else {
                    (7 - screenRow) * 8 + (7 - screenCol)
                }

                // Sample strictly the inner 60% so outer-rim overlays never interfere
                val x0 = bx + screenCol * sqW + sqW * 0.20f
                val y0 = by + screenRow * sqH + sqH * 0.20f
                val stepX = (sqW * 0.60f) / GRID
                val stepY = (sqH * 0.60f) / GRID

                val luma = FloatArray(GRID * GRID)
                var centerSum = 0f
                var centerCnt = 0
                for (gy in 0 until GRID) {
                    val py = (y0 + (gy + 0.5f) * stepY).toInt().coerceIn(0, imgH - 1)
                    val rowOff = py * rowStride
                    for (gx in 0 until GRID) {
                        val px = (x0 + (gx + 0.5f) * stepX).toInt().coerceIn(0, imgW - 1)
                        val idx = rowOff + px * pixelStride
                        val r = buffer.get(idx).toInt() and 0xFF
                        val g = buffer.get(idx + 1).toInt() and 0xFF
                        val b = buffer.get(idx + 2).toInt() and 0xFF
                        val yVal = 0.299f * r + 0.587f * g + 0.114f * b
                        luma[gy * GRID + gx] = yVal
                        if (gx in 3..8 && gy in 3..8) {
                            centerSum += yVal
                            centerCnt++
                        }
                    }
                }

                val edge = FloatArray(GRID * GRID)
                var edgeSum = 0f
                for (gy in 1 until GRID - 1) {
                    for (gx in 1 until GRID - 1) {
                        val dx = luma[gy * GRID + (gx + 1)] - luma[gy * GRID + (gx - 1)]
                        val dy = luma[(gy + 1) * GRID + gx] - luma[(gy - 1) * GRID + gx]
                        val mag = sqrt(dx * dx + dy * dy)
                        edge[gy * GRID + gx] = mag
                        edgeSum += mag
                    }
                }
                val interiorCount = (GRID - 2) * (GRID - 2)
                features[sqIndex] = SquareFeature(
                    edgeGrid = edge,
                    lumaGrid = luma,
                    edgeEnergy = edgeSum / interiorCount,
                    centerLuma = if (centerCnt > 0) centerSum / centerCnt else 128f
                )
            }
        }
        return BoardFrame(features)
    }

    fun calibrateFromBoard(board: ChessBoard, frame: BoardFrame) {
        pieceTemplates.clear()
        val counts = HashMap<Char, Int>()
        var emptySum = 0f
        var emptyCnt = 0
        var occSum = 0f
        var occCnt = 0

        for (sq in 0..63) {
            val p = board.board[sq]
            val feat = frame.squares[sq]
            if (p == '.') {
                emptySum += feat.edgeEnergy
                emptyCnt++
            } else {
                occSum += feat.edgeEnergy
                occCnt++
                val acc = pieceTemplates.getOrPut(p) { FloatArray(GRID * GRID) }
                for (i in acc.indices) acc[i] += feat.edgeGrid[i]
                counts[p] = (counts[p] ?: 0) + 1
            }
        }
        for ((p, acc) in pieceTemplates) {
            val c = counts[p] ?: 1
            for (i in acc.indices) acc[i] /= c.toFloat()
        }
        emptyEdgeBaseline = if (emptyCnt > 0) emptySum / emptyCnt else 5f
        occupiedEdgeBaseline = if (occCnt > 0) occSum / occCnt else 22f
        lastCommittedFrame = frame
        lastRawFrame = frame
        stableCount = 0
        unmatchedStableFrames = 0
        isCalibrated = true
    }

    fun processFrame(currentBoard: ChessBoard, frame: BoardFrame): VisionResult {
        if (!isCalibrated) {
            calibrateFromBoard(currentBoard, frame)
            return VisionResult.Calibrated
        }

        val prevRaw = lastRawFrame
        lastRawFrame = frame
        if (prevRaw != null) {
            val motion = meanFrameDiff(prevRaw, frame)
            if (motion > MOTION_THRESHOLD) {
                stableCount = 0
                return VisionResult.UnstableOrOccluded
            }
            stableCount++
            if (stableCount < 1) return VisionResult.UnstableOrOccluded
        }

        val committed = lastCommittedFrame ?: run {
            lastCommittedFrame = frame
            return VisionResult.NoChange
        }

        val sqDiff = FloatArray(64) { sq ->
            combinedSquareDiff(committed.squares[sq], frame.squares[sq])
        }
        val changed = (0..63).filter { sqDiff[it] > SQUARE_CHANGE_THRESHOLD }
        if (changed.size < 2) {
            unmatchedStableFrames = 0
            return VisionResult.NoChange
        }
        if (changed.size > 28) {
            return VisionResult.UnstableOrOccluded
        }

        // Identify the top 4 most-changed squares so faint highlight fades do not drown out the real move
        val topChanged = changed.sortedByDescending { sqDiff[it] }.take(4).toHashSet()
        val occThreshold = emptyEdgeBaseline + (occupiedEdgeBaseline - emptyEdgeBaseline) * 0.28f

        val legal1 = currentBoard.generateLegalMoves()
        var bestMove: ChessMove? = null
        var bestScore = Float.NEGATIVE_INFINITY
        var secondScore = Float.NEGATIVE_INFINITY

        for (m in legal1) {
            val score = scoreSingleMove(currentBoard, m, frame, sqDiff, changed, topChanged, occThreshold)
            if (score > bestScore) {
                secondScore = bestScore
                bestScore = score
                bestMove = m
            } else if (score > secondScore) {
                secondScore = score
            }
        }

        // Strict acceptance on first detection
        if (bestMove != null && bestScore >= MIN_SINGLE_MOVE_SCORE && (bestScore - secondScore) >= 0.20f) {
            lastCommittedFrame = frame
            stableCount = 0
            unmatchedStableFrames = 0
            return VisionResult.MovesDetected(listOf(bestMove), bestScore)
        }

        // Check 2-ply in case a move and instant reply happened between frames
        if (changed.size in 3..14) {
            val twoPly = searchBestTwoPly(currentBoard, legal1, frame, sqDiff, changed, occThreshold)
            if (twoPly != null) {
                lastCommittedFrame = frame
                stableCount = 0
                unmatchedStableFrames = 0
                return VisionResult.MovesDetected(twoPly.first, twoPly.second)
            }
        }

        // Stall-breaker: if the board clearly changed and stayed still for 4+ frames, commit the best legal move
        unmatchedStableFrames++
        if (unmatchedStableFrames >= STALL_BREAKER_FRAMES && bestMove != null && bestScore >= RELAXED_SINGLE_MOVE_SCORE) {
            lastCommittedFrame = frame
            stableCount = 0
            unmatchedStableFrames = 0
            return VisionResult.MovesDetected(listOf(bestMove), bestScore)
        }

        return VisionResult.NoChange
    }

    private fun scoreSingleMove(
        board: ChessBoard,
        move: ChessMove,
        curr: BoardFrame,
        sqDiff: FloatArray,
        changed: List<Int>,
        topChanged: Set<Int>,
        occThreshold: Float
    ): Float {
        val expected = HashSet<Int>(4)
        expected.add(move.from)
        expected.add(move.to)

        var score = 0f

        val fromChanged = sqDiff[move.from] > SQUARE_CHANGE_THRESHOLD
        val toChanged = sqDiff[move.to] > SQUARE_CHANGE_THRESHOLD
        score += if (fromChanged) 2.8f + (sqDiff[move.from] * 0.08f).coerceAtMost(1.8f) else -3.0f
        score += if (toChanged) 2.8f + (sqDiff[move.to] * 0.08f).coerceAtMost(1.8f) else -3.0f

        // Bonus when the move's squares are among the strongest changes on the board
        if (move.from in topChanged) score += 1.2f
        if (move.to in topChanged) score += 1.2f

        // Softened occupancy check so dark-on-dark or low-contrast themes still pass
        score += if (curr.squares[move.from].edgeEnergy < occThreshold) 1.5f else -0.8f
        score += if (curr.squares[move.to].edgeEnergy >= occThreshold) 1.5f else -0.8f

        val movedPiece = move.promotion ?: board.board[move.from]
        val tmpl = pieceTemplates[movedPiece]
        if (tmpl != null) {
            val sim = cosineSimilarity(curr.squares[move.to].edgeGrid, tmpl)
            score += sim * 1.8f
        }

        if (move.isEnPassant) {
            val capSq = if (board.whiteToMove) move.to + 8 else move.to - 8
            expected.add(capSq)
            score += if (sqDiff[capSq] > SQUARE_CHANGE_THRESHOLD) 2.2f else -2.2f
        }
        if (move.isCastleKing || move.isCastleQueen) {
            val rookFrom = when {
                move.isCastleKing && board.whiteToMove -> 63
                move.isCastleQueen && board.whiteToMove -> 56
                move.isCastleKing -> 7
                else -> 0
            }
            val rookTo = when {
                move.isCastleKing && board.whiteToMove -> 61
                move.isCastleQueen && board.whiteToMove -> 59
                move.isCastleKing -> 5
                else -> 3
            }
            expected.add(rookFrom)
            expected.add(rookTo)
            score += if (sqDiff[rookFrom] > SQUARE_CHANGE_THRESHOLD) 1.8f else -2.0f
            score += if (sqDiff[rookTo] > SQUARE_CHANGE_THRESHOLD) 1.8f else -2.0f
        }

        // Light penalty for extra changed squares so fading highlights do not block valid moves
        for (sq in changed) {
            if (sq !in expected) {
                score -= 0.25f
            }
        }
        return score
    }

    private fun searchBestTwoPly(
        board: ChessBoard,
        legal1: List<ChessMove>,
        curr: BoardFrame,
        sqDiff: FloatArray,
        changed: List<Int>,
        occThreshold: Float
    ): Pair<List<ChessMove>, Float>? {
        val changedSet = changed.toHashSet()
        val cand1 = legal1.filter { it.from in changedSet || it.to in changedSet }
        var bestPair: List<ChessMove>? = null
        var bestScore = Float.NEGATIVE_INFINITY

        for (m1 in cand1) {
            val b1 = board.makeMove(m1)
            val legal2 = b1.generateLegalMoves().filter { it.from in changedSet || it.to in changedSet }
            for (m2 in legal2) {
                val b2 = b1.makeMove(m2)
                var score = 0f
                val touched = hashSetOf(m1.from, m1.to, m2.from, m2.to)
                for (sq in touched) {
                    if (sqDiff[sq] > SQUARE_CHANGE_THRESHOLD) score += 2.0f else score -= 1.8f
                    val expectedOcc = b2.board[sq] != '.'
                    val actualOcc = curr.squares[sq].edgeEnergy >= occThreshold
                    score += if (expectedOcc == actualOcc) 1.4f else -1.0f
                }
                for (sq in changed) {
                    if (sq !in touched) score -= 0.35f
                }
                if (score > bestScore) {
                    bestScore = score
                    bestPair = listOf(m1, m2)
                }
            }
        }
        return if (bestPair != null && bestScore >= 5.2f) bestPair to bestScore else null
    }

    private fun combinedSquareDiff(a: SquareFeature, b: SquareFeature): Float {
        val eDiff = arrayDiff(a.edgeGrid, b.edgeGrid)
        val lDiff = arrayDiff(a.lumaGrid, b.lumaGrid)
        return eDiff * 0.60f + lDiff * 0.40f
    }

    private fun meanFrameDiff(a: BoardFrame, b: BoardFrame): Float {
        var total = 0f
        for (sq in 0..63) total += combinedSquareDiff(a.squares[sq], b.squares[sq])
        return total / 64f
    }

    private fun arrayDiff(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (i in a.indices) sum += abs(a[i] - b[i])
        return sum / a.size
    }

    private fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        var dot = 0f
        var na = 0f
        var nb = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        val denom = sqrt(na * nb)
        return if (denom > 1e-4f) dot / denom else 0f
    }

    companion object {
        private const val GRID = 12
        private const val MOTION_THRESHOLD = 4.5f
        private const val SQUARE_CHANGE_THRESHOLD = 3.0f
        private const val MIN_SINGLE_MOVE_SCORE = 2.2f
        private const val RELAXED_SINGLE_MOVE_SCORE = 0.5f
        private const val STALL_BREAKER_FRAMES = 4
    }
}
