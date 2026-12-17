package com.tacticalchess.overlay.vision

import com.tacticalchess.overlay.chess.ChessBoard
import com.tacticalchess.overlay.chess.ChessMove
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.sqrt

data class SquareFeature(
    val edgeGrid: FloatArray,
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
    private var occupiedEdgeBaseline: Float = 24f
    private var pieceTemplates: MutableMap<Char, FloatArray> = HashMap()
    private var lastCommittedFrame: BoardFrame? = null
    private var lastRawFrame: BoardFrame? = null
    private var stableCount: Int = 0
    var isCalibrated: Boolean = false
        private set

    fun reset() {
        pieceTemplates.clear()
        lastCommittedFrame = null
        lastRawFrame = null
        stableCount = 0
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
        val features = Array(64) { SquareFeature(FloatArray(GRID * GRID), 0f, 0f) }
        val luma = FloatArray(GRID * GRID)

        for (screenRow in 0..7) {
            for (screenCol in 0..7) {
                val sqIndex = if (cal.playerIsWhite) {
                    screenRow * 8 + screenCol
                } else {
                    (7 - screenRow) * 8 + (7 - screenCol)
                }

                // Sample strictly the inner 60% (0.20..0.80) so outer-rim overlays never interfere
                val x0 = bx + screenCol * sqW + sqW * 0.20f
                val y0 = by + screenRow * sqH + sqH * 0.20f
                val stepX = (sqW * 0.60f) / GRID
                val stepY = (sqH * 0.60f) / GRID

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
        occupiedEdgeBaseline = if (occCnt > 0) occSum / occCnt else 24f
        lastCommittedFrame = frame
        lastRawFrame = frame
        stableCount = 0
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
            edgeDiff(committed.squares[sq].edgeGrid, frame.squares[sq].edgeGrid)
        }
        val changed = (0..63).filter { sqDiff[it] > SQUARE_CHANGE_THRESHOLD }
        if (changed.isEmpty()) return VisionResult.NoChange
        if (changed.size > 20) return VisionResult.UnstableOrOccluded

        val occThreshold = emptyEdgeBaseline + (occupiedEdgeBaseline - emptyEdgeBaseline) * 0.38f

        val legal1 = currentBoard.generateLegalMoves()
        var bestMove: ChessMove? = null
        var bestScore = Float.NEGATIVE_INFINITY
        var secondScore = Float.NEGATIVE_INFINITY

        for (m in legal1) {
            val score = scoreSingleMove(currentBoard, m, frame, sqDiff, changed, occThreshold)
            if (score > bestScore) {
                secondScore = bestScore
                bestScore = score
                bestMove = m
            } else if (score > secondScore) {
                secondScore = score
            }
        }

        if (bestMove != null && bestScore >= MIN_SINGLE_MOVE_SCORE && (bestScore - secondScore) >= 0.45f) {
            lastCommittedFrame = frame
            stableCount = 0
            return VisionResult.MovesDetected(listOf(bestMove), bestScore)
        }

        if (changed.size in 3..8) {
            val twoPly = searchBestTwoPly(currentBoard, legal1, frame, changed, occThreshold)
            if (twoPly != null) {
                lastCommittedFrame = frame
                stableCount = 0
                return VisionResult.MovesDetected(twoPly.first, twoPly.second)
            }
        }

        return VisionResult.NoChange
    }

    private fun scoreSingleMove(
        board: ChessBoard,
        move: ChessMove,
        curr: BoardFrame,
        sqDiff: FloatArray,
        changed: List<Int>,
        occThreshold: Float
    ): Float {
        val expected = HashSet<Int>(4)
        expected.add(move.from)
        expected.add(move.to)

        var score = 0f

        if (sqDiff[move.from] > SQUARE_CHANGE_THRESHOLD) score += 2.4f else score -= 2.0f
        if (curr.squares[move.from].edgeEnergy < occThreshold) score += 2.6f else score -= 2.2f

        if (sqDiff[move.to] > SQUARE_CHANGE_THRESHOLD) score += 2.4f else score -= 2.0f
        if (curr.squares[move.to].edgeEnergy >= occThreshold) score += 2.6f else score -= 2.5f

        val movedPiece = move.promotion ?: board.board[move.from]
        val tmpl = pieceTemplates[movedPiece]
        if (tmpl != null) {
            val sim = cosineSimilarity(curr.squares[move.to].edgeGrid, tmpl)
            score += sim * 3.0f
        }

        if (move.isEnPassant) {
            val capSq = if (board.whiteToMove) move.to + 8 else move.to - 8
            expected.add(capSq)
            if (curr.squares[capSq].edgeEnergy < occThreshold) score += 2.5f else score -= 2.5f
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
            if (curr.squares[rookFrom].edgeEnergy < occThreshold) score += 2.0f else score -= 2.5f
            if (curr.squares[rookTo].edgeEnergy >= occThreshold) score += 2.0f else score -= 2.5f
        }

        for (sq in changed) {
            if (sq !in expected) {
                score -= 0.9f
            }
        }
        return score
    }

    private fun searchBestTwoPly(
        board: ChessBoard,
        legal1: List<ChessMove>,
        curr: BoardFrame,
        changed: List<Int>,
        occThreshold: Float
    ): Pair<List<ChessMove>, Float>? {
        val changedSet = changed.toHashSet()
        val cand1 = legal1.filter { it.from in changedSet }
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
                    val expectedOcc = b2.board[sq] != '.'
                    val actualOcc = curr.squares[sq].edgeEnergy >= occThreshold
                    score += if (expectedOcc == actualOcc) 2.4f else -2.8f
                    if (expectedOcc) {
                        val tmpl = pieceTemplates[b2.board[sq]]
                        if (tmpl != null) {
                            score += cosineSimilarity(curr.squares[sq].edgeGrid, tmpl) * 1.8f
                        }
                    }
                }
                for (sq in changed) {
                    if (sq !in touched) score -= 1.0f
                }
                if (score > bestScore) {
                    bestScore = score
                    bestPair = listOf(m1, m2)
                }
            }
        }
        return if (bestPair != null && bestScore >= 7.5f) bestPair to bestScore else null
    }

    private fun meanFrameDiff(a: BoardFrame, b: BoardFrame): Float {
        var total = 0f
        for (sq in 0..63) total += edgeDiff(a.squares[sq].edgeGrid, b.squares[sq].edgeGrid)
        return total / 64f
    }

    private fun edgeDiff(a: FloatArray, b: FloatArray): Float {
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
        private const val MOTION_THRESHOLD = 4.0f
        private const val SQUARE_CHANGE_THRESHOLD = 4.2f
        private const val MIN_SINGLE_MOVE_SCORE = 3.5f
    }
}
