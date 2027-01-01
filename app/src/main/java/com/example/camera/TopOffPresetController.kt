package com.example.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Surface
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Drives Top-Off Zoom animated pan presets and Gyro Position Lock stabilization
 * matching Camera Pro's preset playback and gyro compensation loop.
 */
class TopOffPresetController(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private var playbackJob: Job? = null
    private var gyroListener: SensorEventListener? = null
    private var activePresetId: String? = null

    fun currentPresetId(): String? = activePresetId

    fun startPreset(
        preset: TopOffPanPreset,
        loop: Boolean = false,
        onFrame: (panX: Float, panY: Float, zoomRatio: Float, rollDegrees: Float) -> Unit,
        onCompleted: () -> Unit,
    ) {
        stop()
        activePresetId = preset.id
        if (preset.gyroMode == GyroPanMode.POSITION_LOCK) {
            startGyroPositionLock(
                baseZoom = preset.points.firstOrNull()?.zoomRatio ?: 2f,
                onFrame = onFrame,
            )
            return
        }
        playbackJob = scope.launch {
            val startMs = System.currentTimeMillis()
            while (isActive) {
                val elapsed = System.currentTimeMillis() - startMs
                val sample = TopOffZoomMath.samplePresetFrame(preset, elapsed, loop = loop)
                onFrame(sample.panX, sample.panY, sample.zoomRatio, sample.rollDegrees)
                if (sample.completed) {
                    activePresetId = null
                    onCompleted()
                    break
                }
                delay(16L)
            }
        }
    }

    private fun startGyroPositionLock(
        baseZoom: Float,
        onFrame: (panX: Float, panY: Float, zoomRatio: Float, rollDegrees: Float) -> Unit,
    ) {
        val sm = sensorManager ?: return
        val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) ?: return
        var accYaw = 0f
        var accPitch = 0f
        var lastNs = 0L

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val now = event.timestamp
                if (lastNs == 0L) {
                    lastNs = now
                    return
                }
                val dt = ((now - lastNs) / 1_000_000_000f).coerceIn(0f, 0.05f)
                lastNs = now

                val rot = context.getSystemService(DisplayManager::class.java)
                    ?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
                val rawX = event.values[0]
                val rawY = event.values[1]
                val (pitchRate, yawRate) = when (rot) {
                    Surface.ROTATION_90 -> rawY to -rawX
                    Surface.ROTATION_180 -> -rawX to -rawY
                    Surface.ROTATION_270 -> -rawY to rawX
                    else -> rawX to rawY
                }
                // Gentle leak prevents long-term gyro drift while holding short framing locks.
                accYaw = (accYaw * 0.992f + yawRate * dt).coerceIn(-0.45f, 0.45f)
                accPitch = (accPitch * 0.992f + pitchRate * dt).coerceIn(-0.45f, 0.45f)

                val panX = (-accYaw * 2.2f).coerceIn(-1f, 1f)
                val panY = (accPitch * 2.2f).coerceIn(-1f, 1f)
                onFrame(panX, panY, baseZoom.coerceIn(1.5f, 10f), 0f)
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        gyroListener = listener
        sm.registerListener(listener, gyro, SensorManager.SENSOR_DELAY_GAME)
    }

    fun stop() {
        playbackJob?.cancel()
        playbackJob = null
        gyroListener?.let { listener ->
            sensorManager?.unregisterListener(listener)
        }
        gyroListener = null
        activePresetId = null
    }
}
