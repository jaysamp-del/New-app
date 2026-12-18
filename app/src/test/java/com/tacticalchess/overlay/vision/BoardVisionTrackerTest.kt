package com.tacticalchess.overlay.vision

import com.tacticalchess.overlay.chess.ChessBoard
import com.tacticalchess.overlay.chess.GameStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * End-to-end visual & chess logic test suite for BoardVisionTracker + ChessBoard.
 *
 * Uses a pure-Kotlin RGBA software rasterizer (no java.awt dependency) to render realistic
 * S25 Ultra half-resolution (720x1560) Chess.com Android screens:
 * - Persistent bot avatar bar + chat bubble gap + live clocks above rank 8
 * - Outer-15% BoardArrowOverlayView rims and rank tags
 * - Yellow last-move highlights (#F6F669 on light squares, #BACA2B on dark squares)
 * - Chess.com Green, Brown, and Icy White themes
 */
class BoardVisionTrackerTest {

    data class Rgb(val r: Int, val g: Int, val b: Int)

    data class Theme(
        val name: String,
        val lightSq: Rgb,
        val darkSq: Rgb,
        val yellowLight: Rgb = Rgb(0xF6, 0xF6, 0x69),
        val yellowDark: Rgb = Rgb(0xBA, 0xCA, 0x2B),
        val whiteFill: Rgb = Rgb(0xF8, 0xF8, 0xF8),
        val whiteOutline: Rgb = Rgb(0x2B, 0x2B, 0x2B),
        val blackFill: Rgb = Rgb(0x46, 0x44, 0x43),
        val blackOutline: Rgb = Rgb(0x18, 0x18, 0x18)
    )

    private val chessComGreen = Theme("Chess.com Green", Rgb(0xEE, 0xEE, 0xD2), Rgb(0x76, 0x96, 0x56))
    private val chessComBrown = Theme("Chess.com Brown", Rgb(0xF0, 0xD9, 0xB5), Rgb(0xB5, 0x88, 0x63))
    private val chessComLight = Theme("Chess.com Icy White", Rgb(0xFA, 0xFA, 0xFA), Rgb(0x8C, 0xA2, 0xAD))

    private class RgbaCanvas(val width: Int, val height: Int) {
        val pixels = ByteArray(width * height * 4)

        fun setPixel(x: Int, y: Int, c: Rgb) {
            if (x !in 0 until width || y !in 0 until height) return
            val i = (y * width + x) * 4
            pixels[i] = c.r.toByte()
            pixels[i + 1] = c.g.toByte()
            pixels[i + 2] = c.b.toByte()
            pixels[i + 3] = 0xFF.toByte()
        }

        fun fillRect(x0: Int, y0: Int, w: Int, h: Int, c: Rgb) {
            val xa = x0.coerceIn(0, width)
            val xb = (x0 + w).coerceIn(0, width)
            val ya = y0.coerceIn(0, height)
            val yb = (y0 + h).coerceIn(0, height)
            val rb = c.r.toByte()
            val gb = c.g.toByte()
            val bb = c.b.toByte()
            for (y in ya until yb) {
                var idx = (y * width + xa) * 4
                for (x in xa until xb) {
                    pixels[idx] = rb
                    pixels[idx + 1] = gb
                    pixels[idx + 2] = bb
                    pixels[idx + 3] = 0xFF.toByte()
                    idx += 4
                }
            }
        }

        fun strokeRect(x0: Int, y0: Int, w: Int, h: Int, stroke: Int, c: Rgb) {
            fillRect(x0, y0, w, stroke, c)
            fillRect(x0, y0 + h - stroke, w, stroke, c)
            fillRect(x0, y0, stroke, h, c)
            fillRect(x0 + w - stroke, y0, stroke, h, c)
        }

        fun fillAndStrokeRect(x0: Int, y0: Int, w: Int, h: Int, stroke: Int, fill: Rgb, outline: Rgb) {
            fillRect(x0, y0, w, h, outline)
            fillRect(x0 + stroke, y0 + stroke, (w - 2 * stroke).coerceAtLeast(1), (h - 2 * stroke).coerceAtLeast(1), fill)
        }

        fun fillAndStrokeOval(cx: Float, cy: Float, rx: Float, ry: Float, stroke: Float, fill: Rgb, outline: Rgb) {
            val xa = (cx - rx - 1).toInt().coerceIn(0, width - 1)
            val xb = (cx + rx + 1).toInt().coerceIn(0, width - 1)
            val ya = (cy - ry - 1).toInt().coerceIn(0, height - 1)
            val yb = (cy + ry + 1).toInt().coerceIn(0, height - 1)
            val irx = (rx - stroke).coerceAtLeast(1f)
            val iry = (ry - stroke).coerceAtLeast(1f)
            for (y in ya..yb) {
                val dy = y - cy
                for (x in xa..xb) {
                    val dx = x - cx
                    val outer = (dx * dx) / (rx * rx) + (dy * dy) / (ry * ry)
                    if (outer <= 1.0f) {
                        val inner = (dx * dx) / (irx * irx) + (dy * dy) / (iry * iry)
                        setPixel(x, y, if (inner <= 1.0f) fill else outline)
                    }
                }
            }
        }

        fun fillAndStrokeTrapezoid(
            cx: Float,
            yTop: Int,
            yBot: Int,
            halfTop: Float,
            halfBot: Float,
            stroke: Float,
            fill: Rgb,
            outline: Rgb
        ) {
            val span = (yBot - yTop).coerceAtLeast(1).toFloat()
            for (y in yTop.coerceIn(0, height - 1)..yBot.coerceIn(0, height - 1)) {
                val t = (y - yTop) / span
                val half = halfTop + (halfBot - halfTop) * t
                val x0 = (cx - half).toInt().coerceIn(0, width - 1)
                val x1 = (cx + half).toInt().coerceIn(0, width - 1)
                for (x in x0..x1) {
                    val onBorder = (y - yTop) < stroke || (yBot - y) < stroke || abs(x - cx) > (half - stroke)
                    setPixel(x, y, if (onBorder) outline else fill)
                }
            }
        }
    }

    private fun renderChessComScreen(
        board: ChessBoard,
        cal: BoardCalibration,
        theme: Theme = chessComGreen,
        highlightSquares: Set<Int> = emptySet(),
        drawOverlayRims: Boolean = true,
        imgW: Int = 720,
        imgH: Int = 1560
    ): ByteArray {
        val c = RgbaCanvas(imgW, imgH)
        // Chess.com dark UI background
        c.fillRect(0, 0, imgW, imgH, Rgb(0x30, 0x2E, 0x2B))

        val bx = (cal.leftNorm * imgW).toInt()
        val by = (cal.topNorm * imgH).toInt()
        val bw = ((cal.rightNorm - cal.leftNorm) * imgW).toInt()
        val bh = ((cal.bottomNorm - cal.topNorm) * imgH).toInt()
        val sqW = bw / 8f
        val sqH = bh / 8f

        // Persistent bot avatar + chat gap + clock above rank 8
        c.fillRect(0, (by - 150).coerceAtLeast(0), imgW, 145, Rgb(0x26, 0x24, 0x21))
        c.fillRect(20, (by - 110).coerceAtLeast(0), 76, 76, Rgb(0x4E, 0x8C, 0xD9))
        c.fillRect(imgW - 140, (by - 95).coerceAtLeast(0), 120, 46, Rgb(0xF0, 0xF0, 0xF0))

        // Player bar + clock below rank 1
        c.fillRect(0, by + bh + 8, imgW, 120, Rgb(0x26, 0x24, 0x21))
        c.fillRect(imgW - 140, by + bh + 30, 120, 46, Rgb(0xF0, 0xF0, 0xF0))

        for (sr in 0..7) {
            for (sc in 0..7) {
                val sq = if (cal.playerIsWhite) sr * 8 + sc else (7 - sr) * 8 + (7 - sc)
                val isLight = ((sq / 8) + (sq % 8)) % 2 == 0
                val x = (bx + sc * sqW).toInt()
                val y = (by + sr * sqH).toInt()
                val w = (bx + (sc + 1) * sqW).toInt() - x
                val h = (by + (sr + 1) * sqH).toInt() - y

                val bg = when {
                    sq in highlightSquares && isLight -> theme.yellowLight
                    sq in highlightSquares && !isLight -> theme.yellowDark
                    isLight -> theme.lightSq
                    else -> theme.darkSq
                }
                c.fillRect(x, y, w, h, bg)

                // Simulated rank/file labels in outer corner
                val labelColor = if (isLight) theme.darkSq else theme.lightSq
                if (sc == 0) {
                    c.fillRect(x + 3, y + 3, (w * 0.10f).toInt(), (h * 0.12f).toInt(), labelColor)
                }
                if (sr == 7) {
                    c.fillRect(x + w - (w * 0.12f).toInt(), y + h - (h * 0.13f).toInt(), (w * 0.10f).toInt(), (h * 0.10f).toInt(), labelColor)
                }

                val piece = board.board[sq]
                if (piece != '.') {
                    drawPiece(c, piece, x, y, w, h, theme)
                }

                // Simulated BoardArrowOverlayView outer-15% rims and top-left rank badge
                if (drawOverlayRims && (sq == 52 || sq == 36 || sq == 12 || sq == 28)) {
                    val stroke = (w * 0.065f).toInt().coerceAtLeast(3)
                    c.strokeRect(x + 2, y + 2, w - 4, h - 4, stroke, Rgb(16, 185, 129))
                    c.fillRect(x + 2, y + 2, (w * 0.28f).toInt(), (h * 0.145f).toInt(), Rgb(15, 23, 42))
                }
            }
        }
        return c.pixels
    }

    private fun drawPiece(c: RgbaCanvas, piece: Char, x: Int, y: Int, w: Int, h: Int, theme: Theme) {
        val isWhite = piece.isUpperCase()
        val fill = if (isWhite) theme.whiteFill else theme.blackFill
        val outline = if (isWhite) theme.whiteOutline else theme.blackOutline
        val cx = x + w * 0.5f
        val baseY = y + (h * 0.84f).toInt()
        val stroke = (w * 0.036f).coerceAtLeast(2.2f)
        val strokeI = stroke.toInt().coerceAtLeast(2)

        when (piece.lowercaseChar()) {
            'p' -> {
                c.fillAndStrokeRect((cx - w * 0.24f).toInt(), baseY - (h * 0.13f).toInt(), (w * 0.48f).toInt(), (h * 0.13f).toInt(), strokeI, fill, outline)
                c.fillAndStrokeTrapezoid(cx, y + (h * 0.44f).toInt(), baseY - (h * 0.12f).toInt(), w * 0.10f, w * 0.19f, stroke, fill, outline)
                c.fillAndStrokeOval(cx, y + h * 0.36f, w * 0.15f, h * 0.14f, stroke, fill, outline)
            }
            'r' -> {
                c.fillAndStrokeRect((cx - w * 0.27f).toInt(), baseY - (h * 0.14f).toInt(), (w * 0.54f).toInt(), (h * 0.14f).toInt(), strokeI, fill, outline)
                c.fillAndStrokeRect((cx - w * 0.20f).toInt(), y + (h * 0.34f).toInt(), (w * 0.40f).toInt(), (h * 0.38f).toInt(), strokeI, fill, outline)
                c.fillAndStrokeRect((cx - w * 0.26f).toInt(), y + (h * 0.22f).toInt(), (w * 0.52f).toInt(), (h * 0.14f).toInt(), strokeI, fill, outline)
            }
            'n' -> {
                c.fillAndStrokeRect((cx - w * 0.26f).toInt(), baseY - (h * 0.13f).toInt(), (w * 0.52f).toInt(), (h * 0.13f).toInt(), strokeI, fill, outline)
                c.fillAndStrokeTrapezoid(cx + w * 0.04f, y + (h * 0.30f).toInt(), baseY - (h * 0.12f).toInt(), w * 0.16f, w * 0.22f, stroke, fill, outline)
                c.fillAndStrokeOval(cx - w * 0.05f, y + h * 0.34f, w * 0.20f, h * 0.13f, stroke, fill, outline)
            }
            'b' -> {
                c.fillAndStrokeRect((cx - w * 0.25f).toInt(), baseY - (h * 0.13f).toInt(), (w * 0.50f).toInt(), (h * 0.13f).toInt(), strokeI, fill, outline)
                c.fillAndStrokeOval(cx, y + h * 0.48f, w * 0.19f, h * 0.24f, stroke, fill, outline)
                c.fillAndStrokeOval(cx, y + h * 0.22f, w * 0.07f, h * 0.06f, stroke, fill, outline)
            }
            'q' -> {
                c.fillAndStrokeRect((cx - w * 0.28f).toInt(), baseY - (h * 0.13f).toInt(), (w * 0.56f).toInt(), (h * 0.13f).toInt(), strokeI, fill, outline)
                c.fillAndStrokeTrapezoid(cx, y + (h * 0.28f).toInt(), baseY - (h * 0.12f).toInt(), w * 0.28f, w * 0.18f, stroke, fill, outline)
                c.fillAndStrokeOval(cx - w * 0.24f, y + h * 0.25f, w * 0.06f, h * 0.06f, stroke, fill, outline)
                c.fillAndStrokeOval(cx, y + h * 0.22f, w * 0.06f, h * 0.06f, stroke, fill, outline)
                c.fillAndStrokeOval(cx + w * 0.24f, y + h * 0.25f, w * 0.06f, h * 0.06f, stroke, fill, outline)
            }
            'k' -> {
                c.fillAndStrokeRect((cx - w * 0.28f).toInt(), baseY - (h * 0.13f).toInt(), (w * 0.56f).toInt(), (h * 0.13f).toInt(), strokeI, fill, outline)
                c.fillAndStrokeOval(cx, y + h * 0.52f, w * 0.25f, h * 0.21f, stroke, fill, outline)
                c.fillAndStrokeRect((cx - w * 0.05f).toInt(), y + (h * 0.18f).toInt(), (w * 0.10f).toInt(), (h * 0.18f).toInt(), strokeI, fill, outline)
                c.fillAndStrokeRect((cx - w * 0.13f).toInt(), y + (h * 0.23f).toInt(), (w * 0.26f).toInt(), (h * 0.07f).toInt(), strokeI, fill, outline)
            }
        }
    }

    private fun feedSettledMove(
        tracker: BoardVisionTracker,
        board: ChessBoard,
        rgba: ByteArray,
        cal: BoardCalibration,
        imgW: Int = 720,
        imgH: Int = 1560
    ): VisionResult {
        val frame = tracker.extractBoardFrame(rgba, imgW, imgH, 4, imgW * 4, cal)
        val r1 = tracker.processFrame(board, frame)
        if (r1 is VisionResult.MovesDetected || r1 is VisionResult.Calibrated) return r1
        return tracker.processFrame(board, frame)
    }

    @Test
    fun tracksFullGameWithYellowHighlightsCapturesCastlingEnPassantAndBotAvatarOffset() {
        val cal = BoardCalibration(
            leftNorm = 0.0f,
            topNorm = 0.275f,
            rightNorm = 1.0f,
            bottomNorm = 0.736f,
            playerIsWhite = true
        )
        val logs = ArrayList<String>()
        val tracker = BoardVisionTracker { logs.add(it) }
        var board = ChessBoard.startingPosition()

        val startRgba = renderChessComScreen(board, cal, chessComGreen)
        val calFrame = tracker.extractBoardFrame(startRgba, 720, 1560, 4, 720 * 4, cal)
        assertTrue(tracker.processFrame(board, calFrame) is VisionResult.Calibrated)

        val uciSequence = listOf(
            "e2e4", // 1. e4
            "d7d5", // 1... d5
            "e4d5", // 2. exd5 (capture)
            "d8d5", // 2... Qxd5 (black Queen capture on yellow-highlighted d5)
            "b1c3", // 3. Nc3
            "d5a5", // 3... Qa5
            "g1f3", // 4. Nf3
            "g8f6", // 4... Nf6
            "f1c4", // 5. Bc4
            "c8f5", // 5... Bf5
            "e1g1", // 6. O-O (White kingside castle)
            "b8c6", // 6... Nc6
            "d2d4", // 7. d4
            "e8c8", // 7... O-O-O (Black queenside castle)
            "d4d5", // 8. d5
            "e7e5", // 8... e5
            "d5e6"  // 9. dxe6 (en passant!)
        )

        for ((idx, expectedUci) in uciSequence.withIndex()) {
            val move = board.uciToMove(expectedUci)
                ?: throw AssertionError("Illegal test move $expectedUci at ply ${idx + 1}")
            val nextBoard = board.makeMove(move)
            val rgba = renderChessComScreen(
                board = nextBoard,
                cal = cal,
                theme = chessComGreen,
                highlightSquares = setOf(move.from, move.to)
            )
            val res = feedSettledMove(tracker, board, rgba, cal)
            assertTrue(
                "Expected MovesDetected for $expectedUci (ply ${idx + 1}), got $res.\nLogs:\n${logs.takeLast(6).joinToString("\n")}",
                res is VisionResult.MovesDetected
            )
            val detected = (res as VisionResult.MovesDetected).moves.map { it.toUci() }
            assertEquals("Mismatch at ply ${idx + 1}", listOf(expectedUci), detected)
            board = nextBoard
        }
    }

    @Test
    fun tracksIdenticalSilhouetteQueenTakesQueenOnBackRankAndYellowHighlightBlackPiece() {
        val cal = BoardCalibration(0f, 0.27f, 1f, 0.731f, playerIsWhite = true)
        val tracker = BoardVisionTracker()

        val start = ChessBoard.startingPosition()
        val startFrame = tracker.extractBoardFrame(
            renderChessComScreen(start, cal, chessComGreen), 720, 1560, 4, 720 * 4, cal
        )
        tracker.calibrateFromBoard(start, startFrame)

        val qTradeBoard = ChessBoard.fromFen("rnbqkbnr/ppp1pppp/8/8/8/8/PPP1PPPP/RNBQKBNR w KQkq - 0 1")
        val beforeFrame = tracker.extractBoardFrame(
            renderChessComScreen(qTradeBoard, cal, chessComGreen, highlightSquares = setOf(11, 51)),
            720, 1560, 4, 720 * 4, cal
        )
        tracker.commitFrame(beforeFrame)

        // White Q on d1 takes Black Q on d8 (identical silhouette!)
        val qxd8 = qTradeBoard.uciToMove("d1d8")!!
        val afterQxd8 = qTradeBoard.makeMove(qxd8)
        val afterRgba = renderChessComScreen(
            afterQxd8, cal, chessComGreen, highlightSquares = setOf(qxd8.from, qxd8.to)
        )
        val res1 = feedSettledMove(tracker, qTradeBoard, afterRgba, cal)
        assertTrue("Expected Qxd8 detected, got $res1", res1 is VisionResult.MovesDetected)
        assertEquals(listOf("d1d8"), (res1 as VisionResult.MovesDetected).moves.map { it.toUci() })

        // Black King recaptures Kxd8 on yellow-highlighted light square d8
        val kxd8 = afterQxd8.uciToMove("e8d8")!!
        val afterKxd8 = afterQxd8.makeMove(kxd8)
        val afterKxd8Rgba = renderChessComScreen(
            afterKxd8, cal, chessComGreen, highlightSquares = setOf(kxd8.from, kxd8.to)
        )
        val kxd8Frame = tracker.extractBoardFrame(afterKxd8Rgba, 720, 1560, 4, 720 * 4, cal)
        assertTrue("d8 must be occupied", tracker.isSquareOccupied(3, kxd8Frame.squares[3]))
        assertFalse(
            "Black King on yellow-highlighted light square d8 must NOT read as White!",
            tracker.looksLikeWhitePiece(3, kxd8Frame.squares[3])
        )
        val res2 = feedSettledMove(tracker, afterQxd8, afterKxd8Rgba, cal)
        assertTrue("Expected Kxd8 detected, got $res2", res2 is VisionResult.MovesDetected)
        assertEquals(listOf("e8d8"), (res2 as VisionResult.MovesDetected).moves.map { it.toUci() })
    }

    @Test
    fun tracksBlackPerspectiveFastTwoPlyAndPromotionAcrossMultipleThemes() {
        for (theme in listOf(chessComGreen, chessComBrown, chessComLight)) {
            val cal = BoardCalibration(0f, 0.26f, 1f, 0.721f, playerIsWhite = false)
            val tracker = BoardVisionTracker()
            val start = ChessBoard.startingPosition()

            val calFrame = tracker.extractBoardFrame(
                renderChessComScreen(start, cal, theme), 720, 1560, 4, 720 * 4, cal
            )
            tracker.calibrateFromBoard(start, calFrame)

            // Fast 2-ply jump (1. e4 e5 between captures)
            val m1 = start.uciToMove("e2e4")!!
            val b1 = start.makeMove(m1)
            val m2 = b1.uciToMove("e7e5")!!
            val b2 = b1.makeMove(m2)
            val twoPlyRgba = renderChessComScreen(b2, cal, theme, highlightSquares = setOf(m2.from, m2.to))
            val res = feedSettledMove(tracker, start, twoPlyRgba, cal)
            assertTrue("Theme ${theme.name}: expected 2-ply detected, got $res", res is VisionResult.MovesDetected)
            assertEquals(
                "Theme ${theme.name}: expected e2e4 e7e5",
                listOf("e2e4", "e7e5"),
                (res as VisionResult.MovesDetected).moves.map { it.toUci() }
            )

            // Promotion (a7a8q)
            val promoBoard = ChessBoard.fromFen("4k3/P7/8/8/8/8/8/4K3 w - - 0 1")
            val promoBefore = tracker.extractBoardFrame(
                renderChessComScreen(promoBoard, cal, theme), 720, 1560, 4, 720 * 4, cal
            )
            tracker.commitFrame(promoBefore)
            val promoMove = promoBoard.uciToMove("a7a8q")!!
            val promoAfter = promoBoard.makeMove(promoMove)
            val promoRgba = renderChessComScreen(promoAfter, cal, theme, highlightSquares = setOf(promoMove.from, promoMove.to))
            val promoRes = feedSettledMove(tracker, promoBoard, promoRgba, cal)
            assertTrue("Theme ${theme.name}: expected promotion detected, got $promoRes", promoRes is VisionResult.MovesDetected)
            assertEquals("a7a8q", (promoRes as VisionResult.MovesDetected).moves.single().toUci())
        }
    }

    @Test
    fun manualTurnOverrideAlwaysSucceedsEvenWhenOpponentKingAppearsInCheck() {
        val noisyBoard = ChessBoard.fromFen("4r2k/8/8/8/8/8/8/4K3 w - - 0 1")
        assertTrue(noisyBoard.whiteToMove)
        assertTrue(noisyBoard.isEngineLegalPosition())

        val forced = noisyBoard.withFlippedTurnSafe()
        assertFalse("Turn override must flip whiteToMove to false", forced.whiteToMove)
        assertFalse("Forced board with opponent king in check must be flagged non-engine-legal", forced.isEngineLegalPosition())

        val restored = forced.withFlippedTurnSafe()
        assertTrue(restored.whiteToMove)
        assertTrue(restored.isEngineLegalPosition())
    }

    @Test
    fun refreshRescanRecoversMissedMoveFlippedTurnAndHandlesCheckmate() {
        val cal = BoardCalibration(0f, 0.27f, 1f, 0.731f, playerIsWhite = true)
        val tracker = BoardVisionTracker()
        val start = ChessBoard.startingPosition()

        val startFrame = tracker.extractBoardFrame(
            renderChessComScreen(start, cal, chessComGreen), 720, 1560, 4, 720 * 4, cal
        )
        tracker.calibrateFromBoard(start, startFrame)

        // Refresh after missed 1. e4
        val m1 = start.uciToMove("e2e4")!!
        val afterE4 = start.makeMove(m1)
        val frameAfterE4 = tracker.extractBoardFrame(
            renderChessComScreen(afterE4, cal, chessComGreen, highlightSquares = setOf(m1.from, m1.to)),
            720, 1560, 4, 720 * 4, cal
        )
        val scanned = tracker.rescanBoardFromFrame(start, frameAfterE4)
        val recovery = start.recoverFromScan(scanned, fallbackWhiteToMove = true)
        assertEquals("1PLY", recovery.mode)
        assertEquals(listOf("e2e4"), recovery.recoveredMoves.map { it.toUci() })

        // Refresh when turn was accidentally flipped (Black's turn on start board, but White played e4)
        val wrongTurnStart = start.withFlippedTurnSafe()
        val recoveryFlipped = wrongTurnStart.recoverFromScan(scanned, fallbackWhiteToMove = true)
        assertEquals("1PLY_FLIPPED", recoveryFlipped.mode)
        assertEquals(listOf("e2e4"), recoveryFlipped.recoveredMoves.map { it.toUci() })

        // Checkmate status check
        var b = ChessBoard.startingPosition()
        for (uci in listOf("f2f3", "e7e5", "g2g4", "d8h4")) {
            b = b.makeMove(b.uciToMove(uci)!!)
        }
        assertEquals(GameStatus.CHECKMATE_BLACK_WINS, b.gameStatus())
    }

    @Test
    fun tracksFastTwoPlySameSquareRecaptureAndScreenDimming() {
        val cal = BoardCalibration(0f, 0.275f, 1f, 0.736f, playerIsWhite = true)
        val tracker = BoardVisionTracker()
        val start = ChessBoard.startingPosition()
        val calFrame = tracker.extractBoardFrame(
            renderChessComScreen(start, cal, chessComGreen), 720, 1560, 4, 720 * 4, cal
        )
        tracker.calibrateFromBoard(start, calFrame)

        // Advance to 1. e4 d5 position
        var board = start
        for (uci in listOf("e2e4", "d7d5")) {
            val m = board.uciToMove(uci)!!
            board = board.makeMove(m)
            val rgba = renderChessComScreen(board, cal, chessComGreen, highlightSquares = setOf(m.from, m.to))
            val res = feedSettledMove(tracker, start.takeIf { uci == "e2e4" } ?: start.makeMove(start.uciToMove("e2e4")!!), rgba, cal)
            assertTrue("Expected $uci detected, got $res", res is VisionResult.MovesDetected)
        }

        // Now simulate fast bot recapture in ONE frame: 2. exd5 Qxd5 (same destination square d5!)
        val m1 = board.uciToMove("e4d5")!!
        val b1 = board.makeMove(m1)
        val m2 = b1.uciToMove("d8d5")!!
        val b2 = b1.makeMove(m2)
        val recaptureRgba = renderChessComScreen(b2, cal, chessComGreen, highlightSquares = setOf(m2.from, m2.to))
        // Simulate 25% Samsung auto-brightness dimming across the whole screen
        for (i in recaptureRgba.indices step 4) {
            recaptureRgba[i] = ((recaptureRgba[i].toInt() and 0xFF) * 75 / 100).toByte()
            recaptureRgba[i + 1] = ((recaptureRgba[i + 1].toInt() and 0xFF) * 75 / 100).toByte()
            recaptureRgba[i + 2] = ((recaptureRgba[i + 2].toInt() and 0xFF) * 75 / 100).toByte()
        }

        val res = feedSettledMove(tracker, board, recaptureRgba, cal)
        assertTrue("Expected 2-ply recapture exd5 Qxd5 detected under 25% dimming, got $res", res is VisionResult.MovesDetected)
        assertEquals(listOf("e4d5", "d8d5"), (res as VisionResult.MovesDetected).moves.map { it.toUci() })
    }

    @Test
    fun autoDetectsNewGameSwappedToBlackWithInstantBotMoveOneAndTracksFullBlackGame() {
        val calWhite = BoardCalibration(0f, 0.275f, 1f, 0.736f, playerIsWhite = true)
        val calBlack = calWhite.copy(playerIsWhite = false)
        val tracker = BoardVisionTracker()

        // Game 1: Play as White
        var game1Board = ChessBoard.startingPosition()
        val g1StartFrame = tracker.extractBoardFrame(
            renderChessComScreen(game1Board, calWhite, chessComGreen), 720, 1560, 4, 720 * 4, calWhite
        )
        assertTrue(tracker.processFrame(game1Board, g1StartFrame, currentPlayerIsWhite = true) is VisionResult.Calibrated)
        for (uci in listOf("e2e4", "e7e5", "g1f3", "b8c6")) {
            val m = game1Board.uciToMove(uci)!!
            val next = game1Board.makeMove(m)
            val rgba = renderChessComScreen(next, calWhite, chessComGreen, highlightSquares = setOf(m.from, m.to))
            val r = feedSettledMove(tracker, game1Board, rgba, calWhite)
            assertTrue("Game 1 move $uci failed: $r", r is VisionResult.MovesDetected)
            game1Board = next
        }

        // Game 2 starts on Chess.com: User is swapped to BLACK AND White bot immediately plays 1. e4!
        val g2Start = ChessBoard.startingPosition()
        val botE4 = g2Start.uciToMove("e2e4")!!
        val g2AfterE4 = g2Start.makeMove(botE4)
        val g2Pixels = renderChessComScreen(
            g2AfterE4, calBlack, chessComGreen, highlightSquares = setOf(botE4.from, botE4.to)
        )

        // Tracker is STILL using Game 1's calWhite — feed settled frames and verify automatic NewGameDetected(false)!
        val g2FrameOldCal = tracker.extractBoardFrame(g2Pixels, 720, 1560, 4, 720 * 4, calWhite)
        var detectedNewGame: VisionResult.NewGameDetected? = null
        for (tick in 0 until 4) {
            val res = tracker.processFrame(game1Board, g2FrameOldCal, currentPlayerIsWhite = true)
            if (res is VisionResult.NewGameDetected) {
                detectedNewGame = res
                break
            }
        }
        assertTrue("Expected NewGameDetected when swapped to Black in Game 2", detectedNewGame != null)
        assertFalse("Expected playerIsWhite=false for Black Game 2", detectedNewGame!!.playerIsWhite)

        // Now re-extract with calBlack, reset & robustly calibrate on startingPosition() even though 1. e4 is ALREADY on screen!
        tracker.reset()
        val g2FrameBlack = tracker.extractBoardFrame(g2Pixels, 720, 1560, 4, 720 * 4, calBlack)
        assertEquals(
            "Uncalibrated orientation detector must identify Black board with 1. e4 played",
            false,
            tracker.detectStartingBoardOrientation(g2FrameBlack, currentPlayerIsWhite = false)
        )
        tracker.calibrateFromBoard(g2Start, g2FrameBlack)
        assertEquals("Only e2 and e4 should mismatch startingPosition", 2, tracker.countBucketMismatches(g2Start, g2FrameBlack))

        // Immediate recovery catches White bot's 1. e4 cleanly!
        val scanned = tracker.rescanBoardFromFrame(g2Start, g2FrameBlack)
        val recovery = g2Start.recoverFromScan(scanned, fallbackWhiteToMove = false)
        assertEquals("1PLY", recovery.mode)
        assertEquals(listOf("e2e4"), recovery.recoveredMoves.map { it.toUci() })

        // Continue playing Game 2 as Black (Sicilian Defense: 1... c5 2. Nf3 d6 3. d4 cxd4 4. Nxd4 Nf6)
        var g2Board = recovery.board
        assertFalse("After bot's 1. e4, it must be Black's turn", g2Board.whiteToMove)
        for (uci in listOf("c7c5", "g1f3", "d7d6", "d2d4", "c5d4", "f3d4", "g8f6")) {
            val m = g2Board.uciToMove(uci)!!
            val next = g2Board.makeMove(m)
            val rgba = renderChessComScreen(next, calBlack, chessComGreen, highlightSquares = setOf(m.from, m.to))
            val res = feedSettledMove(tracker, g2Board, rgba, calBlack)
            assertTrue("Game 2 (Black) move $uci failed: $res", res is VisionResult.MovesDetected)
            assertEquals(listOf(uci), (res as VisionResult.MovesDetected).moves.map { it.toUci() })
            g2Board = next
        }

        // Game 3: Swapped back to WHITE -> verify NewGameDetected(playerIsWhite = true)!
        val g3Pixels = renderChessComScreen(ChessBoard.startingPosition(), calWhite, chessComGreen)
        val g3FrameOldBlackCal = tracker.extractBoardFrame(g3Pixels, 720, 1560, 4, 720 * 4, calBlack)
        var detectedG3: VisionResult.NewGameDetected? = null
        for (tick in 0 until 4) {
            val res = tracker.processFrame(g2Board, g3FrameOldBlackCal, currentPlayerIsWhite = false)
            if (res is VisionResult.NewGameDetected) {
                detectedG3 = res
                break
            }
        }
        assertTrue("Expected NewGameDetected when swapped back to White in Game 3", detectedG3 != null)
        assertTrue("Expected playerIsWhite=true for White Game 3", detectedG3!!.playerIsWhite)
    }

    @Test
    fun ignoresNonBoardScreensAndRecoversEvenAfterPoisonedCalibration() {
        val cal = BoardCalibration(0f, 0.275f, 1f, 0.736f, playerIsWhite = true)
        val tracker = BoardVisionTracker()

        // Blank/menu screen (solid dark gray UI, no chess board)
        val blankScreen = ByteArray(720 * 1560 * 4) { 0x30.toByte() }
        val blankFrame = tracker.extractBoardFrame(blankScreen, 720, 1560, 4, 720 * 4, cal)
        assertEquals(
            "Non-board screen must not look like a starting chess board",
            null,
            tracker.detectStartingBoardOrientation(blankFrame, currentPlayerIsWhite = true)
        )

        // Even if tracker were calibrated on a blank screen, raw orientation detection still spots a real board!
        tracker.calibrateFromBoard(ChessBoard.startingPosition(), blankFrame)
        val realBoardPx = renderChessComScreen(ChessBoard.startingPosition(), cal, chessComGreen)
        val realFrame = tracker.extractBoardFrame(realBoardPx, 720, 1560, 4, 720 * 4, cal)
        assertEquals(
            "detectStartingBoardOrientation must remain immune to poisoned calibration",
            true,
            tracker.detectStartingBoardOrientation(realFrame, currentPlayerIsWhite = true)
        )
    }
}
