package com.example.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.util.AttributeSet
import android.view.Surface
import android.view.TextureView

/**
 * TextureView that displays frames rendered by CustomVideoPipeline's YUV/GPU path
 * OR directly from native Camera2 Surface modes (Slow Motion / Time-Lapse).
 */
class YuvPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : TextureView(context, attrs), TextureView.SurfaceTextureListener {

    private var outputSurface: Surface? = null
    private var pendingCallback: ((Surface, Int, Int) -> Unit)? = null
    private var fixedNativeBufferWidth: Int? = null
    private var fixedNativeBufferHeight: Int? = null
    var onSurfaceSizeChanged: ((Int, Int) -> Unit)? = null

    init {
        surfaceTextureListener = this
        isOpaque = true
    }

    /**
     * Returns the current EGL window target and its pixel size (for processed YUV video).
     * Clears any fixed native Camera2 stream buffer override.
     */
    fun provideOutputSurface(onReady: (Surface, Int, Int) -> Unit) {
        fixedNativeBufferWidth = null
        fixedNativeBufferHeight = null
        val st = surfaceTexture
        if (isAvailable && st != null && width > 0 && height > 0) {
            deliverSurface(st, width, height, onReady)
        } else {
            pendingCallback = onReady
        }
    }

    /**
     * Returns a direct Camera2 Surface sized to the EXACT camera stream dimensions
     * (e.g. 1280x720 for 720p 240 FPS Slow-Mo), preventing HAL aspect-ratio mismatches
     * and buffer distortion.
     */
    fun provideNativeOutputSurface(
        streamWidth: Int,
        streamHeight: Int,
        onReady: (Surface) -> Unit
    ) {
        fixedNativeBufferWidth = streamWidth.coerceAtLeast(16)
        fixedNativeBufferHeight = streamHeight.coerceAtLeast(16)
        val wrapper: (Surface, Int, Int) -> Unit = { surface, _, _ ->
            onReady(surface)
        }
        val st = surfaceTexture
        if (isAvailable && st != null && width > 0 && height > 0) {
            deliverSurface(st, width, height, wrapper)
        } else {
            pendingCallback = wrapper
        }
    }

    fun clearNativeBufferSize() {
        fixedNativeBufferWidth = null
        fixedNativeBufferHeight = null
        val st = surfaceTexture
        if (isAvailable && st != null && width > 0 && height > 0) {
            st.setDefaultBufferSize(width.coerceAtLeast(16), height.coerceAtLeast(16))
        }
    }

    private fun deliverSurface(
        st: SurfaceTexture,
        widthPx: Int,
        heightPx: Int,
        callback: (Surface, Int, Int) -> Unit
    ) {
        val bufW = (fixedNativeBufferWidth ?: widthPx).coerceAtLeast(16)
        val bufH = (fixedNativeBufferHeight ?: heightPx).coerceAtLeast(16)
        st.setDefaultBufferSize(bufW, bufH)
        val surface = outputSurface?.takeIf { it.isValid } ?: Surface(st).also {
            outputSurface = it
        }
        callback(surface, widthPx.coerceAtLeast(16), heightPx.coerceAtLeast(16))
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        pendingCallback?.let { callback ->
            pendingCallback = null
            deliverSurface(surface, width, height, callback)
        }
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        val w = width.coerceAtLeast(16)
        val h = height.coerceAtLeast(16)
        val bufW = fixedNativeBufferWidth ?: w
        val bufH = fixedNativeBufferHeight ?: h
        surface.setDefaultBufferSize(bufW, bufH)
        onSurfaceSizeChanged?.invoke(w, h)
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        pendingCallback = null
        runCatching { outputSurface?.release() }
        outputSurface = null
        return true
    }
}
