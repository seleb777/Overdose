package com.overdose.player

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.overdose.player.ui.OverdoseApp

class MainActivity : ComponentActivity() {
    private val viewModel get() = (application as OverdoseApplication).player

    private val audioPermission: String
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    private val requestPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            viewModel.onPermissionUpdated(granted)
        }

    private val openAudioDocumentLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                viewModel.playPickedUri(uri)
            }
        }

    override fun onStart() {
        super.onStart()
        viewModel.setVisible(true, android.animation.ValueAnimator.areAnimatorsEnabled())
        viewModel.onPermissionUpdated(ContextCompat.checkSelfPermission(this, audioPermission) == PackageManager.PERMISSION_GRANTED)
    }

    private val restoreRefreshRate = Runnable {
        if (window.attributes.preferredRefreshRate != 0f) {
            window.attributes = window.attributes.apply { preferredRefreshRate = 0f }
        }
    }

    // Ask only for a seamless mode. Leave idle playback and battery saver to Android.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                window.decorView.removeCallbacks(restoreRefreshRate)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    window.attributes.preferredRefreshRate == 0f &&
                    !getSystemService(PowerManager::class.java).isPowerSaveMode) {
                    val mode = display?.mode
                    if (mode != null && mode.refreshRate < 121f &&
                        (mode.refreshRate >= 119f || mode.alternativeRefreshRates.any { it in 119f..121f })) {
                        window.attributes = window.attributes.apply { preferredRefreshRate = 120f }
                    }
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (window.attributes.preferredRefreshRate != 0f) {
                    window.decorView.postDelayed(restoreRefreshRate, 1500L)
                }
            }
        }
        return super.dispatchTouchEvent(event)
    }

    override fun onStop() {
        window.decorView.removeCallbacks(restoreRefreshRate)
        restoreRefreshRate.run()
        viewModel.setVisible(false)
        super.onStop()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(statusBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = androidx.activity.SystemBarStyle.dark(android.graphics.Color.TRANSPARENT))

        setContent {
            OverdoseApp(
                viewModel = viewModel,
                onRequestAudioPermission = {
                    requestPermissionLauncher.launch(audioPermission)
                },
                onPickAudioFile = {
                    openAudioDocumentLauncher.launch(arrayOf("audio/*"))
                }
            )
        }
    }
}
