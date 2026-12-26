package com.overdose.player

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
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

    override fun onStop() {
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
