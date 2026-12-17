package com.tacticalchess.overlay.chess

import kotlin.math.abs

data class ChessMove(
    val from: Int,
    val to: Int,
    val promotion: Char? = null,
    val isCastleKing: Boolean = false,
    val isCastleQueen: Boolean = false,
    val isEnPassant: Boolean = false
) {
    fun toUci(): String {
        val base = ChessBoard.squareToAlgebraic(from) + ChessBoard.squareToAlgebraic(to)
        return if (promotion != null) base + promotion.lowercaseChar() else base
    }
}

data class RescanRecovery(
    val board: ChessBoard,
    val recoveredMoves: List<ChessMove>,
    val mode: String
)

enum class GameStatus {
    ONGOING,
    CHECKMATE_WHITE_WINS,
    CHECKMATE_BLACK_WINS,
    STALEMATE,
    DRAW_FIFTY_MOVE
}

data class ChessBoard(
    val board: CharArray,
    val whiteToMove: Boolean = true,
    val castling: String = "KQkq",
    val enPassantSq: Int = -1,
    val halfMoveClock: Int = 0,
    val fullMoveNumber: Int = 1
) {
    companion object {
        const val START_FEN = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1"

        fun startingPosition(): ChessBoard = fromFen(START_FEN)

        fun squareToAlgebraic(sq: Int): String {
            val file = 'a' + (sq % 8)
            val rank = '8' - (sq / 8)
            return "$file$rank"
        }

        fun algebraicToSquare(alg: String): Int {
            if (alg.length < 2) return -1
            val file = alg[0] - 'a'
            val rank = '8' - alg[1]
            if (file !in 0..7 || rank !in 0..7) return -1
            return rank * 8 + file
        }

        fun fromFen(fen: String): ChessBoard {
            val parts = fen.trim().split(Regex("\\s+"))
            val arr = CharArray(64) { '.' }
            var sq = 0
            for (ch in parts[0]) {
                when {
                    ch == '/' -> Unit
                    ch in '1'..'8' -> sq += (ch - '0')
                    else -> if (sq < 64) {
                        arr[sq] = ch
                        sq++
                    }
                }
            }
            val wtm = parts.getOrNull(1)?.equals("w", ignoreCase = true) ?: true
            val castling = parts.getOrNull(2)?.takeIf { it != "-" } ?: ""
            val ep = parts.getOrNull(3)?.takeIf { it != "-" }?.let { algebraicToSquare(it) } ?: -1
            val half = parts.getOrNull(4)?.toIntOrNull() ?: 0
            val full = parts.getOrNull(5)?.toIntOrNull() ?: 1
            return ChessBoard(arr, wtm, castling, ep, half, full)
        }

        fun isWhitePiece(c: Char): Boolean = c in 'A'..'Z'
        fun isBlackPiece(c: Char): Boolean = c in 'a'..'z'

        fun detectOpening(uciMoves: List<String>): Pair<String, String> {
            val line = uciMoves.take(10).joinToString(" ")
            val book = listOf(
                "e2e4 c7c6 d2d4 d7d5 e4e5" to ("B12" to "Caro-Kann: Advance"),
                "e2e4 c7c6 d2d4 d7d5 e4d5 c6d5" to ("B13" to "Caro-Kann: Exchange"),
                "e2e4 c7c6 d2d4 d7d5 b1c3 d5e4" to ("B15" to "Caro-Kann: Main Line"),
                "e2e4 c7c6 d2d4 d7d5 b1d2" to ("B12" to "Caro-Kann: Modern"),
                "e2e4 c7c6" to ("B10" to "Caro-Kann Defense"),
                "e2e4 c7c5 g1f3 d7d6 d2d4" to ("B54" to "Sicilian: Open"),
                "e2e4 c7c5" to ("B20" to "Sicilian Defense"),
                "e2e4 e7e6 d2d4 d7d5" to ("C00" to "French Defense"),
                "e2e4 e7e6" to ("C00" to "French Defense"),
                "e2e4 e7e5 g1f3 b8c6 f1b5" to ("C60" to "Ruy Lopez"),
                "e2e4 e7e5 g1f3 b8c6 f1c4" to ("C50" to "Italian Game"),
                "e2e4 e7e5 g1f3 g8f6" to ("C42" to "Petrov Defense"),
                "e2e4 e7e5 d2d4" to ("C21" to "Center Game"),
                "e2e4 d7d5" to ("B01" to "Scandinavian Defense"),
                "d2d4 d7d5 c2c4" to ("D06" to "Queen's Gambit"),
                "d2d4 d7d5 c1f4" to ("D02" to "London System"),
                "d2d4 g8f6 c2c4 g7g6" to ("E60" to "King's Indian Defense"),
                "d2d4 g8f6 c2c4 e7e6" to ("E00" to "Indian Defense"),
                "c2c4" to ("A10" to "English Opening"),
                "g1f3" to ("A04" to "Reti Opening")
            )
            for ((prefix, info) in book) {
                if (line.startsWith(prefix)) return info
            }
            return "A00" to "Custom / Unclassified"
        }
    }

    fun toFen(): String {
        val sb = StringBuilder()
        for (r in 0..7) {
            var empty = 0
            for (c in 0..7) {
                val p = board[r * 8 + c]
                if (p == '.') {
                    empty++
                } else {
                    if (empty > 0) {
                        sb.append(empty)
                        empty = 0
                    }
                    sb.append(p)
                }
            }
            if (empty > 0) sb.append(empty)
            if (r < 7) sb.append('/')
        }
        sb.append(if (whiteToMove) " w " else " b ")
        sb.append(castling.ifEmpty { "-" })
        sb.append(' ')
        sb.append(if (enPassantSq in 0..63) squareToAlgebraic(enPassantSq) else "-")
        sb.append(" $halfMoveClock $fullMoveNumber")
        return sb.toString()
    }

    fun recoverFromScan(scanned: CharArray, fallbackWhiteToMove: Boolean): RescanRecovery {
        val baseMatches = colorOccMatches(board, scanned)
        if (baseMatches == 64) {
            return RescanRecovery(this, emptyList(), "IN_SYNC")
        }

        val legal1 = generateLegalMoves()
        var best1Move: ChessMove? = null
        var best1Board: ChessBoard? = null
        var best1Color = -1
        var best1Exact = -1

        for (m in legal1) {
            val next = makeMove(m)
            val cMatch = colorOccMatches(next.board, scanned)
            val eMatch = pieceExactMatches(next.board, scanned) +
                if (m.promotion == 'Q' || m.promotion == 'q') 1 else 0
            if (cMatch > best1Color || (cMatch == best1Color && eMatch > best1Exact)) {
                best1Color = cMatch
                best1Exact = eMatch
                best1Move = m
                best1Board = next
            }
        }
        if (best1Move != null && best1Board != null && best1Color >= 63 && best1Color > baseMatches) {
            return RescanRecovery(best1Board, listOf(best1Move), "1PLY")
        }

        var best2Moves: List<ChessMove>? = null
        var best2Board: ChessBoard? = null
        var best2Color = -1
        var best2Exact = -1

        for (m1 in legal1) {
            val b1 = makeMove(m1)
            for (m2 in b1.generateLegalMoves()) {
                val b2 = b1.makeMove(m2)
                val cMatch = colorOccMatches(b2.board, scanned)
                if (cMatch < 63 || cMatch <= baseMatches) continue
                val eMatch = pieceExactMatches(b2.board, scanned) +
                    (if (m1.promotion == 'Q' || m1.promotion == 'q') 1 else 0) +
                    (if (m2.promotion == 'Q' || m2.promotion == 'q') 1 else 0)
                if (cMatch > best2Color || (cMatch == best2Color && eMatch > best2Exact)) {
                    best2Color = cMatch
                    best2Exact = eMatch
                    best2Moves = listOf(m1, m2)
                    best2Board = b2
                }
            }
        }
        if (best2Moves != null && best2Board != null) {
            return RescanRecovery(best2Board, best2Moves, "2PLY")
        }

        // If the side-to-move drifted by 1 ply, check if flipping turn yields an exact 64/64 single-move match
        val flippedBase = copy(whiteToMove = !whiteToMove, enPassantSq = -1)
        if (flippedBase.isEngineLegalPosition()) {
            var bestFlipMove: ChessMove? = null
            var bestFlipBoard: ChessBoard? = null
            var bestFlipExact = -1
            for (m in flippedBase.generateLegalMoves()) {
                val next = flippedBase.makeMove(m)
                if (colorOccMatches(next.board, scanned) == 64) {
                    val eMatch = pieceExactMatches(next.board, scanned) +
                        if (m.promotion == 'Q' || m.promotion == 'q') 1 else 0
                    if (eMatch > bestFlipExact) {
                        bestFlipExact = eMatch
                        bestFlipMove = m
                        bestFlipBoard = next
                    }
                }
            }
            if (bestFlipMove != null && bestFlipBoard != null) {
                return RescanRecovery(bestFlipBoard, listOf(bestFlipMove), "1PLY_FLIPPED")
            }
        }

        return RescanRecovery(fromRescan(scanned, fallbackWhiteToMove), emptyList(), "FULL_RESCAN")
    }

    fun fromRescan(scanned: CharArray, preferredWhiteToMove: Boolean): ChessBoard {
        val clean = CharArray(64) { i -> if (i < scanned.size) scanned[i] else '.' }

        // Prevent illegal pawns on rank 8 (0..7) or rank 1 (56..63) from crashing Stockfish
        for (sq in 0..63) {
            val rank = sq / 8
            if ((rank == 0 || rank == 7) && (clean[sq] == 'P' || clean[sq] == 'p')) {
                val prev = board[sq]
                val isWhite = clean[sq] == 'P'
                clean[sq] = if (prev != '.' && isWhitePiece(prev) == isWhite && prev.lowercaseChar() != 'p') {
                    prev
                } else if (isWhite) {
                    'R'
                } else {
                    'r'
                }
            }
        }

        val castleSb = StringBuilder()
        if (clean[60] == 'K' && clean[63] == 'R') castleSb.append('K')
        if (clean[60] == 'K' && clean[56] == 'R') castleSb.append('Q')
        if (clean[4] == 'k' && clean[7] == 'r') castleSb.append('k')
        if (clean[4] == 'k' && clean[0] == 'r') castleSb.append('q')

        val candidate = ChessBoard(
            board = clean,
            whiteToMove = preferredWhiteToMove,
            castling = castleSb.toString(),
            enPassantSq = -1,
            halfMoveClock = 0,
            fullMoveNumber = fullMoveNumber
        )

        // Prefer a side-to-move where the non-moving side's king is not immediately capturable
        return if (candidate.isInCheck(white = !preferredWhiteToMove) &&
            !candidate.isInCheck(white = preferredWhiteToMove)
        ) {
            candidate.copy(whiteToMove = !preferredWhiteToMove)
        } else {
            candidate
        }
    }

    /**
     * Manual turn override: always flips the side to move (clearing en passant),
     * even if a noisy rescan left the opponent king appearing in check.
     */
    fun withFlippedTurnSafe(): ChessBoard {
        return copy(whiteToMove = !whiteToMove, enPassantSq = -1)
    }

    /**
     * Returns true iff this board can safely be sent to native UCI Stockfish
     * (both kings present, no pawns on rank 1 or 8, and non-moving king not in check).
     */
    fun isEngineLegalPosition(): Boolean {
        if (findKing(true) < 0 || findKing(false) < 0) return false
        for (sq in 0..7) {
            if (board[sq] == 'P' || board[sq] == 'p') return false
        }
        for (sq in 56..63) {
            if (board[sq] == 'P' || board[sq] == 'p') return false
        }
        if (isInCheck(white = !whiteToMove)) return false
        return true
    }

    private fun squareBucket(c: Char): Int = when {
        c == '.' -> 0
        isWhitePiece(c) -> 1
        else -> 2
    }

    private fun colorOccMatches(a: CharArray, b: CharArray): Int {
        var matches = 0
        for (i in 0..63) {
            if (squareBucket(a[i]) == squareBucket(b[i])) matches++
        }
        return matches
    }

    private fun pieceExactMatches(a: CharArray, b: CharArray): Int {
        var matches = 0
        for (i in 0..63) {
            if (a[i] == b[i]) matches++
        }
        return matches
    }

    fun findKing(white: Boolean): Int {
        val target = if (white) 'K' else 'k'
        for (i in 0..63) if (board[i] == target) return i
        return -1
    }

    fun isInCheck(white: Boolean = whiteToMove): Boolean {
        val kingSq = findKing(white)
        if (kingSq < 0) return false
        return isSquareAttacked(kingSq, byWhite = !white)
    }

    fun isSquareAttacked(sq: Int, byWhite: Boolean): Boolean {
        val r = sq / 8
        val c = sq % 8

        val pawnRow = if (byWhite) r + 1 else r - 1
        val pawnChar = if (byWhite) 'P' else 'p'
        if (pawnRow in 0..7) {
            if (c - 1 >= 0 && board[pawnRow * 8 + (c - 1)] == pawnChar) return true
            if (c + 1 <= 7 && board[pawnRow * 8 + (c + 1)] == pawnChar) return true
        }

        val knightChar = if (byWhite) 'N' else 'n'
        val kdr = intArrayOf(-2, -2, -1, -1, 1, 1, 2, 2)
        val kdc = intArrayOf(-1, 1, -2, 2, -2, 2, -1, 1)
        for (i in 0..7) {
            val nr = r + kdr[i]
            val nc = c + kdc[i]
            if (nr in 0..7 && nc in 0..7 && board[nr * 8 + nc] == knightChar) return true
        }

        val kingChar = if (byWhite) 'K' else 'k'
        for (dr in -1..1) {
            for (dc in -1..1) {
                if (dr == 0 && dc == 0) continue
                val nr = r + dr
                val nc = c + dc
                if (nr in 0..7 && nc in 0..7 && board[nr * 8 + nc] == kingChar) return true
            }
        }

        val rookChar = if (byWhite) 'R' else 'r'
        val queenChar = if (byWhite) 'Q' else 'q'
        val orthoDr = intArrayOf(-1, 1, 0, 0)
        val orthoDc = intArrayOf(0, 0, -1, 1)
        for (d in 0..3) {
            var nr = r + orthoDr[d]
            var nc = c + orthoDc[d]
            while (nr in 0..7 && nc in 0..7) {
                val p = board[nr * 8 + nc]
                if (p != '.') {
                    if (p == rookChar || p == queenChar) return true
                    break
                }
                nr += orthoDr[d]
                nc += orthoDc[d]
            }
        }

        val bishopChar = if (byWhite) 'B' else 'b'
        val diagDr = intArrayOf(-1, -1, 1, 1)
        val diagDc = intArrayOf(-1, 1, -1, 1)
        for (d in 0..3) {
            var nr = r + diagDr[d]
            var nc = c + diagDc[d]
            while (nr in 0..7 && nc in 0..7) {
                val p = board[nr * 8 + nc]
                if (p != '.') {
                    if (p == bishopChar || p == queenChar) return true
                    break
                }
                nr += diagDr[d]
                nc += diagDc[d]
            }
        }
        return false
    }

    fun generateLegalMoves(): List<ChessMove> {
        val pseudo = generatePseudoLegalMoves()
        val legal = ArrayList<ChessMove>(pseudo.size)
        for (m in pseudo) {
            val next = makeMove(m)
            if (!next.isInCheck(whiteToMove)) {
                legal.add(m)
            }
        }
        return legal
    }

    private fun isFriendly(p: Char): Boolean =
        if (whiteToMove) isWhitePiece(p) else isBlackPiece(p)

    private fun isEnemy(p: Char): Boolean =
        if (whiteToMove) isBlackPiece(p) else isWhitePiece(p)

    private fun generatePseudoLegalMoves(): List<ChessMove> {
        val moves = ArrayList<ChessMove>(48)
        for (sq in 0..63) {
            val p = board[sq]
            if (p == '.' || !isFriendly(p)) continue
            val r = sq / 8
            val c = sq % 8
            when (p.lowercaseChar()) {
                'p' -> {
                    val dir = if (whiteToMove) -1 else 1
                    val startRank = if (whiteToMove) 6 else 1
                    val promoRank = if (whiteToMove) 0 else 7
                    val oneStepR = r + dir
                    if (oneStepR in 0..7) {
                        val oneSq = oneStepR * 8 + c
                        if (board[oneSq] == '.') {
                            if (oneStepR == promoRank) {
                                addPromotions(moves, sq, oneSq)
                            } else {
                                moves.add(ChessMove(sq, oneSq))
                                if (r == startRank) {
                                    val twoSq = (r + 2 * dir) * 8 + c
                                    if (board[twoSq] == '.') {
                                        moves.add(ChessMove(sq, twoSq))
                                    }
                                }
                            }
                        }
                        for (dc in intArrayOf(-1, 1)) {
                            val nc = c + dc
                            if (nc in 0..7) {
                                val capSq = oneStepR * 8 + nc
                                if (isEnemy(board[capSq])) {
                                    if (oneStepR == promoRank) {
                                        addPromotions(moves, sq, capSq)
                                    } else {
                                        moves.add(ChessMove(sq, capSq))
                                    }
                                } else if (capSq == enPassantSq) {
                                    moves.add(ChessMove(sq, capSq, isEnPassant = true))
                                }
                            }
                        }
                    }
                }
                'n' -> {
                    val drs = intArrayOf(-2, -2, -1, -1, 1, 1, 2, 2)
                    val dcs = intArrayOf(-1, 1, -2, 2, -2, 2, -1, 1)
                    for (i in 0..7) {
                        val nr = r + drs[i]
                        val nc = c + dcs[i]
                        if (nr in 0..7 && nc in 0..7) {
                            val dst = nr * 8 + nc
                            if (!isFriendly(board[dst])) moves.add(ChessMove(sq, dst))
                        }
                    }
                }
                'b' -> addSliderMoves(moves, sq, intArrayOf(-1, -1, 1, 1), intArrayOf(-1, 1, -1, 1))
                'r' -> addSliderMoves(moves, sq, intArrayOf(-1, 1, 0, 0), intArrayOf(0, 0, -1, 1))
                'q' -> addSliderMoves(
                    moves, sq,
                    intArrayOf(-1, -1, 1, 1, -1, 1, 0, 0),
                    intArrayOf(-1, 1, -1, 1, 0, 0, -1, 1)
                )
                'k' -> {
                    for (dr in -1..1) {
                        for (dc in -1..1) {
                            if (dr == 0 && dc == 0) continue
                            val nr = r + dr
                            val nc = c + dc
                            if (nr in 0..7 && nc in 0..7) {
                                val dst = nr * 8 + nc
                                if (!isFriendly(board[dst])) moves.add(ChessMove(sq, dst))
                            }
                        }
                    }
                    if (whiteToMove && sq == 60 && !isSquareAttacked(60, byWhite = false)) {
                        if ('K' in castling && board[61] == '.' && board[62] == '.' && board[63] == 'R' &&
                            !isSquareAttacked(61, byWhite = false) && !isSquareAttacked(62, byWhite = false)
                        ) {
                            moves.add(ChessMove(60, 62, isCastleKing = true))
                        }
                        if ('Q' in castling && board[59] == '.' && board[58] == '.' && board[57] == '.' && board[56] == 'R' &&
                            !isSquareAttacked(59, byWhite = false) && !isSquareAttacked(58, byWhite = false)
                        ) {
                            moves.add(ChessMove(60, 58, isCastleQueen = true))
                        }
                    } else if (!whiteToMove && sq == 4 && !isSquareAttacked(4, byWhite = true)) {
                        if ('k' in castling && board[5] == '.' && board[6] == '.' && board[7] == 'r' &&
                            !isSquareAttacked(5, byWhite = true) && !isSquareAttacked(6, byWhite = true)
                        ) {
                            moves.add(ChessMove(4, 6, isCastleKing = true))
                        }
                        if ('q' in castling && board[3] == '.' && board[2] == '.' && board[1] == '.' && board[0] == 'r' &&
                            !isSquareAttacked(3, byWhite = true) && !isSquareAttacked(2, byWhite = true)
                        ) {
                            moves.add(ChessMove(4, 2, isCastleQueen = true))
                        }
                    }
                }
            }
        }
        return moves
    }

    private fun addPromotions(moves: MutableList<ChessMove>, from: Int, to: Int) {
        val pieces = if (whiteToMove) charArrayOf('Q', 'R', 'B', 'N') else charArrayOf('q', 'r', 'b', 'n')
        for (promo in pieces) moves.add(ChessMove(from, to, promotion = promo))
    }

    private fun addSliderMoves(moves: MutableList<ChessMove>, sq: Int, drs: IntArray, dcs: IntArray) {
        val r = sq / 8
        val c = sq % 8
        for (d in drs.indices) {
            var nr = r + drs[d]
            var nc = c + dcs[d]
            while (nr in 0..7 && nc in 0..7) {
                val dst = nr * 8 + nc
                val p = board[dst]
                if (p == '.') {
                    moves.add(ChessMove(sq, dst))
                } else {
                    if (isEnemy(p)) moves.add(ChessMove(sq, dst))
                    break
                }
                nr += drs[d]
                nc += dcs[d]
            }
        }
    }

    fun makeMove(move: ChessMove): ChessBoard {
        val next = board.copyOf()
        val moving = next[move.from]
        val captured = next[move.to]

        next[move.from] = '.'
        next[move.to] = move.promotion ?: moving

        if (move.isEnPassant) {
            val capSq = if (whiteToMove) move.to + 8 else move.to - 8
            next[capSq] = '.'
        }
        if (move.isCastleKing) {
            if (whiteToMove) {
                next[63] = '.'
                next[61] = 'R'
            } else {
                next[7] = '.'
                next[5] = 'r'
            }
        }
        if (move.isCastleQueen) {
            if (whiteToMove) {
                next[56] = '.'
                next[59] = 'R'
            } else {
                next[0] = '.'
                next[3] = 'r'
            }
        }

        var newCastling = castling
        if (moving == 'K') newCastling = newCastling.replace("K", "").replace("Q", "")
        if (moving == 'k') newCastling = newCastling.replace("k", "").replace("q", "")
        if (move.from == 63 || move.to == 63) newCastling = newCastling.replace("K", "")
        if (move.from == 56 || move.to == 56) newCastling = newCastling.replace("Q", "")
        if (move.from == 7 || move.to == 7) newCastling = newCastling.replace("k", "")
        if (move.from == 0 || move.to == 0) newCastling = newCastling.replace("q", "")

        val newEp = if (moving.lowercaseChar() == 'p' && abs(move.to - move.from) == 16) {
            (move.from + move.to) / 2
        } else {
            -1
        }

        val resetHalf = moving.lowercaseChar() == 'p' || captured != '.' || move.isEnPassant
        val newHalf = if (resetHalf) 0 else halfMoveClock + 1
        val newFull = if (!whiteToMove) fullMoveNumber + 1 else fullMoveNumber

        return ChessBoard(
            board = next,
            whiteToMove = !whiteToMove,
            castling = newCastling,
            enPassantSq = newEp,
            halfMoveClock = newHalf,
            fullMoveNumber = newFull
        )
    }

    fun uciToMove(uci: String): ChessMove? {
        if (uci.length < 4) return null
        val from = algebraicToSquare(uci.substring(0, 2))
        val to = algebraicToSquare(uci.substring(2, 4))
        val promo = uci.getOrNull(4)?.lowercaseChar()
        return generateLegalMoves().firstOrNull { m ->
            m.from == from && m.to == to &&
                (promo == null || m.promotion?.lowercaseChar() == promo)
        }
    }

    fun moveToSan(move: ChessMove): String {
        if (move.isCastleKing) return "O-O" + suffixForMove(move)
        if (move.isCastleQueen) return "O-O-O" + suffixForMove(move)

        val piece = board[move.from]
        val isPawn = piece.lowercaseChar() == 'p'
        val isCapture = board[move.to] != '.' || move.isEnPassant
        val sb = StringBuilder()

        if (!isPawn) {
            sb.append(piece.uppercaseChar())
            val others = generateLegalMoves().filter {
                it.from != move.from && it.to == move.to && board[it.from] == piece
            }
            if (others.isNotEmpty()) {
                val sameFile = others.any { it.from % 8 == move.from % 8 }
                val sameRank = others.any { it.from / 8 == move.from / 8 }
                if (!sameFile) {
                    sb.append('a' + (move.from % 8))
                } else if (!sameRank) {
                    sb.append('8' - (move.from / 8))
                } else {
                    sb.append(squareToAlgebraic(move.from))
                }
            }
        } else if (isCapture) {
            sb.append('a' + (move.from % 8))
        }

        if (isCapture) sb.append('x')
        sb.append(squareToAlgebraic(move.to))
        if (move.promotion != null) {
            sb.append('=')
            sb.append(move.promotion.uppercaseChar())
        }
        sb.append(suffixForMove(move))
        return sb.toString()
    }

    private fun suffixForMove(move: ChessMove): String {
        val next = makeMove(move)
        if (!next.isInCheck(next.whiteToMove)) return ""
        return if (next.generateLegalMoves().isEmpty()) "#" else "+"
    }

    fun gameStatus(): GameStatus {
        val moves = generateLegalMoves()
        if (moves.isEmpty()) {
            return if (isInCheck(whiteToMove)) {
                if (whiteToMove) GameStatus.CHECKMATE_BLACK_WINS else GameStatus.CHECKMATE_WHITE_WINS
            } else {
                GameStatus.STALEMATE
            }
        }
        if (halfMoveClock >= 100) return GameStatus.DRAW_FIFTY_MOVE
        return GameStatus.ONGOING
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ChessBoard) return false
        return board.contentEquals(other.board) &&
            whiteToMove == other.whiteToMove &&
            castling == other.castling &&
            enPassantSq == other.enPassantSq
    }

    override fun hashCode(): Int {
        var result = board.contentHashCode()
        result = 31 * result + whiteToMove.hashCode()
        result = 31 * result + castling.hashCode()
        result = 31 * result + enPassantSq
        return result
    }
}
