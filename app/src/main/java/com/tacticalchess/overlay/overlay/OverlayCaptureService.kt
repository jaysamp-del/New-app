package com.tacticalchess.overlay.overlay

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.tacticalchess.overlay.chess.ChessBoard
import com.tacticalchess.overlay.chess.ChessMove
import com.tacticalchess.overlay.chess.EvalMath
import com.tacticalchess.overlay.data.GameSessionRecord
import com.tacticalchess.overlay.data.HistoryDatabase
import com.tacticalchess.overlay.data.MoveTelemetryRecord
import com.tacticalchess.overlay.engine.AnalysisSnapshot
import com.tacticalchess.overlay.engine.StockfishEngine
import com.tacticalchess.overlay.vision.BoardCalibration
import com.tacticalchess.overlay.vision.BoardVisionTracker
import com.tacticalchess.overlay.vision.VisionResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

object OverlayRuntimeState {
    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning

    private val _historyVersion = MutableStateFlow(0)
    val historyVersion: StateFlow<Int> = _historyVersion

    fun setRunning(running: Boolean) {
        _isRunning.value = running
    }

    fun bumpHistory() {
        _historyVersion.value = _historyVersion.value + 1
    }
}

class OverlayCaptureService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var windowManager: WindowManager
    private lateinit var stockfish: StockfishEngine
    private lateinit var historyDb: HistoryDatabase
    private val visionTracker = BoardVisionTracker()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureJob: Job? = null

    private var arrowView: BoardArrowOverlayView? = null
    private var pillView: HudPillOverlayView? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var calibratorView: BoardCalibratorView? = null

    private var calibration = BoardCalibration()
    private var opponentLabel = "Offline Bot"
    private var moveTimeMs = 450
    private var arrowMode = 3

    private var currentBoard = ChessBoard.startingPosition()
    private val boardHistory = ArrayList<ChessBoard>()
    private val uciHistory = ArrayList<String>()
    private val sanHistory = ArrayList<String>()
    private val moveTelemetry = ArrayList<MoveTelemetryRecord>()
    private var lastSnapshot: AnalysisSnapshot? = null
    private var lastFeedback = "Align grid once, then start an offline bot game"

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        stockfish = StockfishEngine(applicationContext)
        historyDb = HistoryDatabase(applicationContext)
        calibration = BoardCalibration.load(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            saveCurrentGameIfNeeded()
            stopSelf()
            return START_NOT_STICKY
        }

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val resultData: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_RESULT_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_RESULT_DATA)
        }

        if (resultCode != Activity.RESULT_OK || resultData == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val playAsWhite = intent?.getBooleanExtra(EXTRA_PLAY_AS_WHITE, true) ?: true
        opponentLabel = intent?.getStringExtra(EXTRA_OPPONENT_LABEL) ?: "Offline Bot"
        moveTimeMs = intent?.getIntExtra(EXTRA_MOVE_TIME_MS, 450) ?: 450

        calibration = BoardCalibration.load(applicationContext).copy(playerIsWhite = playAsWhite)
        BoardCalibration.save(applicationContext, calibration)

        startForegroundMediaProjectionNotification()
        attachOverlays()
        OverlayRuntimeState.setRunning(true)
        startMediaProjection(resultCode, resultData)

        scope.launch {
            stockfish.start()
            resetGameState()
            startCaptureLoop()
        }

        return START_NOT_STICKY
    }

    private fun startForegroundMediaProjectionNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Chess Tactical HUD Capture",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)

        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Chess Tactical HUD Active")
            .setContentText("Offline bot move coach and history logger running")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .build()

        ServiceCompat.startForeground(
            this,
            NOTIF_ID,
            notif,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
        )
    }

    private fun startMediaProjection(resultCode: Int, data: Intent) {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpm.getMediaProjection(resultCode, data) ?: run {
            stopSelf()
            return
        }
        mediaProjection = proj

        val bounds = windowManager.currentWindowMetrics.bounds
        val capW = (bounds.width() / 2).coerceAtLeast(360)
        val capH = (bounds.height() / 2).coerceAtLeast(640)
        val densityDpi = resources.displayMetrics.densityDpi

        imageReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)

        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                saveCurrentGameIfNeeded()
                stopSelf()
            }
        }, Handler(Looper.getMainLooper()))

        virtualDisplay = proj.createVirtualDisplay(
            "ChessHudCapture",
            capW,
            capH,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            imageReader?.surface,
            null,
            null
        )
    }

    private fun attachOverlays() {
        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.post {
            if (arrowView == null) {
                val av = BoardArrowOverlayView(applicationContext)
                val arrowParams = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT
                )
                windowManager.addView(av, arrowParams)
                arrowView = av
            }

            if (pillView == null) {
                val pv = HudPillOverlayView(
                    context = applicationContext,
                    onDragDelta = { dx, dy ->
                        val p = pillParams ?: return@HudPillOverlayView
                        p.x += dx
                        p.y += dy
                        try {
                            windowManager.updateViewLayout(pillView, p)
                        } catch (_: Exception) {
                        }
                    },
                    onCalibrateClick = { openCalibrator() },
                    onNewGameClick = {
                        scope.launch {
                            saveCurrentGameIfNeeded()
                            resetGameState()
                        }
                    },
                    onCycleArrowsClick = {
                        arrowMode = when (arrowMode) {
                            3 -> 1
                            1 -> 0
                            else -> 3
                        }
                        refreshUi()
                    },
                    onUndoClick = {
                        scope.launch { undoLastPly() }
                    },
                    onSaveAndStopClick = {
                        saveCurrentGameIfNeeded()
                        stopSelf()
                    }
                )
                val bounds = windowManager.currentWindowMetrics.bounds
                val pParams = WindowManager.LayoutParams(
                    (bounds.width() * 0.94f).toInt(),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                    PixelFormat.TRANSLUCENT
                ).apply {
                    gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                    x = 0
                    y = (bounds.height() * 0.055f).toInt()
                }
                windowManager.addView(pv, pParams)
                pillView = pv
                pillParams = pParams
            }
        }
    }

    private fun openCalibrator() {
        Handler(Looper.getMainLooper()).post {
            if (calibratorView != null) return@post
            val cv = BoardCalibratorView(
                context = applicationContext,
                initial = calibration,
                onConfirmed = { newCal ->
                    calibration = newCal
                    BoardCalibration.save(applicationContext, newCal)
                    visionTracker.reset()
                    closeCalibrator()
                    lastFeedback = "Board locked. Reading moves automatically."
                    refreshUi()
                },
                onCancelled = { closeCalibrator() }
            )
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT
            )
            windowManager.addView(cv, params)
            calibratorView = cv
        }
    }

    private fun closeCalibrator() {
        Handler(Looper.getMainLooper()).post {
            calibratorView?.let {
                try {
                    windowManager.removeView(it)
                } catch (_: Exception) {
                }
            }
            calibratorView = null
        }
    }

    private suspend fun resetGameState() {
        currentBoard = ChessBoard.startingPosition()
        boardHistory.clear()
        boardHistory.add(currentBoard)
        uciHistory.clear()
        sanHistory.clear()
        moveTelemetry.clear()
        visionTracker.reset()
        lastFeedback = "New game ready (${if (calibration.playerIsWhite) "White" else "Black"})"
        lastSnapshot = stockfish.analyze(currentBoard, moveTimeMs)
        refreshUi()
    }

    private suspend fun undoLastPly() {
        if (boardHistory.size <= 1) return
        boardHistory.removeAt(boardHistory.lastIndex)
        currentBoard = boardHistory.last()
        if (uciHistory.isNotEmpty()) uciHistory.removeAt(uciHistory.lastIndex)
        if (sanHistory.isNotEmpty()) sanHistory.removeAt(sanHistory.lastIndex)
        if (moveTelemetry.isNotEmpty()) moveTelemetry.removeAt(moveTelemetry.lastIndex)
        lastFeedback = "Undid last move"
        lastSnapshot = stockfish.analyze(currentBoard, moveTimeMs)
        refreshUi()
    }

    private fun startCaptureLoop() {
        captureJob?.cancel()
        captureJob = scope.launch {
            while (isActive) {
                delay(450L)
                if (calibratorView != null) continue
                val reader = imageReader ?: continue
                val image = try {
                    reader.acquireLatestImage()
                } catch (_: Exception) {
                    null
                } ?: continue

                try {
                    val plane = image.planes[0]
                    val frame = visionTracker.extractBoardFrame(
                        buffer = plane.buffer,
                        imgW = image.width,
                        imgH = image.height,
                        pixelStride = plane.pixelStride,
                        rowStride = plane.rowStride,
                        cal = calibration
                    )
                    when (val res = visionTracker.processFrame(currentBoard, frame)) {
                        is VisionResult.Calibrated -> {
                            lastFeedback = "Board synced on start position. Ready."
                            refreshUi()
                        }
                        is VisionResult.MovesDetected -> {
                            for (move in res.moves) {
                                applyDetectedMove(move)
                            }
                        }
                        else -> Unit
                    }
                } catch (_: Exception) {
                } finally {
                    image.close()
                }
            }
        }
    }

    private suspend fun applyDetectedMove(move: ChessMove) {
        val fenBefore = currentBoard.toFen()
        val moverIsWhite = currentBoard.whiteToMove
        val isPlayerMove = (moverIsWhite == calibration.playerIsWhite)
        val san = currentBoard.moveToSan(move)
        val uci = move.toUci()

        val prevSnap = lastSnapshot
        val bestCand = prevSnap?.candidates?.firstOrNull()
        val matchedCand = prevSnap?.candidates?.firstOrNull { it.uci == uci }

        val nextBoard = currentBoard.makeMove(move)
        val nextSnap = stockfish.analyze(nextBoard, moveTimeMs)

        val effPct = if (matchedCand != null) {
            matchedCand.effectivenessPct
        } else if (bestCand != null) {
            val bestWinBefore = bestCand.winPct
            val oppBestWin = nextSnap.candidates.firstOrNull()?.winPct ?: 50f
            val playedWin = (100f - oppBestWin).coerceIn(0f, 100f)
            EvalMath.effectivenessPercent(bestWinBefore, playedWin)
        } else {
            100f
        }
        val label = EvalMath.classifyMove(effPct)

        moveTelemetry.add(
            MoveTelemetryRecord(
                gameId = 0,
                plyNumber = uciHistory.size + 1,
                fenBefore = fenBefore,
                playedUci = uci,
                playedSan = san,
                bestUci = bestCand?.uci ?: uci,
                bestSan = bestCand?.san ?: san,
                whiteEvalCp = nextSnap.whiteEvalCp,
                effectivenessPct = effPct,
                label = label,
                isPlayerMove = isPlayerMove,
                candidatesJson = MoveTelemetryRecord.encodeCandidates(prevSnap?.candidates ?: emptyList())
            )
        )

        currentBoard = nextBoard
        boardHistory.add(currentBoard)
        uciHistory.add(uci)
        sanHistory.add(san)
        lastSnapshot = nextSnap

        val who = if (isPlayerMove) "You" else "Bot"
        lastFeedback = "$who played $san | ${effPct.toInt()}% ($label)"
        refreshUi()
    }

    private fun refreshUi() {
        val turn = if (currentBoard.whiteToMove) "White to move" else "Black to move"
        val ply = uciHistory.size
        val status = "${stockfish.engineLabel.take(15)} | Ply $ply | $turn"
        val snap = lastSnapshot
        pillView?.render(status, lastFeedback, snap, arrowMode)
        arrowView?.updateState(calibration, snap?.candidates ?: emptyList(), arrowMode)
    }

    private fun saveCurrentGameIfNeeded() {
        if (moveTelemetry.isEmpty()) return
        val playerMoves = moveTelemetry.filter { it.isPlayerMove }
        val avgEff = if (playerMoves.isNotEmpty()) {
            playerMoves.map { it.effectivenessPct }.average().toFloat()
        } else {
            100f
        }
        val blunders = playerMoves.count { it.effectivenessPct < 50f }
        val (eco, openingName) = ChessBoard.detectOpening(uciHistory)
        val pgn = buildPgn(sanHistory)

        historyDb.saveGameWithMoves(
            GameSessionRecord(
                timestampMs = System.currentTimeMillis(),
                playerColor = if (calibration.playerIsWhite) "WHITE" else "BLACK",
                opponentLabel = opponentLabel,
                openingEco = eco,
                openingName = openingName,
                moveCount = (sanHistory.size + 1) / 2,
                avgEffectiveness = avgEff,
                blunderCount = blunders,
                pgn = pgn
            ),
            moveTelemetry.toList()
        )
        moveTelemetry.clear()
        OverlayRuntimeState.bumpHistory()
    }

    private fun buildPgn(sans: List<String>): String {
        val sb = StringBuilder()
        for (i in sans.indices) {
            if (i % 2 == 0) {
                if (i > 0) sb.append(' ')
                sb.append("${i / 2 + 1}. ")
            } else {
                sb.append(' ')
            }
            sb.append(sans[i])
        }
        return sb.toString()
    }

    override fun onDestroy() {
        captureJob?.cancel()
        closeCalibrator()
        Handler(Looper.getMainLooper()).post {
            arrowView?.let {
                try {
                    windowManager.removeView(it)
                } catch (_: Exception) {
                }
            }
            pillView?.let {
                try {
                    windowManager.removeView(it)
                } catch (_: Exception) {
                }
            }
            arrowView = null
            pillView = null
        }
        virtualDisplay?.release()
        imageReader?.close()
        mediaProjection?.stop()
        scope.launch {
            stockfish.stop()
            scope.cancel()
        }
        OverlayRuntimeState.setRunning(false)
        super.onDestroy()
    }

    companion object {
        const val ACTION_STOP = "com.tacticalchess.overlay.ACTION_STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_RESULT_DATA = "result_data"
        const val EXTRA_PLAY_AS_WHITE = "play_as_white"
        const val EXTRA_OPPONENT_LABEL = "opponent_label"
        const val EXTRA_MOVE_TIME_MS = "move_time_ms"
        private const val CHANNEL_ID = "chess_hud_capture_channel"
        private const val NOTIF_ID = 4201
    }
}
