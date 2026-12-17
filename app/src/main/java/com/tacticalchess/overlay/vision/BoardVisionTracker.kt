package com.tacticalchess.overlay.vision

import com.tacticalchess.overlay.chess.ChessBoard
import com.tacticalchess.overlay.chess.ChessMove
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class SquareFeature(
    val edgeGrid: FloatArray,
    val edgeEnergy: Float,
    val centerLuma: Float
)

data class BoardFrame(
    val squares: Array<SquareFeature>,
    val meanBoardLuma: Float = 128f
)

sealed class VisionResult {
    data object Calibrated : VisionResult()
    data object NoChange : VisionResult()
    data object UnstableOrOccluded : VisionResult()
    data class MovesDetected(val moves: List<ChessMove>, val confidence: Float) : VisionResult()
    data class Desynced(val scannedBoard: CharArray) : VisionResult()
}

class BoardVisionTracker {

    private var calibratedBoardLuma: Float = 128f
    private var lightOccThreshold: Float = 11f
    private var darkOccThreshold: Float = 11f
    private var lightChangeThreshold: Float = 3.8f
    private var darkChangeThreshold: Float = 3.2f

    private var whiteOnLightLuma: Float = 215f
    private var blackOnLightLuma: Float = 95f
    private var whiteOnDarkLuma: Float = 180f
    private var blackOnDarkLuma: Float = 55f

    private var pieceTemplates: MutableMap<Char, FloatArray> = HashMap()
    private var lastCommittedFrame: BoardFrame? = null
    private var lastRawFrame: BoardFrame? = null
    private var stableCount: Int = 0
    private var desyncStableCount: Int = 0
    var isCalibrated: Boolean = false
        private set

    fun reset() {
        pieceTemplates.clear()
        lastCommittedFrame = null
        lastRawFrame = null
        stableCount = 0
        desyncStableCount = 0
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
        val rawLumas = Array(64) { FloatArray(GRID * GRID) }
        val centerLumas = FloatArray(64)
        var totalBoardLuma = 0f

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

                val luma = rawLumas[sqIndex]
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
                val cLuma = if (centerCnt > 0) centerSum / centerCnt else 128f
                centerLumas[sqIndex] = cLuma
                totalBoardLuma += cLuma
            }
        }

        val meanBoardLuma = (totalBoardLuma / 64f).coerceAtLeast(10f)
        val gain = if (isCalibrated) {
            (calibratedBoardLuma / meanBoardLuma).coerceIn(0.65f, 1.55f)
        } else {
            1.0f
        }

        val features = Array(64) { sq ->
            val luma = rawLumas[sq]
            if (gain != 1.0f) {
                for (i in luma.indices) luma[i] = (luma[i] * gain).coerceIn(0f, 255f)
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
            SquareFeature(
                edgeGrid = edge,
                edgeEnergy = edgeSum / interiorCount,
                centerLuma = (centerLumas[sq] * gain).coerceIn(0f, 255f)
            )
        }
        return BoardFrame(features, meanBoardLuma)
    }

    fun calibrateFromBoard(board: ChessBoard, frame: BoardFrame) {
        pieceTemplates.clear()
        val counts = HashMap<Char, Int>()

        var eLightSum = 0f; var eLightCnt = 0; var eLightMax = 0f
        var eDarkSum = 0f; var eDarkCnt = 0; var eDarkMax = 0f
        var oLightSum = 0f; var oLightCnt = 0; var oLightMin = Float.MAX_VALUE
        var oDarkSum = 0f; var oDarkCnt = 0; var oDarkMin = Float.MAX_VALUE

        var wLightSum = 0f; var wLightCnt = 0
        var bLightSum = 0f; var bLightCnt = 0
        var wDarkSum = 0f; var wDarkCnt = 0
        var bDarkSum = 0f; var bDarkCnt = 0

        for (sq in 0..63) {
            val p = board.board[sq]
            val feat = frame.squares[sq]
            val light = isLightSquare(sq)
            if (p == '.') {
                if (light) {
                    eLightSum += feat.edgeEnergy
                    eLightMax = max(eLightMax, feat.edgeEnergy)
                    eLightCnt++
                } else {
                    eDarkSum += feat.edgeEnergy
                    eDarkMax = max(eDarkMax, feat.edgeEnergy)
                    eDarkCnt++
                }
            } else {
                if (light) {
                    oLightSum += feat.edgeEnergy
                    oLightMin = min(oLightMin, feat.edgeEnergy)
                    oLightCnt++
                    if (p.isUpperCase()) { wLightSum += feat.centerLuma; wLightCnt++ }
                    else { bLightSum += feat.centerLuma; bLightCnt++ }
                } else {
                    oDarkSum += feat.edgeEnergy
                    oDarkMin = min(oDarkMin, feat.edgeEnergy)
                    oDarkCnt++
                    if (p.isUpperCase()) { wDarkSum += feat.centerLuma; wDarkCnt++ }
                    else { bDarkSum += feat.centerLuma; bDarkCnt++ }
                }

                val acc = pieceTemplates.getOrPut(p) { FloatArray(GRID * GRID) }
                for (i in acc.indices) acc[i] += feat.edgeGrid[i]
                counts[p] = (counts[p] ?: 0) + 1
            }
        }
        for ((p, acc) in pieceTemplates) {
            val c = counts[p] ?: 1
            for (i in acc.indices) acc[i] /= c.toFloat()
        }

        val eLightMean = if (eLightCnt > 0) eLightSum / eLightCnt else 4f
        val eDarkMean = if (eDarkCnt > 0) eDarkSum / eDarkCnt else 4f
        val oLightMean = if (oLightCnt > 0) oLightSum / oLightCnt else 22f
        val oDarkMean = if (oDarkCnt > 0) oDarkSum / oDarkCnt else 20f

        lightOccThreshold = if (eLightCnt > 0 && oLightCnt > 0 && oLightMin > eLightMax + 1.5f) {
            eLightMax + (oLightMin - eLightMax) * 0.35f
        } else {
            eLightMean + (oLightMean - eLightMean) * 0.30f
        }

        darkOccThreshold = if (eDarkCnt > 0 && oDarkCnt > 0 && oDarkMin > eDarkMax + 1.5f) {
            eDarkMax + (oDarkMin - eDarkMax) * 0.35f
        } else {
            eDarkMean + (oDarkMean - eDarkMean) * 0.30f
        }

        lightChangeThreshold = ((lightOccThreshold - eLightMean) * 0.45f).coerceIn(2.4f, 5.2f)
        darkChangeThreshold = ((darkOccThreshold - eDarkMean) * 0.45f).coerceIn(2.4f, 5.2f)

        whiteOnLightLuma = if (wLightCnt > 0) wLightSum / wLightCnt else 215f
        blackOnLightLuma = if (bLightCnt > 0) bLightSum / bLightCnt else 95f
        whiteOnDarkLuma = if (wDarkCnt > 0) wDarkSum / wDarkCnt else 180f
        blackOnDarkLuma = if (bDarkCnt > 0) bDarkSum / bDarkCnt else 55f

        calibratedBoardLuma = frame.meanBoardLuma
        lastCommittedFrame = frame
        lastRawFrame = frame
        stableCount = 0
        desyncStableCount = 0
        isCalibrated = true
    }

    /**
     * Re-reads all 64 squares using calibrated occupancy, per-square-color piece brightness,
     * and piece edge templates. Preserves untouched stationary pieces and enforces exactly
     * one White King and one Black King so Stockfish never crashes.
     */
    fun rescanBoardFromFrame(currentBoard: ChessBoard, frame: BoardFrame): CharArray {
        val prevCommitted = lastCommittedFrame
        val rebuilt = CharArray(64) { '.' }

        for (sq in 0..63) {
            val feat = frame.squares[sq]
            if (!isSquareOccupied(sq, feat)) {
                rebuilt[sq] = '.'
                continue
            }

            val isWhitePiece = looksLikeWhitePiece(sq, feat)
            val prevPiece = currentBoard.board[sq]

            // Keep stationary same-color pieces unchanged when edges did not shift
            if (prevPiece != '.' && prevPiece.isUpperCase() == isWhitePiece && prevCommitted != null) {
                val edgeShift = interiorEdgeDiff(prevCommitted.squares[sq].edgeGrid, feat.edgeGrid)
                if (edgeShift <= changeThreshold(sq)) {
                    rebuilt[sq] = prevPiece
                    continue
                }
            }

            val candidates = pieceTemplates.entries.filter { (piece, _) ->
                if (isWhitePiece) piece.isUpperCase() else piece.isLowerCase()
            }

            var bestPiece = prevPiece.takeIf {
                it != '.' && (it.isUpperCase() == isWhitePiece)
            } ?: if (isWhitePiece) 'P' else 'p'

            var bestSim = -1f
            for ((piece, tmpl) in candidates) {
                val sim = cosineSimilarity(feat.edgeGrid, tmpl)
                if (sim > bestSim) {
                    bestSim = sim
                    bestPiece = piece
                }
            }
            rebuilt[sq] = bestPiece
        }

        enforceSingleKing(rebuilt, currentBoard, frame, 'K')
        enforceSingleKing(rebuilt, currentBoard, frame, 'k')

        lastCommittedFrame = frame
        lastRawFrame = frame
        stableCount = 0
        desyncStableCount = 0
        return rebuilt
    }

    fun processFrame(currentBoard: ChessBoard, frame: BoardFrame): VisionResult {
        if (!isCalibrated) {
            calibrateFromBoard(currentBoard, frame)
            return VisionResult.Calibrated
        }

        val prevRaw = lastRawFrame
        lastRawFrame = frame
        if (prevRaw != null) {
            val motion = meanEdgeDiff(prevRaw, frame)
            if (motion > MOTION_THRESHOLD) {
                stableCount = 0
                desyncStableCount = 0
                return VisionResult.UnstableOrOccluded
            }
            stableCount++
            if (stableCount < 2) return VisionResult.UnstableOrOccluded
        }

        val committed = lastCommittedFrame ?: run {
            lastCommittedFrame = frame
            return VisionResult.NoChange
        }

        val sqDiff = FloatArray(64) { sq ->
            interiorEdgeDiff(committed.squares[sq].edgeGrid, frame.squares[sq].edgeGrid)
        }
        val lumaShift = FloatArray(64) { sq ->
            abs(committed.squares[sq].centerLuma - frame.squares[sq].centerLuma)
        }

        val changed = (0..63).filter { sq -> sqDiff[sq] > changeThreshold(sq) }
        if (changed.size > 18) {
            desyncStableCount = 0
            return VisionResult.UnstableOrOccluded
        }

        if (changed.isNotEmpty()) {
            val legal1 = currentBoard.generateLegalMoves()
            var bestMove: ChessMove? = null
            var bestScore = Float.NEGATIVE_INFINITY
            var secondMove: ChessMove? = null
            var secondScore = Float.NEGATIVE_INFINITY

            for (m in legal1) {
                val score = scoreSingleMove(currentBoard, m, committed, frame, sqDiff, lumaShift, changed)
                if (score > bestScore) {
                    secondScore = bestScore
                    secondMove = bestMove
                    bestScore = score
                    bestMove = m
                } else if (score > secondScore) {
                    secondScore = score
                    secondMove = m
                }
            }

            val isPromotionTie = bestMove != null && secondMove != null &&
                bestMove.from == secondMove.from && bestMove.to == secondMove.to
            val marginOk = isPromotionTie || (bestScore - secondScore) >= 0.35f

            if (bestMove != null && bestScore >= MIN_SINGLE_MOVE_SCORE && marginOk) {
                lastCommittedFrame = frame
                stableCount = 0
                desyncStableCount = 0
                return VisionResult.MovesDetected(listOf(bestMove), bestScore)
            }

            if (changed.size in 2..12) {
                val twoPly = searchBestTwoPly(currentBoard, legal1, frame, sqDiff, lumaShift, changed)
                if (twoPly != null) {
                    lastCommittedFrame = frame
                    stableCount = 0
                    desyncStableCount = 0
                    return VisionResult.MovesDetected(twoPly.first, twoPly.second)
                }
            }
        }

        // Auto-recovery gate: if the live board physically disagrees with currentBoard
        // on 2..14 squares for 5 consecutive stable frames (~2.2s), trigger recovery.
        var mismatches = 0
        var emptiedMismatches = 0
        for (sq in 0..63) {
            val expectedPiece = currentBoard.board[sq]
            val expectedBucket = when {
                expectedPiece == '.' -> 0
                expectedPiece.isUpperCase() -> 1
                else -> 2
            }
            val actualOcc = isSquareOccupied(sq, frame.squares[sq])
            val actualBucket = when {
                !actualOcc -> 0
                looksLikeWhitePiece(sq, frame.squares[sq]) -> 1
                else -> 2
            }
            if (expectedBucket != actualBucket) {
                mismatches++
                if (expectedBucket != 0 && actualBucket == 0) {
                    emptiedMismatches++
                }
            }
        }

        if (mismatches in 2..14 && emptiedMismatches >= 1) {
            desyncStableCount++
            if (desyncStableCount >= DESYNC_RECOVERY_FRAMES) {
                desyncStableCount = 0
                val scanned = rescanBoardFromFrame(currentBoard, frame)
                return VisionResult.Desynced(scanned)
            }
        } else {
            desyncStableCount = 0
        }

        return VisionResult.NoChange
    }

    private fun scoreSingleMove(
        board: ChessBoard,
        move: ChessMove,
        committed: BoardFrame,
        curr: BoardFrame,
        sqDiff: FloatArray,
        lumaShift: FloatArray,
        changed: List<Int>
    ): Float {
        // Hard occupancy gate: source must be empty and destination must be occupied
        if (isSquareOccupied(move.from, curr.squares[move.from])) return Float.NEGATIVE_INFINITY
        if (!isSquareOccupied(move.to, curr.squares[move.to])) return Float.NEGATIVE_INFINITY

        val fromEdgeChanged = sqDiff[move.from] > changeThreshold(move.from)
        val fromLumaChanged = lumaShift[move.from] > captureLumaThreshold(move.from)
        if (!fromEdgeChanged && !fromLumaChanged) return Float.NEGATIVE_INFINITY

        val movedPiece = move.promotion ?: board.board[move.from]
        val moverIsWhite = movedPiece.isUpperCase()
        val destLooksWhite = looksLikeWhitePiece(move.to, curr.squares[move.to])
        val prevDestLooksWhite = looksLikeWhitePiece(move.to, committed.squares[move.to])

        val isCapture = board.board[move.to] != '.' || move.isEnPassant
        val toEdgeChanged = sqDiff[move.to] > changeThreshold(move.to)
        val toColorShifted = lumaShift[move.to] > captureLumaThreshold(move.to)
        val toColorFlipped = destLooksWhite == moverIsWhite && prevDestLooksWhite != moverIsWhite

        // Quiet moves require edge change on destination.
        // Captures never hard-reject on low edge diff because Queen-takes-Queen has near-identical outlines.
        if (!isCapture && !toEdgeChanged) return Float.NEGATIVE_INFINITY

        val expected = HashSet<Int>(4)
        expected.add(move.from)
        expected.add(move.to)
        addSpecialMoveSquares(board, move, expected)

        var score = 0f
        score += 3.0f + (sqDiff[move.from] * 0.06f).coerceAtMost(1.5f)
        score += if (isCapture) {
            val toSignal = max(sqDiff[move.to], lumaShift[move.to] * 0.25f)
            val bonus = if (toEdgeChanged || toColorShifted || toColorFlipped) 2.8f else 1.2f
            bonus + (toSignal * 0.06f).coerceAtMost(1.5f)
        } else {
            3.0f + (sqDiff[move.to] * 0.06f).coerceAtMost(1.5f)
        }

        score += if (destLooksWhite == moverIsWhite) 2.2f else -2.2f

        val tmpl = pieceTemplates[movedPiece]
        if (tmpl != null) {
            score += cosineSimilarity(curr.squares[move.to].edgeGrid, tmpl) * 2.0f
        }

        if (move.promotion == 'Q' || move.promotion == 'q') {
            score += 0.30f
        }

        if (move.isEnPassant) {
            val capSq = if (board.whiteToMove) move.to + 8 else move.to - 8
            if (isSquareOccupied(capSq, curr.squares[capSq])) return Float.NEGATIVE_INFINITY
            score += if (sqDiff[capSq] > changeThreshold(capSq)) 2.2f else -2.2f
        }

        if (move.isCastleKing || move.isCastleQueen) {
            val rookFrom = castleRookFrom(board.whiteToMove, move.isCastleKing)
            val rookTo = castleRookTo(board.whiteToMove, move.isCastleKing)
            if (isSquareOccupied(rookFrom, curr.squares[rookFrom])) return Float.NEGATIVE_INFINITY
            if (!isSquareOccupied(rookTo, curr.squares[rookTo])) return Float.NEGATIVE_INFINITY
            score += if (sqDiff[rookFrom] > changeThreshold(rookFrom)) 2.0f else -2.0f
            score += if (sqDiff[rookTo] > changeThreshold(rookTo)) 2.0f else -2.0f
        }

        for (sq in changed) {
            if (sq !in expected) {
                val expectedOcc = board.board[sq] != '.'
                val actualOcc = isSquareOccupied(sq, curr.squares[sq])
                score -= if (expectedOcc == actualOcc) 0.30f else 2.50f
            }
        }
        return score
    }

    private fun searchBestTwoPly(
        board: ChessBoard,
        legal1: List<ChessMove>,
        curr: BoardFrame,
        sqDiff: FloatArray,
        lumaShift: FloatArray,
        changed: List<Int>
    ): Pair<List<ChessMove>, Float>? {
        val changedSet = changed.toHashSet()
        val cand1 = legal1.filter { it.from in changedSet }

        var bestPair: List<ChessMove>? = null
        var bestScore = Float.NEGATIVE_INFINITY
        var bestThreshold = 5.6f
        var secondScore = Float.NEGATIVE_INFINITY

        for (m1 in cand1) {
            val b1 = board.makeMove(m1)
            val legal2 = b1.generateLegalMoves().filter { it.from in changedSet || it.to in changedSet }
            for (m2 in legal2) {
                val b2 = b1.makeMove(m2)
                val touched = HashSet<Int>(8)
                touched.add(m1.from)
                touched.add(m1.to)
                touched.add(m2.from)
                touched.add(m2.to)
                addSpecialMoveSquares(board, m1, touched)
                addSpecialMoveSquares(b1, m2, touched)

                var valid = true
                var score = 0f

                for (sq in touched) {
                    val beforeOcc = board.board[sq] != '.'
                    val afterPiece = b2.board[sq]
                    val afterOcc = afterPiece != '.'
                    val actualOcc = isSquareOccupied(sq, curr.squares[sq])
                    if (afterOcc != actualOcc) {
                        valid = false
                        break
                    }

                    if (beforeOcc != afterOcc) {
                        if (sqDiff[sq] <= changeThreshold(sq) && lumaShift[sq] <= captureLumaThreshold(sq)) {
                            valid = false
                            break
                        }
                        score += 2.4f
                    } else if (afterOcc) {
                        val looksWhite = looksLikeWhitePiece(sq, curr.squares[sq])
                        score += if (looksWhite == afterPiece.isUpperCase()) 1.8f else -1.8f
                        if (sqDiff[sq] > changeThreshold(sq) * 0.6f || lumaShift[sq] > captureLumaThreshold(sq)) {
                            score += 0.8f
                        }
                    }

                    if (afterOcc && beforeOcc != afterOcc) {
                        val looksWhite = looksLikeWhitePiece(sq, curr.squares[sq])
                        score += if (looksWhite == afterPiece.isUpperCase()) 1.2f else -1.4f
                    }
                }
                if (!valid) continue

                for (sq in changed) {
                    if (sq !in touched) {
                        val expectedOcc = b2.board[sq] != '.'
                        val actualOcc = isSquareOccupied(sq, curr.squares[sq])
                        score -= if (expectedOcc == actualOcc) 0.30f else 2.50f
                    }
                }

                if (score > bestScore) {
                    secondScore = bestScore
                    bestScore = score
                    bestPair = listOf(m1, m2)
                    bestThreshold = if (touched.size <= 3) 4.4f else 5.6f
                } else if (score > secondScore) {
                    secondScore = score
                }
            }
        }

        val marginOk = (bestScore - secondScore) >= 0.35f
        return if (bestPair != null && bestScore >= bestThreshold && marginOk) {
            bestPair to bestScore
        } else {
            null
        }
    }

    private fun enforceSingleKing(
        rebuilt: CharArray,
        prevBoard: ChessBoard,
        frame: BoardFrame,
        kingChar: Char
    ) {
        val kingSquares = (0..63).filter { rebuilt[it] == kingChar }
        if (kingSquares.size == 1) return

        val tmpl = pieceTemplates[kingChar]
        if (kingSquares.size > 1) {
            val bestSq = kingSquares.maxByOrNull { sq ->
                if (tmpl != null) cosineSimilarity(frame.squares[sq].edgeGrid, tmpl) else 0f
            } ?: kingSquares.first()
            val fallback = if (kingChar.isUpperCase()) 'Q' else 'q'
            for (sq in kingSquares) {
                if (sq != bestSq) rebuilt[sq] = fallback
            }
        } else {
            val prevSq = prevBoard.board.indexOfFirst { it == kingChar }
            if (prevSq in 0..63 && isSquareOccupied(prevSq, frame.squares[prevSq])) {
                rebuilt[prevSq] = kingChar
            } else {
                val sameColor = (0..63).filter {
                    rebuilt[it] != '.' && rebuilt[it].isUpperCase() == kingChar.isUpperCase()
                }
                val bestSq = sameColor.maxByOrNull { sq ->
                    if (tmpl != null) cosineSimilarity(frame.squares[sq].edgeGrid, tmpl) else 0f
                } ?: prevSq.coerceIn(0, 63)
                rebuilt[bestSq] = kingChar
            }
        }
    }

    private fun addSpecialMoveSquares(board: ChessBoard, move: ChessMove, target: MutableSet<Int>) {
        if (move.isEnPassant) {
            val capSq = if (board.whiteToMove) move.to + 8 else move.to - 8
            target.add(capSq)
        }
        if (move.isCastleKing || move.isCastleQueen) {
            target.add(castleRookFrom(board.whiteToMove, move.isCastleKing))
            target.add(castleRookTo(board.whiteToMove, move.isCastleKing))
        }
    }

    private fun castleRookFrom(whiteToMove: Boolean, isKingSide: Boolean): Int = when {
        isKingSide && whiteToMove -> 63
        !isKingSide && whiteToMove -> 56
        isKingSide -> 7
        else -> 0
    }

    private fun castleRookTo(whiteToMove: Boolean, isKingSide: Boolean): Int = when {
        isKingSide && whiteToMove -> 61
        !isKingSide && whiteToMove -> 59
        isKingSide -> 5
        else -> 3
    }

    private fun isLightSquare(sq: Int): Boolean = ((sq / 8) + (sq % 8)) % 2 == 0

    private fun isSquareOccupied(sq: Int, feat: SquareFeature): Boolean {
        val threshold = if (isLightSquare(sq)) lightOccThreshold else darkOccThreshold
        return feat.edgeEnergy >= threshold
    }

    private fun changeThreshold(sq: Int): Float =
        if (isLightSquare(sq)) lightChangeThreshold else darkChangeThreshold

    private fun looksLikeWhitePiece(sq: Int, feat: SquareFeature): Boolean {
        val midpoint = if (isLightSquare(sq)) {
            (whiteOnLightLuma + blackOnLightLuma) * 0.5f
        } else {
            (whiteOnDarkLuma + blackOnDarkLuma) * 0.5f
        }
        return feat.centerLuma >= midpoint
    }

    private fun captureLumaThreshold(sq: Int): Float {
        val spread = if (isLightSquare(sq)) {
            abs(whiteOnLightLuma - blackOnLightLuma)
        } else {
            abs(whiteOnDarkLuma - blackOnDarkLuma)
        }
        return (spread * 0.16f).coerceIn(10f, 26f)
    }

    private fun meanEdgeDiff(a: BoardFrame, b: BoardFrame): Float {
        var total = 0f
        for (sq in 0..63) total += interiorEdgeDiff(a.squares[sq].edgeGrid, b.squares[sq].edgeGrid)
        return total / 64f
    }

    private fun interiorEdgeDiff(a: FloatArray, b: FloatArray): Float {
        var sum = 0f
        for (gy in 1 until GRID - 1) {
            val row = gy * GRID
            for (gx in 1 until GRID - 1) {
                val i = row + gx
                sum += abs(a[i] - b[i])
            }
        }
        val interiorCount = (GRID - 2) * (GRID - 2)
        return sum / interiorCount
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
        private const val MOTION_THRESHOLD = 5.2f
        private const val MIN_SINGLE_MOVE_SCORE = 4.2f
        private const val DESYNC_RECOVERY_FRAMES = 5
    }
}
