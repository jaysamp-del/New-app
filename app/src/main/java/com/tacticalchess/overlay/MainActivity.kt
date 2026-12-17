package com.tacticalchess.overlay

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.tacticalchess.overlay.overlay.OverlayCaptureService
import com.tacticalchess.overlay.ui.TacticalAppScreen

class MainActivity : ComponentActivity() {

    private var hasOverlayPerm by mutableStateOf(false)
    private var hasNotifPerm by mutableStateOf(false)

    private var pendingPlayWhite = true
    private var pendingOpponent = "Chess.com Offline Bot"
    private var pendingMoveTimeMs = 450

    private val notifLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        refreshPermissions()
    }

    private val screenCaptureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            val svcIntent = Intent(this, OverlayCaptureService::class.java).apply {
                putExtra(OverlayCaptureService.EXTRA_RESULT_CODE, result.resultCode)
                putExtra(OverlayCaptureService.EXTRA_RESULT_DATA, result.data)
                putExtra(OverlayCaptureService.EXTRA_PLAY_AS_WHITE, pendingPlayWhite)
                putExtra(OverlayCaptureService.EXTRA_OPPONENT_LABEL, pendingOpponent)
                putExtra(OverlayCaptureService.EXTRA_MOVE_TIME_MS, pendingMoveTimeMs)
            }
            ContextCompat.startForegroundService(this, svcIntent)
            moveTaskToBack(true)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        refreshPermissions()

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                TacticalAppScreen(
                    hasOverlayPermission = hasOverlayPerm,
                    hasNotificationPermission = hasNotifPerm,
                    onRequestOverlayPermission = {
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:$packageName")
                        )
                        startActivity(intent)
                    },
                    onRequestNotificationPermission = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                    onLaunchOverlay = { playWhite, opponent, moveTimeMs ->
                        pendingPlayWhite = playWhite
                        pendingOpponent = opponent
                        pendingMoveTimeMs = moveTimeMs
                        requestScreenCapture()
                    },
                    onStopOverlay = {
                        val stopIntent = Intent(this, OverlayCaptureService::class.java).apply {
                            action = OverlayCaptureService.ACTION_STOP
                        }
                        startService(stopIntent)
                    }
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
    }

    private fun refreshPermissions() {
        hasOverlayPerm = Settings.canDrawOverlays(this)
        hasNotifPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    private fun requestScreenCapture() {
        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        screenCaptureLauncher.launch(intent)
    }
}
