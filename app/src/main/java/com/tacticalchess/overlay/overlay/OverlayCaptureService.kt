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
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.tacticalchess.overlay.chess.ChessBoard
import com.tacticalchess.overlay.chess.ChessMove
import com.tacticalchess.overlay.chess.EvalMath
import com.tacticalchess.overlay.chess.GameStatus
import com.tacticalchess.overlay.data.GameSessionRecord
import com.tacticalchess.overlay.data.HistoryDatabase
import com.tacticalchess.overlay.data.MoveTelemetryRecord
import com.tacticalchess.overlay.engine.AnalysisSnapshot
import com.tacticalchess.overlay.engine.StockfishEngine
import com.tacticalchess.overlay.vision.BoardCalibration
import com.tacticalchess.overlay.vision.BoardFrame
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
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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

private data class RawScreenCapture(
    val pixels: ByteArray,
    val width: Int,
    val height: Int,
    val pixelStride: Int,
    val rowStride: Int
)

private data class HistoryEntry(
    val board: ChessBoard,
    val uciCount: Int,
    val sanCount: Int,
    val telemetryCount: Int
)

class OverlayCaptureService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val stateMutex = Mutex()
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var windowManager: WindowManager
    private lateinit var stockfish: StockfishEngine
    private lateinit var historyDb: HistoryDatabase
    private val visionTracker = BoardVisionTracker { msg -> Log.i(VISION_TAG, msg) }

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null
    private var captureJob: Job? = null

    private var arrowView: BoardArrowOverlayView? = null
    private var pillView: HudPillOverlayView? = null
    private var pillParams: WindowManager.LayoutParams? = null
    @Volatile
    private var calibratorView: BoardCalibratorView? = null

    private var calibration = BoardCalibration()
    private var opponentLabel = "Offline Bot"
    private var moveTimeMs = 450
    private var arrowMode = 3

    private var currentBoard = ChessBoard.startingPosition()
    private val boardHistory = ArrayList<HistoryEntry>()
    private val uciHistory = ArrayList<String>()
    private val sanHistory = ArrayList<String>()
    private val moveTelemetry = ArrayList<MoveTelemetryRecord>()
    private var lastSnapshot: AnalysisSnapshot? = null
    private var lastRawCapture: RawScreenCapture? = null
    private var lastExtractedFrame: BoardFrame? = null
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
            scope.launch {
                stateMutex.withLock {
                    saveCurrentGameIfNeededLocked()
                }
                stopSelf()
            }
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
            stateMutex.withLock {
                resetGameStateLocked()
            }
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
        Log.i(SERVICE_TAG, "MediaProjection display=${bounds.width()}x${bounds.height()} capture=${capW}x${capH}")

        imageReader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2)

        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                scope.launch {
                    stateMutex.withLock {
                        saveCurrentGameIfNeededLocked()
                    }
                    stopSelf()
                }
            }
        }, mainHandler)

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
                ).apply {
                    // Extend into display cutout and ignore system bar insets so overlay coordinates
                    // align 1:1 with MediaProjection physical display coordinates on S25 Ultra (API 35).
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                    fitInsetsTypes = 0
                }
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
                            stateMutex.withLock {
                                saveCurrentGameIfNeededLocked()
                                resetGameStateLocked(syncImmediately = true)
                            }
                        }
                    },
                    onResyncClick = {
                        scope.launch { manualResync() }
                    },
                    onFlipTurnClick = {
                        scope.launch { flipTurn() }
                    },
                    onToggleSideClick = {
                        scope.launch { togglePlayerSide() }
                    },
                    onCycleArrowsClick = {
                        scope.launch {
                            stateMutex.withLock {
                                arrowMode = when (arrowMode) {
                                    3 -> 1
                                    1 -> 0
                                    else -> 3
                                }
                                refreshUiLocked()
                            }
                        }
                    },
                    onUndoClick = {
                        scope.launch { undoLastPly() }
                    },
                    onSaveAndStopClick = {
                        scope.launch {
                            stateMutex.withLock {
                                saveCurrentGameIfNeededLocked()
                            }
                            stopSelf()
                        }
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
        mainHandler.post {
            if (calibratorView != null) return@post
            val cv = BoardCalibratorView(
                context = applicationContext,
                initial = calibration,
                onConfirmed = { newCal ->
                    closeCalibrator()
                    scope.launch {
                        stateMutex.withLock {
                            calibration = newCal
                            BoardCalibration.save(applicationContext, newCal)
                            visionTracker.reset()
                            lastExtractedFrame = null
                            lastRawCapture = null
                            Log.i(
                                SERVICE_TAG,
                                "Grid locked: L=${newCal.leftNorm} T=${newCal.topNorm} R=${newCal.rightNorm} B=${newCal.bottomNorm} white=${newCal.playerIsWhite}"
                            )
                            // Allow One UI overlay removal animation to finish so dimmed green grid never bleeds into calibration
                            delay(220L)
                            val cleanFrame = acquireCleanBoardFrameLocked(hideArrows = true)
                            if (cleanFrame != null) {
                                calibrateAndSyncOpeningLocked(
                                    initialFrame = cleanFrame,
                                    allowAutoOrientation = uciHistory.isEmpty(),
                                    statusPrefix = "Board locked"
                                )
                            } else {
                                lastFeedback = "Board locked (${if (newCal.playerIsWhite) "White" else "Black"}). Waiting for board."
                                refreshUiLocked()
                            }
                        }
                    }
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
            ).apply {
                // Match arrowView & MediaProjection full physical screen coordinates 1:1
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                fitInsetsTypes = 0
            }
            windowManager.addView(cv, params)
            calibratorView = cv
        }
    }

    private fun closeCalibrator() {
        mainHandler.post {
            calibratorView?.let {
                it.visibility = View.GONE
                try {
                    windowManager.removeView(it)
                } catch (_: Exception) {
                }
            }
            calibratorView = null
        }
    }

    private fun setArrowOverlayVisible(visible: Boolean) {
        mainHandler.post {
            arrowView?.visibility = if (visible) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun pushHistoryEntryLocked() {
        boardHistory.add(
            HistoryEntry(
                board = currentBoard,
                uciCount = uciHistory.size,
                sanCount = sanHistory.size,
                telemetryCount = moveTelemetry.size
            )
        )
    }

    private suspend fun resetGameStateLocked(
        forcedPlayerIsWhite: Boolean? = null,
        syncImmediately: Boolean = false
    ) {
        if (forcedPlayerIsWhite != null && calibration.playerIsWhite != forcedPlayerIsWhite) {
            calibration = calibration.copy(playerIsWhite = forcedPlayerIsWhite)
            BoardCalibration.save(applicationContext, calibration)
        }
        currentBoard = ChessBoard.startingPosition()
        boardHistory.clear()
        uciHistory.clear()
        sanHistory.clear()
        moveTelemetry.clear()
        pushHistoryEntryLocked()
        visionTracker.reset()
        lastExtractedFrame = null

        if (syncImmediately && imageReader != null) {
            lastRawCapture = null
            lastFeedback = "Syncing new game..."
            refreshUiLocked()
            val frame = acquireCleanBoardFrameLocked(hideArrows = true)
            if (frame != null) {
                calibrateAndSyncOpeningLocked(
                    initialFrame = frame,
                    allowAutoOrientation = (forcedPlayerIsWhite == null),
                    statusPrefix = "New game"
                )
                return
            }
        }

        lastFeedback = "New game ready (${if (calibration.playerIsWhite) "White" else "Black"})"
        lastSnapshot = analyzeSafely(currentBoard)
        refreshUiLocked()
    }

    /**
     * Calibrates on [initialFrame], optionally auto-detects White vs Black orientation from
     * starting-board pixels, and immediately catches 1-ply or 2-ply opening moves already on
     * the board (e.g. a White bot playing 1. e4 as soon as Game 2 starts as Black).
     */
    private suspend fun calibrateAndSyncOpeningLocked(
        initialFrame: BoardFrame,
        allowAutoOrientation: Boolean,
        statusPrefix: String
    ) {
        var frame = initialFrame
        if (allowAutoOrientation && uciHistory.isEmpty()) {
            val detectedIsWhite = visionTracker.detectStartingBoardOrientation(frame, calibration.playerIsWhite)
            if (detectedIsWhite != null && detectedIsWhite != calibration.playerIsWhite) {
                calibration = calibration.copy(playerIsWhite = detectedIsWhite)
                BoardCalibration.save(applicationContext, calibration)
                Log.i(SERVICE_TAG, "Auto-detected board orientation -> ${if (detectedIsWhite) "White" else "Black"}")
                val raw = lastRawCapture
                if (raw != null) {
                    frame = visionTracker.extractBoardFrame(
                        pixels = raw.pixels,
                        imgW = raw.width,
                        imgH = raw.height,
                        pixelStride = raw.pixelStride,
                        rowStride = raw.rowStride,
                        cal = calibration
                    )
                }
            }
        }

        lastExtractedFrame = frame
        visionTracker.calibrateFromBoard(currentBoard, frame)
        val sideLabel = if (calibration.playerIsWhite) "White" else "Black"

        // If 1 or 2 opening moves (e.g. White bot's instant 1. e4) are already on screen,
        // catch them immediately so currentBoard & Turn:W/B start in sync!
        val mismatches = visionTracker.countBucketMismatches(currentBoard, frame)
        if (mismatches in 2..8) {
            val scanned = visionTracker.rescanBoardFromFrame(currentBoard, frame)
            val recovery = currentBoard.recoverFromScan(scanned, fallbackWhiteToMove = calibration.playerIsWhite)
            if (recovery.mode == "1PLY" || recovery.mode == "2PLY") {
                Log.i(SERVICE_TAG, "$statusPrefix immediately recovered ${recovery.mode}: ${recovery.recoveredMoves.map { it.toUci() }}")
                for (move in recovery.recoveredMoves) {
                    applyDetectedMoveLocked(move)
                }
                lastFeedback = "$statusPrefix ($sideLabel) | $lastFeedback"
                refreshUiLocked()
                return
            }
        }

        lastSnapshot = analyzeSafely(currentBoard)
        lastFeedback = "$statusPrefix ($sideLabel). Ready."
        refreshUiLocked()
    }

    private suspend fun undoLastPly() {
        stateMutex.withLock {
            if (boardHistory.size <= 1) {
                lastFeedback = "Nothing to undo"
                refreshUiLocked()
                return@withLock
            }
            boardHistory.removeAt(boardHistory.lastIndex)
            val restored = boardHistory.last()
            currentBoard = restored.board
            while (uciHistory.size > restored.uciCount) uciHistory.removeAt(uciHistory.lastIndex)
            while (sanHistory.size > restored.sanCount) sanHistory.removeAt(sanHistory.lastIndex)
            while (moveTelemetry.size > restored.telemetryCount) moveTelemetry.removeAt(moveTelemetry.lastIndex)

            visionTracker.commitFrame(lastExtractedFrame)
            lastFeedback = "Undid last step"
            lastSnapshot = analyzeSafely(currentBoard)
            refreshUiLocked()
        }
    }

    private suspend fun flipTurn() {
        stateMutex.withLock {
            currentBoard = currentBoard.withFlippedTurnSafe()
            pushHistoryEntryLocked()
            visionTracker.commitFrame(lastExtractedFrame)
            lastSnapshot = analyzeSafely(currentBoard)
            val turnLabel = if (currentBoard.whiteToMove) "White" else "Black"
            lastFeedback = if (currentBoard.isEngineLegalPosition()) {
                "Turn set to $turnLabel"
            } else {
                "Turn forced to $turnLabel (check conflict — tap Refresh if board off)"
            }
            Log.i(SERVICE_TAG, "Manual Turn override -> $turnLabel (legal=${currentBoard.isEngineLegalPosition()})")
            refreshUiLocked()
        }
    }

    private suspend fun togglePlayerSide() {
        stateMutex.withLock {
            val newIsWhite = !calibration.playerIsWhite
            calibration = calibration.copy(playerIsWhite = newIsWhite)
            BoardCalibration.save(applicationContext, calibration)
            visionTracker.reset()
            lastExtractedFrame = null
            lastFeedback = "Switching to ${if (newIsWhite) "White" else "Black"}..."
            refreshUiLocked()

            val frame = acquireCleanBoardFrameLocked(hideArrows = true)
            if (frame != null) {
                // If user tapped You:B/W on a brand-new game without tapping New first,
                // save the previous game and reset cleanly to startingPosition instead of
                // calibrating Game 1's endgame onto Game 2's board.
                val looksLikeNewBoard = visionTracker.detectStartingBoardOrientation(frame, newIsWhite) == newIsWhite
                if (looksLikeNewBoard && (boardHistory.size > 1 || currentBoard.gameStatus() != GameStatus.ONGOING)) {
                    saveCurrentGameIfNeededLocked()
                    currentBoard = ChessBoard.startingPosition()
                    boardHistory.clear()
                    uciHistory.clear()
                    sanHistory.clear()
                    moveTelemetry.clear()
                    pushHistoryEntryLocked()
                    Log.i(SERVICE_TAG, "togglePlayerSide detected fresh ${if (newIsWhite) "White" else "Black"} game -> auto-reset board")
                }
                calibrateAndSyncOpeningLocked(
                    initialFrame = frame,
                    allowAutoOrientation = false,
                    statusPrefix = "Side switched"
                )
            } else {
                lastFeedback = "Side switched to ${if (newIsWhite) "White" else "Black"}. Recalibrating."
                lastSnapshot = analyzeSafely(currentBoard)
                refreshUiLocked()
            }
        }
    }

    private suspend fun manualResync() {
        stateMutex.withLock {
            if (calibratorView != null) return@withLock

            lastFeedback = "Refreshing board..."
            refreshUiLocked()

            val frame = acquireCleanBoardFrameLocked(hideArrows = true)
            if (frame == null) {
                lastFeedback = "Refresh failed: no screen frame yet. Try again."
                refreshUiLocked()
                return@withLock
            }
            lastExtractedFrame = frame

            if (!visionTracker.isCalibrated) {
                calibrateAndSyncOpeningLocked(
                    initialFrame = frame,
                    allowAutoOrientation = uciHistory.isEmpty(),
                    statusPrefix = "Board calibrated"
                )
                return@withLock
            }

            // If the user started a new game (or swapped White <-> Black) and tapped Refresh,
            // detect the fresh starting board & new orientation instead of corrupting via FULL_RESCAN.
            val detectedStartIsWhite = visionTracker.detectStartingBoardOrientation(frame, calibration.playerIsWhite)
            val currentMismatches = visionTracker.countBucketMismatches(currentBoard, frame)
            val orientationFlipped = detectedStartIsWhite != null && detectedStartIsWhite != calibration.playerIsWhite
            val newGameAfterOld = detectedStartIsWhite != null &&
                (currentBoard.gameStatus() != GameStatus.ONGOING || currentMismatches >= 20)
            if (orientationFlipped || newGameAfterOld) {
                Log.i(
                    SERVICE_TAG,
                    "Refresh detected new/flipped board (detectedWhite=$detectedStartIsWhite, mismatches=$currentMismatches)"
                )
                saveCurrentGameIfNeededLocked()
                currentBoard = ChessBoard.startingPosition()
                boardHistory.clear()
                uciHistory.clear()
                sanHistory.clear()
                moveTelemetry.clear()
                pushHistoryEntryLocked()
                visionTracker.reset()
                calibrateAndSyncOpeningLocked(
                    initialFrame = frame,
                    allowAutoOrientation = true,
                    statusPrefix = "Refreshed new game"
                )
                return@withLock
            }

            val scanned = visionTracker.rescanBoardFromFrame(currentBoard, frame)
            applyRecoveryLocked(scanned, isAuto = false)
        }
    }

    private suspend fun applyRecoveryLocked(scanned: CharArray, isAuto: Boolean) {
        val recovery = currentBoard.recoverFromScan(
            scanned = scanned,
            fallbackWhiteToMove = calibration.playerIsWhite
        )
        val prefix = if (isAuto) "Auto-synced" else "Refreshed"
        Log.i(SERVICE_TAG, "$prefix recovery mode=${recovery.mode} moves=${recovery.recoveredMoves.map { it.toUci() }}")

        when (recovery.mode) {
            "1PLY", "2PLY" -> {
                for (move in recovery.recoveredMoves) {
                    applyDetectedMoveLocked(move)
                }
                val countLabel = if (recovery.recoveredMoves.size == 1) "1 move" else "2 moves"
                lastFeedback = "$prefix $countLabel | $lastFeedback"
                refreshUiLocked()
            }
            "1PLY_FLIPPED" -> {
                currentBoard = currentBoard.withFlippedTurnSafe()
                pushHistoryEntryLocked()
                for (move in recovery.recoveredMoves) {
                    applyDetectedMoveLocked(move)
                }
                lastFeedback = "$prefix turn + 1 move | $lastFeedback"
                refreshUiLocked()
            }
            "IN_SYNC" -> {
                if (!isAuto) {
                    lastSnapshot = analyzeSafely(currentBoard)
                    val turnLabel = if (currentBoard.whiteToMove) "White" else "Black"
                    lastFeedback = "Board in sync ($turnLabel to move). Tap Turn if needed."
                    refreshUiLocked()
                }
            }
            else -> {
                currentBoard = recovery.board
                pushHistoryEntryLocked()
                lastSnapshot = analyzeSafely(currentBoard)
                val turnLabel = if (currentBoard.whiteToMove) "White" else "Black"
                val statusNote = when (currentBoard.gameStatus()) {
                    GameStatus.CHECKMATE_WHITE_WINS -> "Checkmate (White wins)"
                    GameStatus.CHECKMATE_BLACK_WINS -> "Checkmate (Black wins)"
                    GameStatus.STALEMATE -> "Stalemate"
                    GameStatus.DRAW_FIFTY_MOVE -> "50-move draw"
                    GameStatus.ONGOING -> "$turnLabel to move"
                }
                lastFeedback = "$prefix full board ($statusNote). Tap Turn if needed."
                refreshUiLocked()
            }
        }
    }

    /**
     * Hides the arrow overlay briefly, drains any stale queued frame, waits for SurfaceFlinger
     * to push a clean frame (triggered by HUD redraw / overlay hide), restores arrows, and
     * falls back to re-extracting from the cached raw screen buffer if the screen was static.
     */
    private suspend fun acquireCleanBoardFrameLocked(hideArrows: Boolean): BoardFrame? {
        if (hideArrows) {
            setArrowOverlayVisible(false)
        }
        try {
            // Allow UI thread to hide arrowView before draining stale frame
            delay(40L)
            drainImageReader()
            // Nudge pillView to invalidate so VirtualDisplay emits a fresh frame even on a static screen
            mainHandler.post { pillView?.invalidate() }
            var freshRaw: RawScreenCapture? = null
            for (attempt in 0 until 5) {
                delay(60L)
                freshRaw = captureRawScreen()
                if (freshRaw != null) break
            }
            val raw = freshRaw ?: lastRawCapture ?: return lastExtractedFrame
            lastRawCapture = raw
            return visionTracker.extractBoardFrame(
                pixels = raw.pixels,
                imgW = raw.width,
                imgH = raw.height,
                pixelStride = raw.pixelStride,
                rowStride = raw.rowStride,
                cal = calibration
            )
        } finally {
            if (hideArrows) {
                setArrowOverlayVisible(true)
            }
        }
    }

    private fun drainImageReader() {
        val reader = imageReader ?: return
        try {
            reader.acquireLatestImage()?.close()
        } catch (_: Exception) {
        }
    }

    private fun captureRawScreen(): RawScreenCapture? {
        val reader = imageReader ?: return null
        val image = try {
            reader.acquireLatestImage()
        } catch (_: Exception) {
            null
        } ?: return null

        return try {
            val plane = image.planes[0]
            val buf = plane.buffer
            val size = buf.remaining()
            val reuse = lastRawCapture?.pixels
            val bytes = if (reuse != null && reuse.size == size) reuse else ByteArray(size)
            buf.get(bytes)
            RawScreenCapture(
                pixels = bytes,
                width = image.width,
                height = image.height,
                pixelStride = plane.pixelStride,
                rowStride = plane.rowStride
            )
        } catch (e: Exception) {
            Log.w(SERVICE_TAG, "captureRawScreen error: ${e.message}")
            null
        } finally {
            image.close()
        }
    }

    private fun extractFromLatestOrCachedLocked(): BoardFrame? {
        val freshRaw = captureRawScreen()
        if (freshRaw != null) {
            lastRawCapture = freshRaw
        }
        val raw = freshRaw ?: lastRawCapture ?: return lastExtractedFrame
        return try {
            visionTracker.extractBoardFrame(
                pixels = raw.pixels,
                imgW = raw.width,
                imgH = raw.height,
                pixelStride = raw.pixelStride,
                rowStride = raw.rowStride,
                cal = calibration
            )
        } catch (e: Exception) {
            Log.w(SERVICE_TAG, "extractBoardFrame error: ${e.message}")
            null
        }
    }

    private fun startCaptureLoop() {
        captureJob?.cancel()
        captureJob = scope.launch {
            while (isActive) {
                delay(350L)
                if (calibratorView != null) continue
                stateMutex.withLock {
                    if (calibratorView != null) return@withLock
                    val frame = extractFromLatestOrCachedLocked() ?: return@withLock
                    lastExtractedFrame = frame

                    if (!visionTracker.isCalibrated) {
                        // Do not poison calibration on a home screen, lobby, or loading screen.
                        if (uciHistory.isEmpty() &&
                            visionTracker.detectStartingBoardOrientation(frame, calibration.playerIsWhite) == null
                        ) {
                            return@withLock
                        }
                        calibrateAndSyncOpeningLocked(
                            initialFrame = frame,
                            allowAutoOrientation = uciHistory.isEmpty(),
                            statusPrefix = "Board synced"
                        )
                        return@withLock
                    }

                    when (val res = visionTracker.processFrame(currentBoard, frame, calibration.playerIsWhite)) {
                        is VisionResult.Calibrated -> {
                            val sideLabel = if (calibration.playerIsWhite) "White" else "Black"
                            lastFeedback = "Board synced ($sideLabel). Ready."
                            refreshUiLocked()
                        }
                        is VisionResult.MovesDetected -> {
                            for (move in res.moves) {
                                applyDetectedMoveLocked(move)
                            }
                        }
                        is VisionResult.Desynced -> {
                            applyRecoveryLocked(res.scannedBoard, isAuto = true)
                        }
                        is VisionResult.NewGameDetected -> {
                            Log.i(SERVICE_TAG, "Auto-detected new game -> playerIsWhite=${res.playerIsWhite}")
                            saveCurrentGameIfNeededLocked()
                            if (calibration.playerIsWhite != res.playerIsWhite) {
                                calibration = calibration.copy(playerIsWhite = res.playerIsWhite)
                                BoardCalibration.save(applicationContext, calibration)
                            }
                            currentBoard = ChessBoard.startingPosition()
                            boardHistory.clear()
                            uciHistory.clear()
                            sanHistory.clear()
                            moveTelemetry.clear()
                            pushHistoryEntryLocked()
                            visionTracker.reset()
                            val orientedFrame = lastRawCapture?.let { raw ->
                                visionTracker.extractBoardFrame(
                                    pixels = raw.pixels,
                                    imgW = raw.width,
                                    imgH = raw.height,
                                    pixelStride = raw.pixelStride,
                                    rowStride = raw.rowStride,
                                    cal = calibration
                                )
                            } ?: frame
                            calibrateAndSyncOpeningLocked(
                                initialFrame = orientedFrame,
                                allowAutoOrientation = false,
                                statusPrefix = "New game"
                            )
                        }
                        else -> Unit
                    }
                }
            }
        }
    }

    private suspend fun analyzeSafely(board: ChessBoard): AnalysisSnapshot? {
        if (board.gameStatus() != GameStatus.ONGOING) {
            return null
        }
        return try {
            stockfish.analyze(board, moveTimeMs)
        } catch (e: Exception) {
            Log.e(SERVICE_TAG, "analyzeSafely failed", e)
            null
        }
    }

    private suspend fun applyDetectedMoveLocked(move: ChessMove) {
        val fenBefore = currentBoard.toFen()
        val moverIsWhite = currentBoard.whiteToMove
        val isPlayerMove = (moverIsWhite == calibration.playerIsWhite)
        val san = currentBoard.moveToSan(move)
        val uci = move.toUci()

        val prevSnap = lastSnapshot
        val bestCand = prevSnap?.candidates?.firstOrNull()
        val matchedCand = prevSnap?.candidates?.firstOrNull { it.uci == uci }

        val nextBoard = currentBoard.makeMove(move)
        val status = nextBoard.gameStatus()
        val nextSnap = analyzeSafely(nextBoard)

        val effPct = when {
            status == GameStatus.CHECKMATE_WHITE_WINS || status == GameStatus.CHECKMATE_BLACK_WINS -> 100f
            matchedCand != null -> matchedCand.effectivenessPct
            bestCand != null && nextSnap != null -> {
                val bestWinBefore = bestCand.winPct
                val oppBestWin = nextSnap.candidates.firstOrNull()?.winPct ?: 50f
                val playedWin = (100f - oppBestWin).coerceIn(0f, 100f)
                EvalMath.effectivenessPercent(bestWinBefore, playedWin)
            }
            else -> 100f
        }
        val label = EvalMath.classifyMove(effPct)
        val whiteEvalCp = nextSnap?.whiteEvalCp ?: when (status) {
            GameStatus.CHECKMATE_WHITE_WINS -> 10000
            GameStatus.CHECKMATE_BLACK_WINS -> -10000
            else -> 0
        }

        moveTelemetry.add(
            MoveTelemetryRecord(
                gameId = 0,
                plyNumber = uciHistory.size + 1,
                fenBefore = fenBefore,
                playedUci = uci,
                playedSan = san,
                bestUci = bestCand?.uci ?: uci,
                bestSan = bestCand?.san ?: san,
                whiteEvalCp = whiteEvalCp,
                effectivenessPct = effPct,
                label = label,
                isPlayerMove = isPlayerMove,
                candidatesJson = MoveTelemetryRecord.encodeCandidates(prevSnap?.candidates ?: emptyList())
            )
        )

        currentBoard = nextBoard
        uciHistory.add(uci)
        sanHistory.add(san)
        pushHistoryEntryLocked()
        lastSnapshot = nextSnap

        val who = if (isPlayerMove) "You" else "Bot"
        lastFeedback = when (status) {
            GameStatus.CHECKMATE_WHITE_WINS -> "$who played $san | Checkmate (White wins)"
            GameStatus.CHECKMATE_BLACK_WINS -> "$who played $san | Checkmate (Black wins)"
            GameStatus.STALEMATE -> "$who played $san | Stalemate"
            GameStatus.DRAW_FIFTY_MOVE -> "$who played $san | 50-move draw"
            GameStatus.ONGOING -> "$who played $san | ${effPct.toInt()}% ($label)"
        }
        refreshUiLocked()
    }

    private fun refreshUiLocked() {
        val turn = if (currentBoard.whiteToMove) "White to move" else "Black to move"
        val ply = uciHistory.size
        val status = "HUD v3 | Ply $ply | $turn"
        val snap = lastSnapshot
        val isWhite = calibration.playerIsWhite
        val wtm = currentBoard.whiteToMove
        val calCopy = calibration
        val mode = arrowMode
        pillView?.render(status, lastFeedback, snap, mode, isWhite, wtm)
        arrowView?.updateState(calCopy, snap?.candidates ?: emptyList(), mode)
    }

    private fun saveCurrentGameIfNeededLocked() {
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
        mainHandler.post {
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
        private const val SERVICE_TAG = "ChessHudService"
        private const val VISION_TAG = "ChessHudVision"
    }
}
