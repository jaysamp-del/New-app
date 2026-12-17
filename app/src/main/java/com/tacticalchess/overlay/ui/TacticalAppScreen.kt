package com.tacticalchess.overlay.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tacticalchess.overlay.chess.ChessBoard
import com.tacticalchess.overlay.chess.EvalMath
import com.tacticalchess.overlay.data.GameSessionRecord
import com.tacticalchess.overlay.data.HistoryDatabase
import com.tacticalchess.overlay.overlay.OverlayRuntimeState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

private val BgDark = Color(0xFF0B1120)
private val CardDark = Color(0xFF151F32)
private val AccentGreen = Color(0xFF10B981)
private val AccentBlue = Color(0xFF38BDF8)
private val AccentAmber = Color(0xFFF59E0B)
private val AccentRed = Color(0xFFEF4444)
private val TextMain = Color(0xFFF1F5F9)
private val TextMuted = Color(0xFF94A3B8)

@Composable
fun TacticalAppScreen(
    hasOverlayPermission: Boolean,
    hasNotificationPermission: Boolean,
    onRequestOverlayPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onLaunchOverlay: (playAsWhite: Boolean, opponent: String, moveTimeMs: Int) -> Unit,
    onStopOverlay: () -> Unit
) {
    val context = LocalContext.current
    val db = remember { HistoryDatabase(context) }
    val isRunning by OverlayRuntimeState.isRunning.collectAsState()
    val historyVersion by OverlayRuntimeState.historyVersion.collectAsState()

    var selectedTab by remember { mutableIntStateOf(0) }
    var selectedGameForReview by remember { mutableStateOf<GameSessionRecord?>(null) }

    val games = remember(historyVersion) { db.listGames() }

    Scaffold(
        containerColor = BgDark,
        bottomBar = {
            NavigationBar(containerColor = CardDark) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Text("HUD", fontWeight = FontWeight.Bold, color = TextMain) },
                    label = { Text("Launch", color = TextMuted) }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Text("${games.size}", fontWeight = FontWeight.Bold, color = AccentGreen) },
                    label = { Text("History", color = TextMuted) }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Text("REV", fontWeight = FontWeight.Bold, color = AccentBlue) },
                    label = { Text("Review", color = TextMuted) }
                )
            }
        }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            when (selectedTab) {
                0 -> LaunchTab(
                    isRunning = isRunning,
                    hasOverlayPermission = hasOverlayPermission,
                    hasNotificationPermission = hasNotificationPermission,
                    onRequestOverlayPermission = onRequestOverlayPermission,
                    onRequestNotificationPermission = onRequestNotificationPermission,
                    onLaunchOverlay = onLaunchOverlay,
                    onStopOverlay = onStopOverlay
                )
                1 -> HistoryTab(
                    games = games,
                    onOpenReview = { game ->
                        selectedGameForReview = game
                        selectedTab = 2
                    },
                    onCopyPgn = { pgn ->
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("Chess PGN", pgn))
                        Toast.makeText(context, "PGN copied", Toast.LENGTH_SHORT).show()
                    },
                    onDelete = { game ->
                        db.deleteGame(game.id)
                        if (selectedGameForReview?.id == game.id) selectedGameForReview = null
                        OverlayRuntimeState.bumpHistory()
                    }
                )
                2 -> ReviewTab(
                    game = selectedGameForReview ?: games.firstOrNull(),
                    db = db
                )
            }
        }
    }
}

@Composable
private fun LaunchTab(
    isRunning: Boolean,
    hasOverlayPermission: Boolean,
    hasNotificationPermission: Boolean,
    onRequestOverlayPermission: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onLaunchOverlay: (playAsWhite: Boolean, opponent: String, moveTimeMs: Int) -> Unit,
    onStopOverlay: () -> Unit
) {
    var playAsWhite by remember { mutableStateOf(true) }
    var opponent by remember { mutableStateOf("Chess.com Offline Bot") }
    var moveTimeMs by remember { mutableIntStateOf(450) }

    LazyColumn(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.fillMaxSize()
    ) {
        item {
            Text(
                text = "Chess Tactical HUD",
                color = TextMain,
                fontSize = 24.sp,
                fontWeight = FontWeight.Bold
            )
            Text(
                text = "Galaxy S25 Ultra Edition (ARM64 Offline Stockfish)",
                color = AccentGreen,
                fontSize = 13.sp
            )
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("1. Permissions", color = TextMain, fontWeight = FontWeight.Bold, fontSize = 15.sp)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (hasOverlayPermission) "Overlay Permission: Granted" else "Display Over Other Apps: Required",
                            color = if (hasOverlayPermission) AccentGreen else AccentAmber,
                            fontSize = 13.sp
                        )
                        if (!hasOverlayPermission) {
                            OutlinedButton(onClick = onRequestOverlayPermission) {
                                Text("Grant", color = TextMain)
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = if (hasNotificationPermission) "Service Notification: Granted" else "Service Notification: Required",
                            color = if (hasNotificationPermission) AccentGreen else AccentAmber,
                            fontSize = 13.sp
                        )
                        if (!hasNotificationPermission) {
                            OutlinedButton(onClick = onRequestNotificationPermission) {
                                Text("Grant", color = TextMain)
                            }
                        }
                    }
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("2. Offline Bot Session Setup", color = TextMain, fontWeight = FontWeight.Bold, fontSize = 15.sp)

                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilterChip(
                            selected = playAsWhite,
                            onClick = { playAsWhite = true },
                            label = { Text("Play White") }
                        )
                        FilterChip(
                            selected = !playAsWhite,
                            onClick = { playAsWhite = false },
                            label = { Text("Play Black") }
                        )
                    }

                    OutlinedTextField(
                        value = opponent,
                        onValueChange = { opponent = it },
                        label = { Text("Bot / Training Label") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Text("Engine Speed (Stockfish MultiPV 4):", color = TextMuted, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(250 to "Fast", 450 to "Balanced", 850 to "Deep").forEach { (ms, label) ->
                            FilterChip(
                                selected = moveTimeMs == ms,
                                onClick = { moveTimeMs = ms },
                                label = { Text("$label (${ms}ms)") }
                            )
                        }
                    }
                }
            }
        }

        item {
            if (!isRunning) {
                Button(
                    onClick = { onLaunchOverlay(playAsWhite, opponent.ifBlank { "Offline Bot" }, moveTimeMs) },
                    enabled = hasOverlayPermission,
                    colors = ButtonDefaults.buttonColors(containerColor = AccentGreen),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("Start Live Tactical Overlay", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Color.Black)
                }
            } else {
                Button(
                    onClick = onStopOverlay,
                    colors = ButtonDefaults.buttonColors(containerColor = AccentRed),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(54.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("Save Game & Stop Overlay", fontWeight = FontWeight.Bold, fontSize = 16.sp, color = Color.White)
                }
            }
        }

        item {
            Card(colors = CardDefaults.cardColors(containerColor = Color(0xFF172554))) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Quick Workflow", color = AccentBlue, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Text("1. Tap Start Live Tactical Overlay and allow screen capture.", color = TextMain, fontSize = 12.5.sp)
                    Text("2. Open Chess.com and start an offline Bot game.", color = TextMain, fontSize = 12.5.sp)
                    Text("3. Tap Grid on the floating pill once to snap the 8x8 frame onto your board.", color = TextMain, fontSize = 12.5.sp)
                    Text("4. Every move auto-updates arrows, effectiveness %, and logs to History.", color = TextMain, fontSize = 12.5.sp)
                    Text("Use strictly for offline bot training, never against human opponents.", color = AccentAmber, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun HistoryTab(
    games: List<GameSessionRecord>,
    onOpenReview: (GameSessionRecord) -> Unit,
    onCopyPgn: (String) -> Unit,
    onDelete: (GameSessionRecord) -> Unit
) {
    val avgEff = if (games.isNotEmpty()) games.map { it.avgEffectiveness }.average().toFloat() else 0f
    val totalBlunders = games.sumOf { it.blunderCount }
    val fmt = remember { SimpleDateFormat("MMM d, h:mm a", Locale.US) }

    Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("Training History", color = TextMain, fontSize = 22.sp, fontWeight = FontWeight.Bold)

        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StatTile("Games", "${games.size}", AccentBlue, Modifier.weight(1f))
            StatTile("Avg Eff", "${avgEff.toInt()}%", AccentGreen, Modifier.weight(1f))
            StatTile("Blunders", "$totalBlunders", AccentRed, Modifier.weight(1f))
        }

        if (games.isEmpty()) {
            Card(colors = CardDefaults.cardColors(containerColor = CardDark), modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "No saved games yet. Tap Save/X or New on the floating overlay pill after finishing a bot game.",
                    color = TextMuted,
                    modifier = Modifier.padding(16.dp),
                    fontSize = 13.sp
                )
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                items(games, key = { it.id }) { g ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = CardDark),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenReview(g) }
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "${g.openingEco} ${g.openingName}",
                                    color = TextMain,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 14.sp
                                )
                                Text(
                                    text = "${g.avgEffectiveness.toInt()}% Eff",
                                    color = if (g.avgEffectiveness >= 85f) AccentGreen else AccentAmber,
                                    fontWeight = FontWeight.Bold,
                                    fontFamily = FontFamily.Monospace
                                )
                            }
                            Text(
                                text = "${g.playerColor} vs ${g.opponentLabel} | ${g.moveCount} moves | ${g.blunderCount} blunders | ${fmt.format(Date(g.timestampMs))}",
                                color = TextMuted,
                                fontSize = 12.sp
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { onOpenReview(g) }) {
                                    Text("Review & Drill", fontSize = 12.sp, color = AccentGreen)
                                }
                                OutlinedButton(onClick = { onCopyPgn(g.pgn) }) {
                                    Text("Copy PGN", fontSize = 12.sp, color = TextMain)
                                }
                                OutlinedButton(onClick = { onDelete(g) }) {
                                    Text("Delete", fontSize = 12.sp, color = AccentRed)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StatTile(label: String, value: String, color: Color, modifier: Modifier) {
    Card(colors = CardDefaults.cardColors(containerColor = CardDark), modifier = modifier) {
        Column(modifier = Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(value, color = color, fontSize = 20.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            Text(label, color = TextMuted, fontSize = 11.sp)
        }
    }
}

@Composable
private fun ReviewTab(game: GameSessionRecord?, db: HistoryDatabase) {
    if (game == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Select a saved game from History to review moves.", color = TextMuted)
        }
        return
    }

    val allMoves = remember(game.id) { db.getMovesForGame(game.id) }
    var mistakesOnly by remember(game.id) { mutableStateOf(false) }
    val shownMoves = remember(allMoves, mistakesOnly) {
        if (mistakesOnly) allMoves.filter { it.isPlayerMove && it.effectivenessPct < 80f } else allMoves
    }
    var index by remember(game.id, mistakesOnly) { mutableIntStateOf(0) }

    val activeMove = shownMoves.getOrNull(index)
    val board = remember(activeMove) {
        if (activeMove != null) ChessBoard.fromFen(activeMove.fenBefore) else ChessBoard.startingPosition()
    }
    val playWhite = game.playerColor == "WHITE"

    LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.fillMaxSize()) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("${game.openingEco} ${game.openingName}", color = TextMain, fontWeight = FontWeight.Bold, fontSize = 16.sp)
                    Text("Avg ${game.avgEffectiveness.toInt()}% Eff | ${allMoves.size} plies", color = TextMuted, fontSize = 12.sp)
                }
                FilterChip(
                    selected = mistakesOnly,
                    onClick = { mistakesOnly = !mistakesOnly },
                    label = { Text("Mistakes Only") }
                )
            }
        }

        if (activeMove == null) {
            item {
                Card(colors = CardDefaults.cardColors(containerColor = CardDark), modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = if (mistakesOnly) "Zero mistakes under 80% effectiveness in this game." else "No moves recorded.",
                        color = AccentGreen,
                        modifier = Modifier.padding(16.dp)
                    )
                }
            }
        } else {
            item {
                ReviewBoardCanvas(
                    board = board,
                    playWhite = playWhite,
                    playedUci = activeMove.playedUci,
                    bestUci = activeMove.bestUci,
                    playedEff = activeMove.effectivenessPct
                )
            }

            item {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedButton(
                        enabled = index > 0,
                        onClick = { index-- }
                    ) { Text("Prev", color = TextMain) }

                    Text(
                        text = "Ply ${activeMove.plyNumber} (${index + 1}/${shownMoves.size})",
                        color = TextMain,
                        fontWeight = FontWeight.Bold
                    )

                    OutlinedButton(
                        enabled = index < shownMoves.lastIndex,
                        onClick = { index++ }
                    ) { Text("Next", color = TextMain) }
                }
            }

            item {
                Card(colors = CardDefaults.cardColors(containerColor = CardDark), modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val badgeColor = when {
                            activeMove.effectivenessPct >= 95f -> AccentGreen
                            activeMove.effectivenessPct >= 80f -> AccentBlue
                            activeMove.effectivenessPct >= 50f -> AccentAmber
                            else -> AccentRed
                        }
                        Text(
                            text = "Played: ${activeMove.playedSan} | ${activeMove.effectivenessPct.toInt()}% (${activeMove.label})",
                            color = badgeColor,
                            fontWeight = FontWeight.Bold,
                            fontSize = 15.sp
                        )
                        Text(
                            text = "Engine Best: ${activeMove.bestSan} | Eval: ${EvalMath.formatScore(activeMove.whiteEvalCp, null)}",
                            color = TextMain,
                            fontSize = 13.sp
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text("Top Alternative Lines at This Turn:", color = TextMuted, fontSize = 12.sp)
                        activeMove.parseCandidates().forEach { c ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Color(0xFF1E293B), RoundedCornerShape(8.dp))
                                    .padding(horizontal = 10.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("#${c.rank} ${c.san}", color = TextMain, fontWeight = FontWeight.Bold)
                                Text("${c.effectivenessPct.toInt()}% Eff", color = AccentGreen, fontFamily = FontFamily.Monospace)
                                Text("${c.winPct.toInt()}% W | ${c.tag}", color = TextMuted, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReviewBoardCanvas(
    board: ChessBoard,
    playWhite: Boolean,
    playedUci: String,
    bestUci: String,
    playedEff: Float
) {
    val unicodeMap = mapOf(
        'K' to "\u2654", 'Q' to "\u2655", 'R' to "\u2656", 'B' to "\u2657", 'N' to "\u2658", 'P' to "\u2659",
        'k' to "\u265A", 'q' to "\u265B", 'r' to "\u265C", 'b' to "\u265D", 'n' to "\u265E", 'p' to "\u265F"
    )
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(1f)
            .border(2.dp, Color(0xFF334155), RoundedCornerShape(8.dp))
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            for (screenRow in 0..7) {
                Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    for (screenCol in 0..7) {
                        val sq = if (playWhite) screenRow * 8 + screenCol else (7 - screenRow) * 8 + (7 - screenCol)
                        val isLight = ((sq / 8) + (sq % 8)) % 2 == 0
                        val bg = if (isLight) Color(0xFFEEEED2) else Color(0xFF769656)
                        val piece = board.board[sq]
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxSize()
                                .background(bg),
                            contentAlignment = Alignment.Center
                        ) {
                            if (piece != '.') {
                                Text(
                                    text = unicodeMap[piece] ?: "",
                                    fontSize = 26.sp,
                                    color = if (ChessBoard.isWhitePiece(piece)) Color(0xFFFFFFFF) else Color(0xFF111827)
                                )
                            }
                        }
                    }
                }
            }
        }

        Canvas(modifier = Modifier.fillMaxSize()) {
            val sqW = size.width / 8f
            val sqH = size.height / 8f

            fun drawUciArrow(uci: String, color: Color, stroke: Float) {
                if (uci.length < 4) return
                val f = ChessBoard.algebraicToSquare(uci.substring(0, 2))
                val t = ChessBoard.algebraicToSquare(uci.substring(2, 4))
                if (f < 0 || t < 0) return
                val fr = if (playWhite) f / 8 else 7 - (f / 8)
                val fc = if (playWhite) f % 8 else 7 - (f % 8)
                val tr = if (playWhite) t / 8 else 7 - (t / 8)
                val tc = if (playWhite) t % 8 else 7 - (t % 8)

                val start = Offset((fc + 0.5f) * sqW, (fr + 0.5f) * sqH)
                val end = Offset((tc + 0.5f) * sqW, (tr + 0.5f) * sqH)
                val angle = atan2((end.y - start.y).toDouble(), (end.x - start.x).toDouble())
                val head = sqW * 0.34f
                val shaftEnd = Offset(
                    end.x - (head * 0.6f * cos(angle)).toFloat(),
                    end.y - (head * 0.6f * sin(angle)).toFloat()
                )
                drawLine(color, start, shaftEnd, strokeWidth = stroke, cap = StrokeCap.Round)
                val path = Path().apply {
                    moveTo(end.x, end.y)
                    lineTo(
                        end.x - (head * cos(angle - Math.PI / 6.0)).toFloat(),
                        end.y - (head * sin(angle - Math.PI / 6.0)).toFloat()
                    )
                    lineTo(
                        end.x - (head * cos(angle + Math.PI / 6.0)).toFloat(),
                        end.y - (head * sin(angle + Math.PI / 6.0)).toFloat()
                    )
                    close()
                }
                drawPath(path, color)
            }

            if (playedUci != bestUci) {
                val playedColor = if (playedEff < 50f) Color(0xCCEF4444) else Color(0xCCF59E0B)
                drawUciArrow(playedUci, playedColor, sqW * 0.13f)
            }
            drawUciArrow(bestUci, Color(0xDD10B981), sqW * 0.16f)
        }
    }
}
