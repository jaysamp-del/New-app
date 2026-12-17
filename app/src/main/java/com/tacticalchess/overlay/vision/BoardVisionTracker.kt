package com.tacticalchess.overlay.vision

import com.tacticalchess.overlay.chess.ChessBoard
import com.tacticalchess.overlay.chess.ChessMove
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class SquareFeature(
    val edgeGrid: FloatArray,
    val fgMask: FloatArray,
    val edgeEnergy: Float,
    val fgRatio: Float,
    val coreLuma: Float,
    val bgR: Float = 128f,
    val bgG: Float = 128f,
    val bgB: Float = 128f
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

class BoardVisionTracker(
    private val diagnosticLogger: ((String) -> Unit)? = null
) {

    private var calibratedBoardLuma: Float = 128f
    private var lightOccThreshold: Float = 10f
    private var darkOccThreshold: Float = 10f
    private var fgOccThreshold: Float = 0.14f
    private var lightChangeThreshold: Float = 3.6f
    private var darkChangeThreshold: Float = 3.2f

    private var whiteOnLightCore: Float = 230f
    private var blackOnLightCore: Float = 65f
    private var whiteOnDarkCore: Float = 225f
    private var blackOnDarkCore: Float = 65f

    private var pieceEdgeTemplates: MutableMap<Char, FloatArray> = HashMap()
    private var pieceFgTemplates: MutableMap<Char, FloatArray> = HashMap()
    private var lastCommittedFrame: BoardFrame? = null
    private var lastRawFrame: BoardFrame? = null
    private var stableCount: Int = 0
    private var desyncStableCount: Int = 0
    var isCalibrated: Boolean = false
        private set

    fun reset() {
        pieceEdgeTemplates.clear()
        pieceFgTemplates.clear()
        lastCommittedFrame = null
        lastRawFrame = null
        stableCount = 0
        desyncStableCount = 0
        isCalibrated = false
    }

    /**
     * Anchors the tracker's committed baseline to [frame] without discarding piece templates
     * or thresholds (used after manual Undo or clean Refresh).
     */
    fun commitFrame(frame: BoardFrame?) {
        if (frame != null) {
            lastCommittedFrame = frame
            lastRawFrame = frame
        }
        stableCount = 0
        desyncStableCount = 0
    }

    fun extractBoardFrame(
        pixels: ByteArray,
        imgW: Int,
        imgH: Int,
        pixelStride: Int,
        rowStride: Int,
        cal: BoardCalibration
    ): BoardFrame = extractBoardFrame(
        buffer = ByteBuffer.wrap(pixels),
        imgW = imgW,
        imgH = imgH,
        pixelStride = pixelStride,
        rowStride = rowStride,
        cal = cal
    )

    fun extractBoardFrame(
        buffer: ByteBuffer,
        imgW: Int,
        imgH: Int,
        pixelStride: Int,
        rowStride: Int,
        cal: BoardCalibration
    ): BoardFrame {
        val bx = (cal.leftNorm * imgW).toInt().coerceIn(0, max(0, imgW - 8))
        val by = (cal.topNorm * imgH).toInt().coerceIn(0, max(0, imgH - 8))
        val bw = ((cal.rightNorm - cal.leftNorm) * imgW).toInt().coerceIn(8, max(8, imgW - bx))
        val bh = ((cal.bottomNorm - cal.topNorm) * imgH).toInt().coerceIn(8, max(8, imgH - by))

        val sqW = bw / 8f
        val sqH = bh / 8f
        val rawR = Array(64) { FloatArray(GRID * GRID) }
        val rawG = Array(64) { FloatArray(GRID * GRID) }
        val rawB = Array(64) { FloatArray(GRID * GRID) }
        val bgRs = FloatArray(64)
        val bgGs = FloatArray(64)
        val bgBs = FloatArray(64)
        var totalBoardLuma = 0f

        val cornerR = FloatArray(BG_CORNER_COORDS.size)
        val cornerG = FloatArray(BG_CORNER_COORDS.size)
        val cornerB = FloatArray(BG_CORNER_COORDS.size)
        val bufLimit = buffer.limit()

        for (screenRow in 0..7) {
            for (screenCol in 0..7) {
                val sqIndex = if (cal.playerIsWhite) {
                    screenRow * 8 + screenCol
                } else {
                    (7 - screenRow) * 8 + (7 - screenCol)
                }

                val sqLeft = bx + screenCol * sqW
                val sqTop = by + screenRow * sqH

                // Sample 12 perimeter corner points strictly inside [18%..82%] to find the square's
                // exact local background color (automatically tracks yellow/red highlights & themes).
                for (k in BG_CORNER_COORDS.indices) {
                    val c = BG_CORNER_COORDS[k]
                    val px = (sqLeft + sqW * c[0]).toInt().coerceIn(0, imgW - 1)
                    val py = (sqTop + sqH * c[1]).toInt().coerceIn(0, imgH - 1)
                    val idx = py * rowStride + px * pixelStride
                    if (idx + 2 < bufLimit) {
                        cornerR[k] = (buffer.get(idx).toInt() and 0xFF).toFloat()
                        cornerG[k] = (buffer.get(idx + 1).toInt() and 0xFF).toFloat()
                        cornerB[k] = (buffer.get(idx + 2).toInt() and 0xFF).toFloat()
                    } else {
                        cornerR[k] = 128f
                        cornerG[k] = 128f
                        cornerB[k] = 128f
                    }
                }
                cornerR.sort()
                cornerG.sort()
                cornerB.sort()
                bgRs[sqIndex] = (cornerR[5] + cornerR[6]) * 0.5f
                bgGs[sqIndex] = (cornerG[5] + cornerG[6]) * 0.5f
                bgBs[sqIndex] = (cornerB[5] + cornerB[6]) * 0.5f

                // Sample strictly the inner 60% [20%..80%] so outer-15% overlay rims/tags
                // and Chess.com rank/file labels never interfere.
                val x0 = sqLeft + sqW * 0.20f
                val y0 = sqTop + sqH * 0.20f
                val stepX = (sqW * 0.60f) / GRID
                val stepY = (sqH * 0.60f) / GRID

                val rArr = rawR[sqIndex]
                val gArr = rawG[sqIndex]
                val bArr = rawB[sqIndex]
                var sqLumaSum = 0f
                for (gy in 0 until GRID) {
                    val py = (y0 + (gy + 0.5f) * stepY).toInt().coerceIn(0, imgH - 1)
                    val rowOff = py * rowStride
                    for (gx in 0 until GRID) {
                        val px = (x0 + (gx + 0.5f) * stepX).toInt().coerceIn(0, imgW - 1)
                        val idx = rowOff + px * pixelStride
                        val r: Float
                        val g: Float
                        val b: Float
                        if (idx + 2 < bufLimit) {
                            r = (buffer.get(idx).toInt() and 0xFF).toFloat()
                            g = (buffer.get(idx + 1).toInt() and 0xFF).toFloat()
                            b = (buffer.get(idx + 2).toInt() and 0xFF).toFloat()
                        } else {
                            r = 128f
                            g = 128f
                            b = 128f
                        }
                        val cell = gy * GRID + gx
                        rArr[cell] = r
                        gArr[cell] = g
                        bArr[cell] = b
                        sqLumaSum += 0.299f * r + 0.587f * g + 0.114f * b
                    }
                }
                totalBoardLuma += sqLumaSum / (GRID * GRID)
            }
        }

        val meanBoardLuma = (totalBoardLuma / 64f).coerceAtLeast(10f)
        // Only apply global brightness gain if screen dimming actually changed significantly;
        // ignore tiny shifts from 2 highlighted squares so unchanged squares stay rock-steady.
        val gain = if (isCalibrated && abs(calibratedBoardLuma - meanBoardLuma) > 10f) {
            (calibratedBoardLuma / meanBoardLuma).coerceIn(0.70f, 1.45f)
        } else {
            1.0f
        }

        val features = Array(64) { sq ->
            val rArr = rawR[sq]
            val gArr = rawG[sq]
            val bArr = rawB[sq]
            var bgR = bgRs[sq]
            var bgG = bgGs[sq]
            var bgB = bgBs[sq]

            if (gain != 1.0f) {
                for (i in rArr.indices) {
                    rArr[i] = (rArr[i] * gain).coerceIn(0f, 255f)
                    gArr[i] = (gArr[i] * gain).coerceIn(0f, 255f)
                    bArr[i] = (bArr[i] * gain).coerceIn(0f, 255f)
                }
                bgR = (bgR * gain).coerceIn(0f, 255f)
                bgG = (bgG * gain).coerceIn(0f, 255f)
                bgB = (bgB * gain).coerceIn(0f, 255f)
            }

            // 1. Local-background RGB foreground segmentation
            val fgMask = FloatArray(GRID * GRID)
            val isFg = BooleanArray(GRID * GRID)
            val rowMinFgX = IntArray(GRID) { GRID }
            val rowMaxFgX = IntArray(GRID) { -1 }
            var fgCount = 0

            for (gy in 0 until GRID) {
                val row = gy * GRID
                for (gx in 0 until GRID) {
                    val i = row + gx
                    val dr = rArr[i] - bgR
                    val dg = gArr[i] - bgG
                    val db = bArr[i] - bgB
                    val dist = sqrt((dr * dr + dg * dg + db * db) / 3f)
                    fgMask[i] = (dist / 80f).coerceIn(0f, 1f)
                    if (dist >= FG_DIST_THRESHOLD) {
                        isFg[i] = true
                        fgCount++
                        if (gx < rowMinFgX[gy]) rowMinFgX[gy] = gx
                        if (gx > rowMaxFgX[gy]) rowMaxFgX[gy] = gx
                    }
                }
            }
            val fgRatio = fgCount.toFloat() / (GRID * GRID)

            // 2. Highlight-proof piece color luma:
            // Collect ONLY foreground pixels inside the inner 10x10 region (completely ignoring
            // yellow/green/cream background pixels). Only if the square background itself is
            // nearly pure white (e.g. Icy White #FAFAFA where white piece interior matches bg),
            // include bright-neutral pixels strictly enclosed horizontally between the left and
            // right foreground outline edges on the SAME scanline.
            val bgMin = min(bgR, min(bgG, bgB))
            val bgMax = max(bgR, max(bgG, bgB))
            val isNearWhiteBg = bgMin > 225f && (bgMax - bgMin) < 18f

            val bodyLumas = FloatArray(100)
            var bodyCount = 0
            for (gy in 1 until GRID - 1) {
                val row = gy * GRID
                val rMin = rowMinFgX[gy]
                val rMax = rowMaxFgX[gy]
                val hasRowSpan = isNearWhiteBg && rMax - rMin >= 2
                for (gx in 1 until GRID - 1) {
                    val i = row + gx
                    val r = rArr[i]
                    val g = gArr[i]
                    val b = bArr[i]
                    val yVal = 0.299f * r + 0.587f * g + 0.114f * b
                    val chroma = max(r, max(g, b)) - min(r, min(g, b))
                    val insideWhiteOutline = hasRowSpan &&
                        gx in (rMin + 1) until rMax &&
                        chroma < 35f &&
                        yVal > 195f
                    if (isFg[i] || insideWhiteOutline) {
                        bodyLumas[bodyCount++] = yVal
                    }
                }
            }

            val pieceCoreLuma = if (bodyCount >= 4) {
                bodyLumas.sort(0, bodyCount)
                // 60th percentile of foreground pixels:
                // White pieces (~25% outline, ~75% white body) -> ~230-255
                // Black pieces (~85% dark body, ~15% AA/specular) -> ~45-100
                // Yellow highlight background pixels have dist ~0 and high chroma -> excluded!
                val idx60 = ((bodyCount - 1) * 0.60f).toInt().coerceIn(0, bodyCount - 1)
                bodyLumas[idx60]
            } else {
                0.299f * bgR + 0.587f * bgG + 0.114f * bgB
            }

            // 3. RGB vector gradient magnitude (preserves full color contrast, e.g. white piece on yellow square)
            val edge = FloatArray(GRID * GRID)
            var edgeSum = 0f
            for (gy in 1 until GRID - 1) {
                val row = gy * GRID
                val prevRow = (gy - 1) * GRID
                val nextRow = (gy + 1) * GRID
                for (gx in 1 until GRID - 1) {
                    val dRx = rArr[row + gx + 1] - rArr[row + gx - 1]
                    val dGx = gArr[row + gx + 1] - gArr[row + gx - 1]
                    val dBx = bArr[row + gx + 1] - bArr[row + gx - 1]
                    val dRy = rArr[nextRow + gx] - rArr[prevRow + gx]
                    val dGy = gArr[nextRow + gx] - gArr[prevRow + gx]
                    val dBy = bArr[nextRow + gx] - bArr[prevRow + gx]
                    val gradXSq = (dRx * dRx + dGx * dGx + dBx * dBx) / 3f
                    val gradYSq = (dRy * dRy + dGy * dGy + dBy * dBy) / 3f
                    val mag = sqrt(gradXSq + gradYSq)
                    edge[row + gx] = mag
                    edgeSum += mag
                }
            }
            val interiorCount = (GRID - 2) * (GRID - 2)
            SquareFeature(
                edgeGrid = edge,
                fgMask = fgMask,
                edgeEnergy = edgeSum / interiorCount,
                fgRatio = fgRatio,
                coreLuma = pieceCoreLuma,
                bgR = bgR,
                bgG = bgG,
                bgB = bgB
            )
        }
        return BoardFrame(features, meanBoardLuma)
    }

    fun calibrateFromBoard(board: ChessBoard, frame: BoardFrame) {
        pieceEdgeTemplates.clear()
        pieceFgTemplates.clear()
        val counts = HashMap<Char, Int>()

        var eLightSum = 0f; var eLightCnt = 0; var eLightMax = 0f
        var eDarkSum = 0f; var eDarkCnt = 0; var eDarkMax = 0f
        var oLightSum = 0f; var oLightCnt = 0; var oLightMin = Float.MAX_VALUE
        var oDarkSum = 0f; var oDarkCnt = 0; var oDarkMin = Float.MAX_VALUE

        var eFgMax = 0f; var oFgMin = Float.MAX_VALUE

        var wLightSum = 0f; var wLightCnt = 0
        var bLightSum = 0f; var bLightCnt = 0
        var wDarkSum = 0f; var wDarkCnt = 0
        var bDarkSum = 0f; var bDarkCnt = 0

        for (sq in 0..63) {
            val p = board.board[sq]
            val feat = frame.squares[sq]
            val light = isLightSquare(sq)
            if (p == '.') {
                eFgMax = max(eFgMax, feat.fgRatio)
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
                oFgMin = min(oFgMin, feat.fgRatio)
                if (light) {
                    oLightSum += feat.edgeEnergy
                    oLightMin = min(oLightMin, feat.edgeEnergy)
                    oLightCnt++
                    if (p.isUpperCase()) { wLightSum += feat.coreLuma; wLightCnt++ }
                    else { bLightSum += feat.coreLuma; bLightCnt++ }
                } else {
                    oDarkSum += feat.edgeEnergy
                    oDarkMin = min(oDarkMin, feat.edgeEnergy)
                    oDarkCnt++
                    if (p.isUpperCase()) { wDarkSum += feat.coreLuma; wDarkCnt++ }
                    else { bDarkSum += feat.coreLuma; bDarkCnt++ }
                }

                val edgeAcc = pieceEdgeTemplates.getOrPut(p) { FloatArray(GRID * GRID) }
                val fgAcc = pieceFgTemplates.getOrPut(p) { FloatArray(GRID * GRID) }
                for (i in edgeAcc.indices) {
                    edgeAcc[i] += feat.edgeGrid[i]
                    fgAcc[i] += feat.fgMask[i]
                }
                counts[p] = (counts[p] ?: 0) + 1
            }
        }
        for ((p, acc) in pieceEdgeTemplates) {
            val c = (counts[p] ?: 1).toFloat()
            val fgAcc = pieceFgTemplates[p]
            for (i in acc.indices) {
                acc[i] /= c
                if (fgAcc != null) fgAcc[i] /= c
            }
        }

        val eLightMean = if (eLightCnt > 0) eLightSum / eLightCnt else 3f
        val eDarkMean = if (eDarkCnt > 0) eDarkSum / eDarkCnt else 3f
        val oLightMean = if (oLightCnt > 0) oLightSum / oLightCnt else 26f
        val oDarkMean = if (oDarkCnt > 0) oDarkSum / oDarkCnt else 26f

        // Clean midpoint between empty max and occupied min (fallback to mean interpolation if noisy)
        lightOccThreshold = if (eLightCnt > 0 && oLightCnt > 0 && oLightMin > eLightMax + 1.5f) {
            eLightMax + (oLightMin - eLightMax) * 0.42f
        } else {
            (eLightMean + (oLightMean - eLightMean) * 0.38f).coerceAtLeast(5.5f)
        }

        darkOccThreshold = if (eDarkCnt > 0 && oDarkCnt > 0 && oDarkMin > eDarkMax + 1.5f) {
            eDarkMax + (oDarkMin - eDarkMax) * 0.42f
        } else {
            (eDarkMean + (oDarkMean - eDarkMean) * 0.38f).coerceAtLeast(5.5f)
        }

        fgOccThreshold = if (oFgMin < Float.MAX_VALUE && oFgMin > eFgMax + 0.04f) {
            (eFgMax + (oFgMin - eFgMax) * 0.40f).coerceIn(0.09f, 0.24f)
        } else {
            0.14f
        }

        lightChangeThreshold = ((lightOccThreshold - eLightMean) * 0.38f).coerceIn(2.2f, 5.2f)
        darkChangeThreshold = ((darkOccThreshold - eDarkMean) * 0.38f).coerceIn(2.2f, 5.2f)

        val calWL = if (wLightCnt > 0) wLightSum / wLightCnt else 230f
        val calBL = if (bLightCnt > 0) bLightSum / bLightCnt else 65f
        val calWD = if (wDarkCnt > 0) wDarkSum / wDarkCnt else 225f
        val calBD = if (bDarkCnt > 0) bDarkSum / bDarkCnt else 65f

        // Guard against inverted calibration if calibrated while the board wasn't visible yet
        if (calWL > calBL + 25f) {
            whiteOnLightCore = calWL
            blackOnLightCore = calBL
        } else {
            whiteOnLightCore = 230f
            blackOnLightCore = 65f
            logDiag("WARN: Light-square piece luma separation low (W=$calWL, B=$calBL); using safe defaults")
        }
        if (calWD > calBD + 25f) {
            whiteOnDarkCore = calWD
            blackOnDarkCore = calBD
        } else {
            whiteOnDarkCore = 225f
            blackOnDarkCore = 65f
            logDiag("WARN: Dark-square piece luma separation low (W=$calWD, B=$calBD); using safe defaults")
        }

        calibratedBoardLuma = frame.meanBoardLuma
        lastCommittedFrame = frame
        lastRawFrame = frame
        stableCount = 0
        desyncStableCount = 0
        isCalibrated = true

        logDiag(
            String.format(
                Locale.US,
                "CALIBRATED: meanLuma=%.1f occ(L=%.1f [eMax=%.1f oMin=%.1f], D=%.1f [eMax=%.1f oMin=%.1f]) " +
                    "fgOcc=%.2f chg(L=%.1f, D=%.1f) coreL(W=%.1f, B=%.1f) coreD(W=%.1f, B=%.1f)",
                calibratedBoardLuma,
                lightOccThreshold, eLightMax, if (oLightCnt > 0) oLightMin else 0f,
                darkOccThreshold, eDarkMax, if (oDarkCnt > 0) oDarkMin else 0f,
                fgOccThreshold,
                lightChangeThreshold, darkChangeThreshold,
                whiteOnLightCore, blackOnLightCore,
                whiteOnDarkCore, blackOnDarkCore
            )
        )
        logDiag(formatBoardDiagnostics(board, frame, "CALIBRATION"))
    }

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

            if (prevPiece != '.' && prevPiece.isUpperCase() == isWhitePiece && prevCommitted != null) {
                val edgeShift = interiorEdgeDiff(prevCommitted.squares[sq].edgeGrid, feat.edgeGrid)
                if (edgeShift <= changeThreshold(sq)) {
                    rebuilt[sq] = prevPiece
                    continue
                }
            }

            val candidates = pieceEdgeTemplates.entries.filter { (piece, _) ->
                if (isWhitePiece) piece.isUpperCase() else piece.isLowerCase()
            }

            var bestPiece = prevPiece.takeIf {
                it != '.' && (it.isUpperCase() == isWhitePiece)
            } ?: if (isWhitePiece) 'P' else 'p'

            var bestSim = -1f
            for ((piece, edgeTmpl) in candidates) {
                val fgTmpl = pieceFgTemplates[piece]
                val edgeSim = cosineSimilarity(feat.edgeGrid, edgeTmpl)
                val fgSim = if (fgTmpl != null) cosineSimilarity(feat.fgMask, fgTmpl) else edgeSim
                val sim = edgeSim * 0.65f + fgSim * 0.35f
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

        logDiag(formatBoardDiagnostics(currentBoard, frame, "RESCAN"))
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
            val maxSquareMotion = maxSquareEdgeDiff(prevRaw, frame)
            if (maxSquareMotion > SQUARE_MOTION_THRESHOLD) {
                stableCount = 0
                desyncStableCount = 0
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
            interiorEdgeDiff(committed.squares[sq].edgeGrid, frame.squares[sq].edgeGrid)
        }
        val coreShift = FloatArray(64) { sq ->
            abs(committed.squares[sq].coreLuma - frame.squares[sq].coreLuma)
        }

        // Detect ALL squares that changed by edge, occupancy flip, OR piece color flip
        // (catches identical-silhouette captures such as Qxd8 even when edge diff is tiny).
        val changed = ArrayList<Int>(8)
        for (sq in 0..63) {
            val edgeChanged = sqDiff[sq] > changeThreshold(sq)
            val prevOcc = isSquareOccupied(sq, committed.squares[sq])
            val currOcc = isSquareOccupied(sq, frame.squares[sq])
            val occFlipped = prevOcc != currOcc
            val colorFlipped = prevOcc && currOcc && (
                coreShift[sq] > captureCoreThreshold(sq) ||
                    looksLikeWhitePiece(sq, committed.squares[sq]) != looksLikeWhitePiece(sq, frame.squares[sq])
                )
            if (edgeChanged || occFlipped || colorFlipped) {
                changed.add(sq)
            }
        }

        if (changed.size > 20) {
            desyncStableCount = 0
            return VisionResult.UnstableOrOccluded
        }

        if (changed.isNotEmpty()) {
            val legal1 = currentBoard.generateLegalMoves()
            var bestMove: ChessMove? = null
            var bestScore = Float.NEGATIVE_INFINITY
            var bestUnexplained = 0
            var secondMove: ChessMove? = null
            var secondScore = Float.NEGATIVE_INFINITY

            for (m in legal1) {
                val (score, unexplained) = scoreSingleMove(currentBoard, m, committed, frame, sqDiff, coreShift, changed)
                if (score > bestScore) {
                    secondScore = bestScore
                    secondMove = bestMove
                    bestScore = score
                    bestMove = m
                    bestUnexplained = unexplained
                } else if (score > secondScore) {
                    secondScore = score
                    secondMove = m
                }
            }

            val isPromotionTie = bestMove != null && secondMove != null &&
                bestMove.from == secondMove.from && bestMove.to == secondMove.to
            val marginOk = isPromotionTie || (bestScore - secondScore) >= 0.35f
            val singleCandidateOk = bestMove != null && bestScore >= MIN_SINGLE_MOVE_SCORE && marginOk

            // Commit immediately only when 1-ply explains every occupancy/color change cleanly.
            if (singleCandidateOk && bestUnexplained == 0) {
                lastCommittedFrame = frame
                stableCount = 0
                desyncStableCount = 0
                logDiag(
                    String.format(
                        Locale.US,
                        "MOVE_1PLY: %s (score=%.2f, 2nd=%s %.2f, changed=%d)",
                        bestMove!!.toUci(), bestScore, secondMove?.toUci() ?: "-", secondScore, changed.size
                    )
                )
                return VisionResult.MovesDetected(listOf(bestMove), bestScore)
            }

            // Try 2-ply when 1-ply failed OR left an unexplained occupancy/color flip (e.g. fast bot reply or recapture).
            if (changed.size in 2..14) {
                val twoPly = searchBestTwoPly(currentBoard, legal1, committed, frame, sqDiff, coreShift, changed)
                if (twoPly != null) {
                    lastCommittedFrame = frame
                    stableCount = 0
                    desyncStableCount = 0
                    logDiag(
                        String.format(
                            Locale.US,
                            "MOVE_2PLY: %s (score=%.2f, changed=%d)",
                            twoPly.first.joinToString(" ") { it.toUci() }, twoPly.second, changed.size
                        )
                    )
                    return VisionResult.MovesDetected(twoPly.first, twoPly.second)
                }
            }

            // Fallback to 1-ply if only 1 minor unexplained square existed and no 2-ply sequence matched.
            if (singleCandidateOk && bestUnexplained <= 1) {
                lastCommittedFrame = frame
                stableCount = 0
                desyncStableCount = 0
                logDiag(
                    String.format(
                        Locale.US,
                        "MOVE_1PLY(1-noise): %s (score=%.2f, 2nd=%s %.2f, changed=%d)",
                        bestMove!!.toUci(), bestScore, secondMove?.toUci() ?: "-", secondScore, changed.size
                    )
                )
                return VisionResult.MovesDetected(listOf(bestMove), bestScore)
            }
        }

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
                logDiag("AUTO_DESYNC: mismatches=$mismatches emptied=$emptiedMismatches -> rescanning")
                val scanned = rescanBoardFromFrame(currentBoard, frame)
                return VisionResult.Desynced(scanned)
            }
        } else {
            desyncStableCount = 0
        }

        return VisionResult.NoChange
    }

    /**
     * Generates a compact per-square diagnostic dump for logcat / test debugging:
     * 8x8 occupancy+color grid plus detailed metrics for every mismatched square.
     */
    fun formatBoardDiagnostics(board: ChessBoard, frame: BoardFrame, tag: String): String {
        val sb = StringBuilder()
        sb.append("DIAG[").append(tag).append("] ")
            .append(if (board.whiteToMove) "WTM" else "BTM")
            .append(" meanLuma=").append(String.format(Locale.US, "%.1f", frame.meanBoardLuma))
            .append('\n')

        val mismatches = ArrayList<String>()
        for (r in 0..7) {
            sb.append(8 - r).append(": ")
            for (c in 0..7) {
                val sq = r * 8 + c
                val f = frame.squares[sq]
                val occ = isSquareOccupied(sq, f)
                val det = when {
                    !occ -> '.'
                    looksLikeWhitePiece(sq, f) -> 'W'
                    else -> 'B'
                }
                sb.append(det).append(' ')

                val exp = board.board[sq]
                val expChar = when {
                    exp == '.' -> '.'
                    exp.isUpperCase() -> 'W'
                    else -> 'B'
                }
                if (det != expChar) {
                    mismatches.add(
                        String.format(
                            Locale.US,
                            "%s(exp=%c det=%c edge=%.1f fg=%.2f core=%.1f bg=%.0f,%.0f,%.0f)",
                            ChessBoard.squareToAlgebraic(sq),
                            exp, det, f.edgeEnergy, f.fgRatio, f.coreLuma, f.bgR, f.bgG, f.bgB
                        )
                    )
                }
            }
            sb.append('\n')
        }
        sb.append("Mismatches(").append(mismatches.size).append("): ")
        if (mismatches.isEmpty()) {
            sb.append("NONE")
        } else {
            sb.append(mismatches.take(12).joinToString("; "))
        }
        return sb.toString()
    }

    private fun scoreSingleMove(
        board: ChessBoard,
        move: ChessMove,
        committed: BoardFrame,
        curr: BoardFrame,
        sqDiff: FloatArray,
        coreShift: FloatArray,
        changed: List<Int>
    ): Pair<Float, Int> {
        val invalid = Float.NEGATIVE_INFINITY to 99
        if (isSquareOccupied(move.from, curr.squares[move.from])) return invalid
        if (!isSquareOccupied(move.to, curr.squares[move.to])) return invalid

        val fromWasOcc = isSquareOccupied(move.from, committed.squares[move.from])
        val fromEdgeChanged = sqDiff[move.from] > changeThreshold(move.from)
        val fromCoreChanged = coreShift[move.from] > captureCoreThreshold(move.from)
        if (!fromWasOcc && !fromEdgeChanged && !fromCoreChanged) return invalid

        val movedPiece = move.promotion ?: board.board[move.from]
        val moverIsWhite = movedPiece.isUpperCase()
        val destLooksWhite = looksLikeWhitePiece(move.to, curr.squares[move.to])
        val prevDestLooksWhite = looksLikeWhitePiece(move.to, committed.squares[move.to])

        val isCapture = board.board[move.to] != '.' || move.isEnPassant
        val toEdgeChanged = sqDiff[move.to] > changeThreshold(move.to)
        val toColorShifted = coreShift[move.to] > captureCoreThreshold(move.to)
        val toColorFlipped = destLooksWhite == moverIsWhite && prevDestLooksWhite != moverIsWhite
        val toWasEmpty = !isSquareOccupied(move.to, committed.squares[move.to])

        if (!isCapture && !toEdgeChanged && !toWasEmpty) return invalid

        val expected = HashSet<Int>(4)
        expected.add(move.from)
        expected.add(move.to)
        addSpecialMoveSquares(board, move, expected)

        var score = 0f
        score += 3.0f + (sqDiff[move.from] * 0.06f).coerceAtMost(1.5f)
        score += if (isCapture) {
            val toSignal = max(sqDiff[move.to], coreShift[move.to] * 0.25f)
            val bonus = when {
                toColorFlipped -> 3.2f
                toEdgeChanged || toColorShifted -> 2.8f
                else -> 1.4f
            }
            bonus + (toSignal * 0.06f).coerceAtMost(1.5f)
        } else {
            3.0f + (sqDiff[move.to] * 0.06f).coerceAtMost(1.5f)
        }

        score += if (destLooksWhite == moverIsWhite) 2.2f else -2.2f

        val edgeTmpl = pieceEdgeTemplates[movedPiece]
        val fgTmpl = pieceFgTemplates[movedPiece]
        if (edgeTmpl != null) {
            val edgeSim = cosineSimilarity(curr.squares[move.to].edgeGrid, edgeTmpl)
            val fgSim = if (fgTmpl != null) cosineSimilarity(curr.squares[move.to].fgMask, fgTmpl) else edgeSim
            score += (edgeSim * 0.65f + fgSim * 0.35f) * 2.0f
        }

        if (move.promotion == 'Q' || move.promotion == 'q') {
            score += 0.30f
        }

        if (move.isEnPassant) {
            val capSq = if (board.whiteToMove) move.to + 8 else move.to - 8
            if (isSquareOccupied(capSq, curr.squares[capSq])) return invalid
            score += if (sqDiff[capSq] > changeThreshold(capSq) || isSquareOccupied(capSq, committed.squares[capSq])) 2.4f else -2.2f
        }

        if (move.isCastleKing || move.isCastleQueen) {
            val rookFrom = castleRookFrom(board.whiteToMove, move.isCastleKing)
            val rookTo = castleRookTo(board.whiteToMove, move.isCastleKing)
            if (isSquareOccupied(rookFrom, curr.squares[rookFrom])) return invalid
            if (!isSquareOccupied(rookTo, curr.squares[rookTo])) return invalid
            score += if (sqDiff[rookFrom] > changeThreshold(rookFrom)) 2.2f else -2.0f
            score += if (sqDiff[rookTo] > changeThreshold(rookTo)) 2.2f else -2.0f
        }

        var unexplainedHard = 0
        for (sq in changed) {
            if (sq !in expected) {
                val expectedPiece = board.board[sq]
                val expectedOcc = expectedPiece != '.'
                val actualOcc = isSquareOccupied(sq, curr.squares[sq])
                val colorOk = !expectedOcc || !actualOcc ||
                    (looksLikeWhitePiece(sq, curr.squares[sq]) == expectedPiece.isUpperCase())
                if (expectedOcc == actualOcc && colorOk) {
                    // Highlight turn-off on an unchanged piece incurs only a tiny penalty.
                    score -= 0.10f
                } else {
                    unexplainedHard++
                    score -= 2.50f
                }
            }
        }
        if (unexplainedHard >= 2) return invalid
        return score to unexplainedHard
    }

    private fun searchBestTwoPly(
        board: ChessBoard,
        legal1: List<ChessMove>,
        committed: BoardFrame,
        curr: BoardFrame,
        sqDiff: FloatArray,
        coreShift: FloatArray,
        changed: List<Int>
    ): Pair<List<ChessMove>, Float>? {
        val changedSet = changed.toHashSet()
        val cand1 = legal1.filter { it.from in changedSet || !isSquareOccupied(it.from, curr.squares[it.from]) }

        var bestPair: List<ChessMove>? = null
        var bestScore = Float.NEGATIVE_INFINITY
        var bestThreshold = 5.2f
        var secondPair: List<ChessMove>? = null
        var secondScore = Float.NEGATIVE_INFINITY

        for (m1 in cand1) {
            val b1 = board.makeMove(m1)
            val legal2 = b1.generateLegalMoves().filter {
                it.from in changedSet || it.to in changedSet || !isSquareOccupied(it.from, curr.squares[it.from])
            }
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
                    val beforePiece = board.board[sq]
                    val beforeOcc = beforePiece != '.'
                    val afterPiece = b2.board[sq]
                    val afterOcc = afterPiece != '.'
                    val actualOcc = isSquareOccupied(sq, curr.squares[sq])
                    if (afterOcc != actualOcc) {
                        valid = false
                        break
                    }

                    if (beforeOcc != afterOcc) {
                        val wasOcc = isSquareOccupied(sq, committed.squares[sq])
                        if (wasOcc == actualOcc &&
                            sqDiff[sq] <= changeThreshold(sq) &&
                            coreShift[sq] <= captureCoreThreshold(sq)
                        ) {
                            valid = false
                            break
                        }
                        score += 2.4f
                    } else if (afterOcc) {
                        val looksWhite = looksLikeWhitePiece(sq, curr.squares[sq])
                        score += if (looksWhite == afterPiece.isUpperCase()) 1.8f else -2.0f
                        if (sqDiff[sq] > changeThreshold(sq) * 0.6f ||
                            coreShift[sq] > captureCoreThreshold(sq) ||
                            looksWhite != looksLikeWhitePiece(sq, committed.squares[sq])
                        ) {
                            score += 0.9f
                        }
                    }

                    if (afterOcc && beforeOcc != afterOcc) {
                        val looksWhite = looksLikeWhitePiece(sq, curr.squares[sq])
                        score += if (looksWhite == afterPiece.isUpperCase()) 1.2f else -1.6f
                    }
                }
                if (!valid) continue

                if (m1.promotion == 'Q' || m1.promotion == 'q') score += 0.25f
                if (m2.promotion == 'Q' || m2.promotion == 'q') score += 0.25f

                for (sq in changed) {
                    if (sq !in touched) {
                        val expectedPiece = b2.board[sq]
                        val expectedOcc = expectedPiece != '.'
                        val actualOcc = isSquareOccupied(sq, curr.squares[sq])
                        val colorOk = !expectedOcc || !actualOcc ||
                            (looksLikeWhitePiece(sq, curr.squares[sq]) == expectedPiece.isUpperCase())
                        score -= if (expectedOcc == actualOcc && colorOk) 0.10f else 2.50f
                    }
                }

                val pair = listOf(m1, m2)
                if (score > bestScore) {
                    secondScore = bestScore
                    secondPair = bestPair
                    bestScore = score
                    bestPair = pair
                    bestThreshold = if (touched.size <= 3) 4.0f else 5.2f
                } else if (score > secondScore) {
                    secondScore = score
                    secondPair = pair
                }
            }
        }

        val isPromoTie = bestPair != null && secondPair != null &&
            bestPair[0].from == secondPair[0].from && bestPair[0].to == secondPair[0].to &&
            bestPair[1].from == secondPair[1].from && bestPair[1].to == secondPair[1].to
        val marginOk = isPromoTie || (bestScore - secondScore) >= 0.35f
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

        val edgeTmpl = pieceEdgeTemplates[kingChar]
        val fgTmpl = pieceFgTemplates[kingChar]
        fun kingScore(sq: Int): Float {
            if (edgeTmpl == null) return 0f
            val eSim = cosineSimilarity(frame.squares[sq].edgeGrid, edgeTmpl)
            val fSim = if (fgTmpl != null) cosineSimilarity(frame.squares[sq].fgMask, fgTmpl) else eSim
            return eSim * 0.65f + fSim * 0.35f
        }

        if (kingSquares.size > 1) {
            val bestSq = kingSquares.maxByOrNull { kingScore(it) } ?: kingSquares.first()
            val fallback = if (kingChar.isUpperCase()) 'Q' else 'q'
            for (sq in kingSquares) {
                if (sq != bestSq) rebuilt[sq] = fallback
            }
        } else {
            val prevSq = prevBoard.board.indexOfFirst { it == kingChar }
            if (prevSq in 0..63 && isSquareOccupied(prevSq, frame.squares[prevSq]) &&
                looksLikeWhitePiece(prevSq, frame.squares[prevSq]) == kingChar.isUpperCase()
            ) {
                rebuilt[prevSq] = kingChar
            } else {
                val sameColor = (0..63).filter {
                    rebuilt[it] != '.' && rebuilt[it].isUpperCase() == kingChar.isUpperCase()
                }
                val bestSq = sameColor.maxByOrNull { kingScore(it) } ?: prevSq.coerceIn(0, 63)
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

    internal fun isSquareOccupied(sq: Int, feat: SquareFeature): Boolean {
        val threshold = if (isLightSquare(sq)) lightOccThreshold else darkOccThreshold
        return feat.edgeEnergy >= threshold ||
            (feat.edgeEnergy >= threshold * 0.65f && feat.fgRatio >= fgOccThreshold)
    }

    private fun changeThreshold(sq: Int): Float =
        if (isLightSquare(sq)) lightChangeThreshold else darkChangeThreshold

    internal fun looksLikeWhitePiece(sq: Int, feat: SquareFeature): Boolean {
        val midpoint = if (isLightSquare(sq)) {
            (whiteOnLightCore + blackOnLightCore) * 0.5f
        } else {
            (whiteOnDarkCore + blackOnDarkCore) * 0.5f
        }
        return feat.coreLuma >= midpoint
    }

    private fun captureCoreThreshold(sq: Int): Float {
        val spread = if (isLightSquare(sq)) {
            abs(whiteOnLightCore - blackOnLightCore)
        } else {
            abs(whiteOnDarkCore - blackOnDarkCore)
        }
        return (spread * 0.28f).coerceIn(18f, 45f)
    }

    private fun maxSquareEdgeDiff(a: BoardFrame, b: BoardFrame): Float {
        var maxDiff = 0f
        for (sq in 0..63) {
            val d = interiorEdgeDiff(a.squares[sq].edgeGrid, b.squares[sq].edgeGrid)
            if (d > maxDiff) maxDiff = d
        }
        return maxDiff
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

    private fun logDiag(message: String) {
        diagnosticLogger?.invoke(message)
    }

    companion object {
        private const val GRID = 12
        private const val FG_DIST_THRESHOLD = 22f
        private const val SQUARE_MOTION_THRESHOLD = 3.0f
        private const val MIN_SINGLE_MOVE_SCORE = 4.2f
        private const val DESYNC_RECOVERY_FRAMES = 3

        // 12 background probe points strictly inside [18%..82%] (clear of outer-15% overlay rims/badges
        // and heavily biased toward upper corners where all chess piece silhouettes leave background exposed).
        private val BG_CORNER_COORDS = arrayOf(
            floatArrayOf(0.18f, 0.18f),
            floatArrayOf(0.22f, 0.18f),
            floatArrayOf(0.18f, 0.23f),
            floatArrayOf(0.18f, 0.30f),
            floatArrayOf(0.18f, 0.40f),
            floatArrayOf(0.82f, 0.18f),
            floatArrayOf(0.78f, 0.18f),
            floatArrayOf(0.82f, 0.23f),
            floatArrayOf(0.82f, 0.30f),
            floatArrayOf(0.82f, 0.40f),
            floatArrayOf(0.18f, 0.82f),
            floatArrayOf(0.82f, 0.82f)
        )
    }
}
