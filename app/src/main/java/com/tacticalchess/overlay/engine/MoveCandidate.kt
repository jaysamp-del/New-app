package com.tacticalchess.overlay.engine

data class MoveCandidate(
    val rank: Int,
    val uci: String,
    val san: String,
    val fromSq: Int,
    val toSq: Int,
    val cpForSideToMove: Int,
    val cpForWhite: Int,
    val mateIn: Int? = null,
    val winPct: Float,
    val effectivenessPct: Float,
    val tag: String,
    val pvLine: String = ""
)

data class AnalysisSnapshot(
    val fen: String,
    val depth: Int,
    val engineName: String,
    val whiteEvalCp: Int,
    val whiteMateIn: Int?,
    val candidates: List<MoveCandidate>
)
