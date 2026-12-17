package com.tacticalchess.overlay.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.tacticalchess.overlay.engine.MoveCandidate
import org.json.JSONArray
import org.json.JSONObject

data class GameSessionRecord(
    val id: Long = 0,
    val timestampMs: Long,
    val playerColor: String,
    val opponentLabel: String,
    val openingEco: String,
    val openingName: String,
    val moveCount: Int,
    val avgEffectiveness: Float,
    val blunderCount: Int,
    val pgn: String
)

data class MoveTelemetryRecord(
    val id: Long = 0,
    val gameId: Long,
    val plyNumber: Int,
    val fenBefore: String,
    val playedUci: String,
    val playedSan: String,
    val bestUci: String,
    val bestSan: String,
    val whiteEvalCp: Int,
    val effectivenessPct: Float,
    val label: String,
    val isPlayerMove: Boolean,
    val candidatesJson: String
) {
    fun parseCandidates(): List<MoveCandidate> {
        val list = ArrayList<MoveCandidate>()
        try {
            val arr = JSONArray(candidatesJson)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                list.add(
                    MoveCandidate(
                        rank = o.optInt("rank", i + 1),
                        uci = o.optString("uci"),
                        san = o.optString("san"),
                        fromSq = o.optInt("fromSq"),
                        toSq = o.optInt("toSq"),
                        cpForSideToMove = o.optInt("cpSide"),
                        cpForWhite = o.optInt("cpWhite"),
                        mateIn = if (o.isNull("mate")) null else o.optInt("mate"),
                        winPct = o.optDouble("winPct", 50.0).toFloat(),
                        effectivenessPct = o.optDouble("effPct", 100.0).toFloat(),
                        tag = o.optString("tag", "Positional"),
                        pvLine = o.optString("pv", "")
                    )
                )
            }
        } catch (_: Exception) {
        }
        return list
    }

    companion object {
        fun encodeCandidates(candidates: List<MoveCandidate>): String {
            val arr = JSONArray()
            for (c in candidates) {
                val o = JSONObject()
                o.put("rank", c.rank)
                o.put("uci", c.uci)
                o.put("san", c.san)
                o.put("fromSq", c.fromSq)
                o.put("toSq", c.toSq)
                o.put("cpSide", c.cpForSideToMove)
                o.put("cpWhite", c.cpForWhite)
                if (c.mateIn != null) o.put("mate", c.mateIn) else o.put("mate", JSONObject.NULL)
                o.put("winPct", c.winPct.toDouble())
                o.put("effPct", c.effectivenessPct.toDouble())
                o.put("tag", c.tag)
                o.put("pv", c.pvLine)
                arr.put(o)
            }
            return arr.toString()
        }
    }
}

class HistoryDatabase(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE game_sessions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                timestamp_ms INTEGER NOT NULL,
                player_color TEXT NOT NULL,
                opponent_label TEXT NOT NULL,
                opening_eco TEXT NOT NULL,
                opening_name TEXT NOT NULL,
                move_count INTEGER NOT NULL,
                avg_effectiveness REAL NOT NULL,
                blunder_count INTEGER NOT NULL,
                pgn TEXT NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE move_records (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                game_id INTEGER NOT NULL,
                ply_number INTEGER NOT NULL,
                fen_before TEXT NOT NULL,
                played_uci TEXT NOT NULL,
                played_san TEXT NOT NULL,
                best_uci TEXT NOT NULL,
                best_san TEXT NOT NULL,
                white_eval_cp INTEGER NOT NULL,
                effectiveness_pct REAL NOT NULL,
                label TEXT NOT NULL,
                is_player_move INTEGER NOT NULL,
                candidates_json TEXT NOT NULL
            )
            """.trimIndent()
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        db.execSQL("DROP TABLE IF EXISTS move_records")
        db.execSQL("DROP TABLE IF EXISTS game_sessions")
        onCreate(db)
    }

    fun saveGameWithMoves(session: GameSessionRecord, moves: List<MoveTelemetryRecord>): Long {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val sv = ContentValues().apply {
                put("timestamp_ms", session.timestampMs)
                put("player_color", session.playerColor)
                put("opponent_label", session.opponentLabel)
                put("opening_eco", session.openingEco)
                put("opening_name", session.openingName)
                put("move_count", session.moveCount)
                put("avg_effectiveness", session.avgEffectiveness)
                put("blunder_count", session.blunderCount)
                put("pgn", session.pgn)
            }
            val gameId = db.insert("game_sessions", null, sv)
            for (m in moves) {
                val mv = ContentValues().apply {
                    put("game_id", gameId)
                    put("ply_number", m.plyNumber)
                    put("fen_before", m.fenBefore)
                    put("played_uci", m.playedUci)
                    put("played_san", m.playedSan)
                    put("best_uci", m.bestUci)
                    put("best_san", m.bestSan)
                    put("white_eval_cp", m.whiteEvalCp)
                    put("effectiveness_pct", m.effectivenessPct)
                    put("label", m.label)
                    put("is_player_move", if (m.isPlayerMove) 1 else 0)
                    put("candidates_json", m.candidatesJson)
                }
                db.insert("move_records", null, mv)
            }
            db.setTransactionSuccessful()
            return gameId
        } finally {
            db.endTransaction()
        }
    }

    fun listGames(): List<GameSessionRecord> {
        val out = ArrayList<GameSessionRecord>()
        val db = readableDatabase
        db.rawQuery("SELECT * FROM game_sessions ORDER BY timestamp_ms DESC", null).use { c ->
            while (c.moveToNext()) {
                out.add(
                    GameSessionRecord(
                        id = c.getLong(c.getColumnIndexOrThrow("id")),
                        timestampMs = c.getLong(c.getColumnIndexOrThrow("timestamp_ms")),
                        playerColor = c.getString(c.getColumnIndexOrThrow("player_color")),
                        opponentLabel = c.getString(c.getColumnIndexOrThrow("opponent_label")),
                        openingEco = c.getString(c.getColumnIndexOrThrow("opening_eco")),
                        openingName = c.getString(c.getColumnIndexOrThrow("opening_name")),
                        moveCount = c.getInt(c.getColumnIndexOrThrow("move_count")),
                        avgEffectiveness = c.getFloat(c.getColumnIndexOrThrow("avg_effectiveness")),
                        blunderCount = c.getInt(c.getColumnIndexOrThrow("blunder_count")),
                        pgn = c.getString(c.getColumnIndexOrThrow("pgn"))
                    )
                )
            }
        }
        return out
    }

    fun getMovesForGame(gameId: Long): List<MoveTelemetryRecord> {
        val out = ArrayList<MoveTelemetryRecord>()
        val db = readableDatabase
        db.rawQuery(
            "SELECT * FROM move_records WHERE game_id = ? ORDER BY ply_number ASC",
            arrayOf(gameId.toString())
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    MoveTelemetryRecord(
                        id = c.getLong(c.getColumnIndexOrThrow("id")),
                        gameId = c.getLong(c.getColumnIndexOrThrow("game_id")),
                        plyNumber = c.getInt(c.getColumnIndexOrThrow("ply_number")),
                        fenBefore = c.getString(c.getColumnIndexOrThrow("fen_before")),
                        playedUci = c.getString(c.getColumnIndexOrThrow("played_uci")),
                        playedSan = c.getString(c.getColumnIndexOrThrow("played_san")),
                        bestUci = c.getString(c.getColumnIndexOrThrow("best_uci")),
                        bestSan = c.getString(c.getColumnIndexOrThrow("best_san")),
                        whiteEvalCp = c.getInt(c.getColumnIndexOrThrow("white_eval_cp")),
                        effectivenessPct = c.getFloat(c.getColumnIndexOrThrow("effectiveness_pct")),
                        label = c.getString(c.getColumnIndexOrThrow("label")),
                        isPlayerMove = c.getInt(c.getColumnIndexOrThrow("is_player_move")) == 1,
                        candidatesJson = c.getString(c.getColumnIndexOrThrow("candidates_json"))
                    )
                )
            }
        }
        return out
    }

    fun deleteGame(gameId: Long) {
        val db = writableDatabase
        db.delete("move_records", "game_id = ?", arrayOf(gameId.toString()))
        db.delete("game_sessions", "id = ?", arrayOf(gameId.toString()))
    }

    companion object {
        private const val DB_NAME = "chess_tactical_history.db"
        private const val DB_VERSION = 1
    }
}
