package com.example

import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import com.example.camera.StartupProfiler
import com.example.ui.CameraViewModel
import com.example.ui.screens.CameraScreen
import com.example.ui.theme.ProCameraTheme

class MainActivity : ComponentActivity() {

    private val cameraViewModel: CameraViewModel by viewModels()
    private var shutterTrigger: (() -> Unit)? = null
    private var hasCompletedInitialCreate = false

    override fun onCreate(savedInstanceState: Bundle?) {
        StartupProfiler.markAppCreateStart()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.BLACK)
        )
        setContent {
            ProCameraTheme {
                CameraScreen(
                    viewModel = cameraViewModel,
                    onRegisterShutterTrigger = { shutterTrigger = it }
                )
            }
        }
        hasCompletedInitialCreate = true
        StartupProfiler.markAppCreateEnd()
    }

    override fun onResume() {
        super.onResume()
        if (hasCompletedInitialCreate) {
            StartupProfiler.markWarmResume()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
            val handled = cameraViewModel.onHardwareVolumeKey(
                isUp = keyCode == KeyEvent.KEYCODE_VOLUME_UP,
                onShutter = { shutterTrigger?.invoke() }
            )
            if (handled) return true
        }
        return super.onKeyDown(keyCode, event)
    }
}
