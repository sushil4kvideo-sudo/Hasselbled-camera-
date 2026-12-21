package com.example.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.util.AttributeSet
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.widget.FrameLayout

/**
 * Oppo-style persistent dual native preview.
 *
 * Each rear sensor owns a dedicated TextureView/SurfaceTexture. Camera2 keeps both outputs
 * streaming in the background; a lens switch only changes which already-warm TextureView is
 * visible. The YUV/GPU viewfinder remains mounted underneath for the recording pipeline.
 */
class InstantLensPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    private data class StreamConfig(
        val size: Size,
        val sensorOrientation: Int
    )

    private val mainTextureView = TextureView(context)
    private val ultraWideTextureView = TextureView(context)

    private var mainConfig: StreamConfig? = null
    private var ultraWideConfig: StreamConfig? = null
    private var displayRotationEnum: Int = Surface.ROTATION_0
    private var mainSurface: Surface? = null
    private var ultraWideSurface: Surface? = null
    private var mainTexture: SurfaceTexture? = null
    private var ultraWideTexture: SurfaceTexture? = null
    private var pendingSurfaceCallback: ((Surface, Surface) -> Unit)? = null

    @Volatile
    private var mainFirstFrame = false
    @Volatile
    private var ultraWideFirstFrame = false
    @Volatile
    private var activeUltraWide = false

    var onPreviewFrameAvailable: ((isUltraWide: Boolean) -> Unit)? = null
    var onPreviewSurfaceDestroyed: ((isUltraWide: Boolean) -> Unit)? = null

    val isMainFrameReady: Boolean get() = mainFirstFrame
    val isUltraWideFrameReady: Boolean get() = ultraWideFirstFrame
    fun isFrameReady(isUltraWide: Boolean): Boolean =
        if (isUltraWide) ultraWideFirstFrame else mainFirstFrame

    val activeTextureView: TextureView
        get() = if (activeUltraWide) ultraWideTextureView else mainTextureView

    init {
        clipChildren = true
        clipToPadding = true
        setBackgroundColor(android.graphics.Color.TRANSPARENT)

        addView(
            mainTextureView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )
        addView(
            ultraWideTextureView,
            LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT)
        )

        mainTextureView.isOpaque = true
        ultraWideTextureView.isOpaque = true
        mainTextureView.alpha = 1f
        ultraWideTextureView.alpha = 0f
        mainTextureView.surfaceTextureListener = listener(isUltraWide = false)
        ultraWideTextureView.surfaceTextureListener = listener(isUltraWide = true)
    }

    /**
     * Supplies exact per-sensor PRIVATE preview sizes before either capture session is created.
     * Both SurfaceTextures remain alive and are returned together; callers map the returned
     * main/ultra-wide surfaces to primary/standby according to the selected lens.
     */
    fun providePreviewSurfaces(
        mainSize: Size,
        ultraWideSize: Size,
        mainSensorOrientation: Int,
        ultraWideSensorOrientation: Int,
        displayRotation: Int,
        onReady: (mainSurface: Surface, ultraWideSurface: Surface) -> Unit
    ) {
        mainConfig = StreamConfig(mainSize, mainSensorOrientation)
        ultraWideConfig = StreamConfig(ultraWideSize, ultraWideSensorOrientation)
        displayRotationEnum = displayRotation
        mainFirstFrame = false
        ultraWideFirstFrame = false
        pendingSurfaceCallback = onReady

        configureTexture(mainTextureView, mainTexture, mainConfig, isUltraWide = false)
        configureTexture(ultraWideTextureView, ultraWideTexture, ultraWideConfig, isUltraWide = true)
        deliverSurfacesIfReady()
    }

    fun setActiveUltraWide(enabled: Boolean) {
        activeUltraWide = enabled
        // Keep both TextureViews VISIBLE so their SurfaceTexture producers never stop.
        // Only reveal a sensor after its own SurfaceTexture has delivered a real frame.
        mainTextureView.visibility = VISIBLE
        ultraWideTextureView.visibility = VISIBLE
        mainTextureView.alpha = if (!enabled && mainFirstFrame) 1f else 0f
        ultraWideTextureView.alpha = if (enabled && ultraWideFirstFrame) 1f else 0f
        mainTextureView.translationZ = if (enabled) 0f else 2f
        ultraWideTextureView.translationZ = if (enabled) 2f else 0f
    }

    fun updateDisplayRotation(displayRotation: Int) {
        displayRotationEnum = displayRotation
        mainTexture?.let { configureTexture(mainTextureView, it, mainConfig, false) }
        ultraWideTexture?.let { configureTexture(ultraWideTextureView, it, ultraWideConfig, true) }
    }

    private fun listener(isUltraWide: Boolean) = object : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
            if (isUltraWide) {
                ultraWideTexture = surface
                configureTexture(ultraWideTextureView, surface, ultraWideConfig, true)
            } else {
                mainTexture = surface
                configureTexture(mainTextureView, surface, mainConfig, false)
            }
            deliverSurfacesIfReady()
        }

        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
            configureTexture(
                if (isUltraWide) ultraWideTextureView else mainTextureView,
                surface,
                if (isUltraWide) ultraWideConfig else mainConfig,
                isUltraWide
            )
        }

        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
            if (isUltraWide) {
                ultraWideTexture = null
                ultraWideFirstFrame = false
                runCatching { ultraWideSurface?.release() }
                ultraWideSurface = null
            } else {
                mainTexture = null
                mainFirstFrame = false
                runCatching { mainSurface?.release() }
                mainSurface = null
            }
            // Keep a pending callback while a TextureView is being recreated; the next
            // SurfaceTextureAvailable event will deliver the fresh pair of Surface objects.
            onPreviewSurfaceDestroyed?.invoke(isUltraWide)
            return true
        }

        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
            val first = if (isUltraWide) {
                if (ultraWideFirstFrame) false else {
                    ultraWideFirstFrame = true
                    true
                }
            } else {
                if (mainFirstFrame) false else {
                    mainFirstFrame = true
                    true
                }
            }
            if (first) {
                if (isUltraWide == activeUltraWide) {
                    setActiveUltraWide(activeUltraWide)
                }
                onPreviewFrameAvailable?.invoke(isUltraWide)
            }
        }
    }

    private fun configureTexture(
        textureView: TextureView,
        texture: SurfaceTexture?,
        config: StreamConfig?,
        isUltraWide: Boolean
    ) {
        if (texture == null || config == null) return
        runCatching {
            texture.setDefaultBufferSize(config.size.width.coerceAtLeast(16), config.size.height.coerceAtLeast(16))
        }
        if (textureView.width > 0 && textureView.height > 0) {
            NativeCamera2VideoRecorder.applyPreviewTransform(
                textureView = textureView,
                streamSize = config.size,
                sensorOrientation = config.sensorOrientation,
                displayRotationEnum = displayRotationEnum,
                isFront = false
            )
        }
    }

    private fun deliverSurfacesIfReady() {
        val callback = pendingSurfaceCallback ?: return
        val main = mainTexture ?: return
        val ultra = ultraWideTexture ?: return
        if (!mainTextureView.isAvailable || !ultraWideTextureView.isAvailable) return
        try {
            val currentMain = mainSurface?.takeIf { it.isValid } ?: Surface(main).also {
                mainSurface = it
            }
            val currentUltra = ultraWideSurface?.takeIf { it.isValid } ?: Surface(ultra).also {
                ultraWideSurface = it
            }
            if (currentMain.isValid && currentUltra.isValid) {
                pendingSurfaceCallback = null
                callback(currentMain, currentUltra)
            }
        } catch (_: Throwable) {
            // The TextureView may be between detach/attach while Compose moves its AndroidView.
            // Its next onSurfaceTextureAvailable event will retry the pending callback.
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        mainTexture?.let { configureTexture(mainTextureView, it, mainConfig, false) }
        ultraWideTexture?.let { configureTexture(ultraWideTextureView, it, ultraWideConfig, true) }
    }

    fun releasePreviewSurfaces() {
        pendingSurfaceCallback = null
        runCatching { mainSurface?.release() }
        runCatching { ultraWideSurface?.release() }
        mainSurface = null
        ultraWideSurface = null
        mainFirstFrame = false
        ultraWideFirstFrame = false
    }
}
