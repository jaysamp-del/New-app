package com.tacticalchess.overlay.engine

import android.content.Context
import android.util.Log
import com.tacticalchess.overlay.chess.ChessBoard
import com.tacticalchess.overlay.chess.EvalMath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStreamWriter

class StockfishEngine(private val context: Context) {

    private val mutex = Mutex()
    private var process: Process? = null
    private var reader: BufferedReader? = null
    private var writer: BufferedWriter? = null
    var engineLabel: String = "Initializing..."
        private set
    private var isNativeReady = false

    suspend fun start(): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (isNativeReady && process?.isAlive == true) return@withLock true
            val binFile = File(context.applicationInfo.nativeLibraryDir, "libstockfish.so")
            if (!binFile.exists()) {
                Log.w(TAG, "libstockfish.so not found in ${binFile.parent}; using local Alpha-Beta fallback.")
                engineLabel = "Local Alpha-Beta (Fallback)"
                isNativeReady = false
                return@withLock false
            }
            try {
                binFile.setExecutable(true, false)
                val pb = ProcessBuilder(binFile.absolutePath)
                pb.redirectErrorStream(true)
                val proc = pb.start()
                val br = BufferedReader(InputStreamReader(proc.inputStream))
                val bw = BufferedWriter(OutputStreamWriter(proc.outputStream))
                process = proc
                reader = br
                writer = bw

                sendLine("uci")
                var name = "Stockfish Native"
                var line: String?
                while (br.readLine().also { line = it } != null) {
                    val l = line ?: break
                    if (l.startsWith("id name ")) {
                        name = l.removePrefix("id name ").trim()
                    }
                    if (l == "uciok") break
                }

                // Tuned for Samsung Galaxy S25 Ultra (Snapdragon 8 Elite): 2 cores, 64MB hash, MultiPV 4
                sendLine("setoption name Threads value 2")
                sendLine("setoption name Hash value 64")
                sendLine("setoption name MultiPV value 4")
                sendLine("isready")
                while (br.readLine().also { line = it } != null) {
                    if (line == "readyok") break
                }
                engineLabel = name
                isNativeReady = true
                true
            } catch (e: Exception) {
                Log.e(TAG, "Failed to launch native Stockfish; falling back to Kotlin engine", e)
                stopLocked()
                engineLabel = "Local Alpha-Beta (Fallback)"
                false
            }
        }
    }

    suspend fun analyze(board: ChessBoard, moveTimeMs: Int = 450): AnalysisSnapshot = withContext(Dispatchers.IO) {
        mutex.withLock {
            if (board.gameStatus() != com.tacticalchess.overlay.chess.GameStatus.ONGOING) {
                return@withLock AnalysisSnapshot(board.toFen(), 0, engineLabel, 0, null, emptyList())
            }
            if (!board.isEngineLegalPosition()) {
                Log.w(TAG, "Skipping native UCI for non-standard/forced-turn FEN: ${board.toFen()}")
                return@withLock analyzeFallback(board)
            }
            if (isNativeReady && process?.isAlive == true) {
                try {
                    return@withLock analyzeNativeLocked(board, moveTimeMs)
                } catch (e: Exception) {
                    Log.e(TAG, "Native Stockfish error during search, using fallback", e)
                    if (process?.isAlive != true) {
                        stopLocked()
                    }
                }
            }
            analyzeFallback(board)
        }
    }

    private fun analyzeNativeLocked(board: ChessBoard, moveTimeMs: Int): AnalysisSnapshot {
        val fen = board.toFen()
        val proc = process
        val br = reader
        if (proc == null || !proc.isAlive || br == null) {
            isNativeReady = false
            return analyzeFallback(board)
        }

        sendLine("position fen $fen")
        sendLine("go movetime $moveTimeMs")

        // Watchdog ensures readLine() can never stall the overlay mutex indefinitely
        val searchDone = java.util.concurrent.atomic.AtomicBoolean(false)
        val watchdog = Thread {
            try {
                Thread.sleep((moveTimeMs + 2500L).coerceAtLeast(3000L))
                if (!searchDone.get()) {
                    Log.w(TAG, "Stockfish search watchdog triggered; sending stop")
                    try {
                        sendLine("stop")
                    } catch (_: Exception) {
                    }
                    Thread.sleep(1000L)
                    if (!searchDone.get()) {
                        Log.e(TAG, "Stockfish did not respond to stop; destroying process")
                        try {
                            proc.destroyForcibly()
                        } catch (_: Exception) {
                        }
                    }
                }
            } catch (_: InterruptedException) {
            }
        }.apply {
            isDaemon = true
            start()
        }

        data class RawPv(val rank: Int, val depth: Int, val cp: Int, val mate: Int?, val pv: List<String>)
        val pvMap = LinkedHashMap<Int, RawPv>()
        var maxDepth = 1
        var sawBestMove = false

        try {
            var line: String?
            while (br.readLine().also { line = it } != null) {
                val l = line ?: break
                if (l.startsWith("info ") && l.contains(" pv ") && l.contains(" score ")) {
                    val parsed = parseInfoLine(l)
                    if (parsed != null) {
                        pvMap[parsed.rank] = RawPv(parsed.rank, parsed.depth, parsed.cp, parsed.mate, parsed.pv)
                        if (parsed.depth > maxDepth) maxDepth = parsed.depth
                    }
                }
                if (l.startsWith("bestmove ")) {
                    sawBestMove = true
                    break
                }
            }
        } finally {
            searchDone.set(true)
            watchdog.interrupt()
        }

        if (!sawBestMove && !proc.isAlive) {
            stopLocked()
        }
        if (pvMap.isEmpty()) return analyzeFallback(board)

        val sorted = pvMap.values.sortedBy { it.rank }
        val top = sorted.first()
        val bestCp = top.mate?.let { EvalMath.mateToCp(it) } ?: top.cp
        val bestWinPct = EvalMath.cpToWinPercent(bestCp)

        val candidates = ArrayList<MoveCandidate>()
        for (raw in sorted.take(4)) {
            val firstUci = raw.pv.firstOrNull() ?: continue
            val move = board.uciToMove(firstUci) ?: continue
            val moveCp = raw.mate?.let { EvalMath.mateToCp(it) } ?: raw.cp
            val winPct = EvalMath.cpToWinPercent(moveCp)
            val effPct = EvalMath.effectivenessPercent(bestWinPct, winPct)
            val whiteCp = if (board.whiteToMove) moveCp else -moveCp
            candidates.add(
                MoveCandidate(
                    rank = candidates.size + 1,
                    uci = firstUci,
                    san = board.moveToSan(move),
                    fromSq = move.from,
                    toSq = move.to,
                    cpForSideToMove = moveCp,
                    cpForWhite = whiteCp,
                    mateIn = raw.mate,
                    winPct = winPct,
                    effectivenessPct = effPct,
                    tag = EvalMath.tacticalTag(board, move),
                    pvLine = raw.pv.take(5).joinToString(" ")
                )
            )
        }

        val whiteEval = candidates.firstOrNull()?.cpForWhite ?: 0
        val whiteMate = top.mate?.let { if (board.whiteToMove) it else -it }

        return AnalysisSnapshot(
            fen = fen,
            depth = maxDepth,
            engineName = engineLabel,
            whiteEvalCp = whiteEval,
            whiteMateIn = whiteMate,
            candidates = candidates
        )
    }

    private data class ParsedInfo(val rank: Int, val depth: Int, val cp: Int, val mate: Int?, val pv: List<String>)

    private fun parseInfoLine(line: String): ParsedInfo? {
        val tokens = line.split(' ').filter { it.isNotEmpty() }
        var rank = 1
        var depth = 1
        var cp = 0
        var mate: Int? = null
        var pvIndex = -1
        var i = 0
        while (i < tokens.size) {
            when (tokens[i]) {
                "depth" -> if (i + 1 < tokens.size) depth = tokens[++i].toIntOrNull() ?: 1
                "multipv" -> if (i + 1 < tokens.size) rank = tokens[++i].toIntOrNull() ?: 1
                "score" -> {
                    if (i + 2 < tokens.size) {
                        val kind = tokens[++i]
                        val value = tokens[++i].toIntOrNull() ?: 0
                        if (kind == "cp") {
                            cp = value
                            mate = null
                        } else if (kind == "mate") {
                            mate = value
                            cp = EvalMath.mateToCp(value)
                        }
                    }
                }
                "pv" -> {
                    pvIndex = i + 1
                    break
                }
            }
            i++
        }
        if (pvIndex < 0 || pvIndex >= tokens.size) return null
        return ParsedInfo(rank, depth, cp, mate, tokens.subList(pvIndex, tokens.size))
    }

    private fun sendLine(cmd: String) {
        val bw = writer ?: return
        bw.write(cmd)
        bw.newLine()
        bw.flush()
    }

    suspend fun stop() = withContext(Dispatchers.IO) {
        mutex.withLock { stopLocked() }
    }

    private fun stopLocked() {
        try {
            sendLine("quit")
        } catch (_: Exception) {
        }
        try {
            process?.destroy()
        } catch (_: Exception) {
        }
        process = null
        reader = null
        writer = null
        isNativeReady = false
    }

    private fun analyzeFallback(board: ChessBoard): AnalysisSnapshot {
        val legal = board.generateLegalMoves()
        if (legal.isEmpty()) {
            return AnalysisSnapshot(board.toFen(), 0, engineLabel, 0, null, emptyList())
        }
        val scored = legal.map { move ->
            val next = board.makeMove(move)
            val score = -alphaBeta(next, depth = 2, alpha = -99999, beta = 99999)
            move to score
        }.sortedByDescending { it.second }

        val topScore = scored.first().second
        val bestWin = EvalMath.cpToWinPercent(topScore)
        val candidates = scored.take(4).mapIndexed { idx, (move, score) ->
            val win = EvalMath.cpToWinPercent(score)
            val eff = EvalMath.effectivenessPercent(bestWin, win)
            val whiteCp = if (board.whiteToMove) score else -score
            MoveCandidate(
                rank = idx + 1,
                uci = move.toUci(),
                san = board.moveToSan(move),
                fromSq = move.from,
                toSq = move.to,
                cpForSideToMove = score,
                cpForWhite = whiteCp,
                mateIn = null,
                winPct = win,
                effectivenessPct = eff,
                tag = EvalMath.tacticalTag(board, move),
                pvLine = move.toUci()
            )
        }
        return AnalysisSnapshot(
            fen = board.toFen(),
            depth = 3,
            engineName = engineLabel,
            whiteEvalCp = candidates.first().cpForWhite,
            whiteMateIn = null,
            candidates = candidates
        )
    }

    private fun alphaBeta(board: ChessBoard, depth: Int, alpha: Int, beta: Int): Int {
        if (depth == 0) return evaluateStatic(board)
        val moves = board.generateLegalMoves()
        if (moves.isEmpty()) {
            return if (board.isInCheck(board.whiteToMove)) -9000 - depth else 0
        }
        var a = alpha
        for (m in moves) {
            val score = -alphaBeta(board.makeMove(m), depth - 1, -beta, -a)
            if (score >= beta) return beta
            if (score > a) a = score
        }
        return a
    }

    private fun evaluateStatic(board: ChessBoard): Int {
        var score = 0
        for (sq in 0..63) {
            val p = board.board[sq]
            if (p == '.') continue
            val r = sq / 8
            val c = sq % 8
            val centerBonus = if (r in 2..5 && c in 2..5) 15 else 0
            val v = when (p.lowercaseChar()) {
                'p' -> 100
                'n' -> 320 + centerBonus
                'b' -> 330 + centerBonus
                'r' -> 500
                'q' -> 900
                'k' -> 0
                else -> 0
            }
            score += if (ChessBoard.isWhitePiece(p)) v else -v
        }
        return if (board.whiteToMove) score else -score
    }

    companion object {
        private const val TAG = "StockfishEngine"
    }
}
