package com.example.camera

import android.content.Context
import android.graphics.SurfaceTexture
import android.util.AttributeSet
import android.view.Surface
import android.view.TextureView

/**
 * TextureView that displays frames rendered by CustomVideoPipeline's YUV/GPU path.
 *
 * Unlike PreviewView, this view is an EGL output target: the camera never sends a
 * separate PRIVATE preview stream to it. The exact YUV frames used by recording
 * are processed by the same shader and rendered into this Surface.
 */
class YuvPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : TextureView(context, attrs), TextureView.SurfaceTextureListener {

    private var outputSurface: Surface? = null
    private var pendingCallback: ((Surface, Int, Int) -> Unit)? = null
    var onSurfaceSizeChanged: ((Int, Int) -> Unit)? = null

    init {
        surfaceTextureListener = this
        isOpaque = true
    }

    /**
     * Returns the current EGL window target and its pixel size. The callback is
     * deferred until TextureView has a valid SurfaceTexture.
     */
    fun provideOutputSurface(onReady: (Surface, Int, Int) -> Unit) {
        val st = surfaceTexture
        if (isAvailable && st != null && width > 0 && height > 0) {
            deliverSurface(st, width, height, onReady)
        } else {
            pendingCallback = onReady
        }
    }

    private fun deliverSurface(
        st: SurfaceTexture,
        widthPx: Int,
        heightPx: Int,
        callback: (Surface, Int, Int) -> Unit
    ) {
        val w = widthPx.coerceAtLeast(16)
        val h = heightPx.coerceAtLeast(16)
        st.setDefaultBufferSize(w, h)
        val surface = outputSurface?.takeIf { it.isValid } ?: Surface(st).also {
            outputSurface = it
        }
        callback(surface, w, h)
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
        surface.setDefaultBufferSize(w, h)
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
