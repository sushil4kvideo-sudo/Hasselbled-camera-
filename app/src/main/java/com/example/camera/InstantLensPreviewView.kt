package com.example.camera

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.SurfaceTexture
import android.util.AttributeSet
import android.util.Size
import android.view.Surface
import android.view.TextureView
import android.view.animation.PathInterpolator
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

    private var lensTransitionRunning = false
    private var lensTransitionGeneration = 0
    private var lensTransitionAnimator: ValueAnimator? = null
    private val lensTransitionDurationMs = ZoomStopAnimationDurationMillis.toLong()
    private val lensTransitionInterpolator = PathInterpolator(
        ZoomBezierX1,
        ZoomBezierY1,
        ZoomBezierX2,
        ZoomBezierY2
    )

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
        lensTransitionGeneration++
        lensTransitionAnimator?.cancel()
        lensTransitionAnimator = null
        lensTransitionRunning = false
        mainFirstFrame = false
        ultraWideFirstFrame = false
        mainTextureView.visibility = VISIBLE
        ultraWideTextureView.visibility = VISIBLE
        mainTextureView.alpha = 0f
        ultraWideTextureView.alpha = 0f
        pendingSurfaceCallback = onReady

        configureTexture(mainTextureView, mainTexture, mainConfig, isUltraWide = false)
        configureTexture(ultraWideTextureView, ultraWideTexture, ultraWideConfig, isUltraWide = true)
        deliverSurfacesIfReady()
    }

    /**
     * Crossfades the two continuously streaming sensors instead of swapping their visibility
     * in one frame. The same 300 ms curve is used in both directions (0.5x <-> 1x).
     *
     * animate=false is reserved for initial session setup; live lens changes use the animation.
     */
    fun setActiveUltraWide(enabled: Boolean, animate: Boolean = true) {
        val previous = activeUltraWide
        if (previous == enabled) {
            // Compose can call this from both AndroidView.update and camera callbacks.
            // Repeated updates must never cancel or restart an in-flight 300 ms handoff.
            if (!lensTransitionRunning) applyFinalLensLayer(enabled)
            return
        }
        // Keep both views VISIBLE during the crossfade so frames render smoothly.
        mainTextureView.visibility = VISIBLE
        ultraWideTextureView.visibility = VISIBLE

        val source = if (previous) ultraWideTextureView else mainTextureView
        val target = if (enabled) ultraWideTextureView else mainTextureView
        val generation = ++lensTransitionGeneration

        // Cancel a superseded transition without snapping either TextureView to its
        // endpoint. The current alpha/scale values become the starting point if the
        // user reverses direction while the previous transition is still running.
        lensTransitionAnimator?.cancel()
        lensTransitionAnimator = null
        lensTransitionRunning = false
        activeUltraWide = enabled

        if (!animate || width <= 0 || height <= 0 ||
            !source.isAvailable || !target.isAvailable || !isFrameReady(enabled)
        ) {
            // Only the destination must have delivered a real frame. Requiring the
            // outgoing first-frame flag caused false negatives after TextureView
            // recreation and skipped the animation even though its last frame remained
            // on screen.
            applyFinalLensLayer(enabled)
            return
        }

        val alphaTotal = (source.alpha + target.alpha).coerceAtLeast(0.001f)
        val startSourceAlpha = (source.alpha / alphaTotal).coerceIn(0f, 1f)
        val startTargetAlpha = (target.alpha / alphaTotal).coerceIn(0f, 1f)
        val startSourceScaleX = source.scaleX
        val startSourceScaleY = source.scaleY
        val startTargetScaleX = if (target.alpha <= 0.001f) 1.035f else target.scaleX
        val startTargetScaleY = if (target.alpha <= 0.001f) 1.035f else target.scaleY
        target.scaleX = startTargetScaleX
        target.scaleY = startTargetScaleY

        // One animator owns both layers. Separate ViewPropertyAnimators could finish
        // or be cancelled independently during fast repeated taps/recomposition.
        source.translationZ = 0f
        target.translationZ = 2f
        lensTransitionRunning = true

        val animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = lensTransitionDurationMs
            interpolator = lensTransitionInterpolator
            addUpdateListener { valueAnimator ->
                val progress = (valueAnimator.animatedValue as Float).coerceIn(0f, 1f)
                source.alpha = startSourceAlpha * (1f - progress)
                target.alpha = startTargetAlpha + (1f - startTargetAlpha) * progress

                // A subtle scale settle makes the sensor handoff read as one continuous
                // optical transition rather than a hard source replacement.
                val sourceScale = startSourceScaleX + (1f - startSourceScaleX) * progress
                val sourceScaleY = startSourceScaleY + (1f - startSourceScaleY) * progress
                val targetScale = startTargetScaleX + (1f - startTargetScaleX) * progress
                val targetScaleY = startTargetScaleY + (1f - startTargetScaleY) * progress
                source.scaleX = sourceScale
                source.scaleY = sourceScaleY
                target.scaleX = targetScale
                target.scaleY = targetScaleY
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (generation == lensTransitionGeneration) {
                        lensTransitionAnimator = null
                        applyFinalLensLayer(enabled)
                    }
                }
            })
        }
        lensTransitionAnimator = animator
        animator.start()
    }
    private fun applyFinalLensLayer(enabled: Boolean) {
        val active = if (enabled) ultraWideTextureView else mainTextureView
        val inactive = if (enabled) mainTextureView else ultraWideTextureView
        active.animate().cancel()
        inactive.animate().cancel()
        // Keep BOTH TextureViews VISIBLE at all times. Setting View.INVISIBLE stops Android
        // TextureView from updating its HardwareLayer/SurfaceTexture consumer, which breaks
        // onSurfaceTextureUpdated() and can stall Camera2's multi-output repeating request
        // (blacking out both native preview and the underlying YUV stream).
        active.visibility = VISIBLE
        inactive.visibility = VISIBLE
        val targetReady = isFrameReady(enabled)
        val fallbackReady = !targetReady && isFrameReady(!enabled)
        if (targetReady) {
            active.alpha = 1f
            inactive.alpha = 0f
            active.translationZ = 2f
            inactive.translationZ = 0f
        } else if (fallbackReady) {
            // Never show a black frame if the target lens briefly lacks a ready frame; keep previous visible.
            inactive.alpha = 1f
            active.alpha = 0f
            inactive.translationZ = 2f
            active.translationZ = 0f
        } else {
            active.alpha = 0f
            inactive.alpha = 0f
            active.translationZ = 2f
            inactive.translationZ = 0f
        }
        active.scaleX = 1f
        active.scaleY = 1f
        inactive.scaleX = 1f
        inactive.scaleY = 1f
        lensTransitionRunning = false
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
            val activeView = if (activeUltraWide) ultraWideTextureView else mainTextureView
            if (isUltraWide == activeUltraWide && (first || (!lensTransitionRunning && activeView.alpha < 0.99f))) {
                setActiveUltraWide(activeUltraWide)
            }
            if (first) {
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
        mainTextureView.animate().cancel()
        ultraWideTextureView.animate().cancel()
        lensTransitionGeneration++
        lensTransitionAnimator?.cancel()
        lensTransitionAnimator = null
        lensTransitionRunning = false
        mainTextureView.scaleX = 1f
        mainTextureView.scaleY = 1f
        ultraWideTextureView.scaleX = 1f
        ultraWideTextureView.scaleY = 1f
        mainTextureView.visibility = VISIBLE
        ultraWideTextureView.visibility = VISIBLE
        mainTextureView.alpha = 0f
        ultraWideTextureView.alpha = 0f
        runCatching { mainSurface?.release() }
        runCatching { ultraWideSurface?.release() }
        mainSurface = null
        ultraWideSurface = null
        mainFirstFrame = false
        ultraWideFirstFrame = false
    }
}
