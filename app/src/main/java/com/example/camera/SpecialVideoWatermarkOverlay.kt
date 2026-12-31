package com.example.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.opengl.GLES20
import android.opengl.GLUtils
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.cos
import kotlin.math.sin

/**
 * Lightweight Camera Pro-style SPECIAL VIDEO badge.
 *
 * Created and used only on the video pipeline's GL thread. It is composited directly
 * onto the encoder surface after the camera image pass, so it adds no extra full-frame
 * texture or render pass and is absent from ordinary recordings.
 */
internal class SpecialVideoWatermarkOverlay {
    private var textureId = 0
    private var programId = 0
    private var positionLocation = -1
    private var texCoordLocation = -1
    private var mvpLocation = -1
    private var textureLocation = -1

    private val positions: FloatBuffer = directFloatBuffer(
        floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    )
    // GL texture row zero contains the top row uploaded from the Android bitmap.
    private val texCoords: FloatBuffer = directFloatBuffer(
        floatArrayOf(0f, 1f, 1f, 1f, 0f, 0f, 1f, 0f)
    )
    private val mvp = FloatArray(16)

    fun draw(outputWidth: Int, outputHeight: Int, orientationHintDegrees: Int) {
        if (outputWidth <= 0 || outputHeight <= 0) return
        ensureInitialized()

        val rotation = ((orientationHintDegrees % 360) + 360) % 360
        val swapsAxes = rotation == 90 || rotation == 270
        val displayWidth = if (swapsAxes) outputHeight else outputWidth
        val displayHeight = if (swapsAxes) outputWidth else outputHeight
        val badgeWidth = (displayWidth * 0.22f).coerceAtLeast(1f)
        val badgeHeight = badgeWidth * (BADGE_HEIGHT.toFloat() / BADGE_WIDTH.toFloat())
        val marginX = displayWidth * 0.028f
        val marginY = displayHeight * 0.028f

        val displayCenterX = 1f - 2f * (marginX + badgeWidth * 0.5f) / displayWidth
        val displayCenterY = -1f + 2f * (marginY + badgeHeight * 0.5f) / displayHeight
        val radians = Math.toRadians(rotation.toDouble())
        val c = cos(radians).toFloat()
        val s = sin(radians).toFloat()
        val centerX = c * displayCenterX - s * displayCenterY
        val centerY = s * displayCenterX + c * displayCenterY

        Matrix.setIdentityM(mvp, 0)
        Matrix.translateM(mvp, 0, centerX, centerY, 0f)
        Matrix.rotateM(mvp, 0, rotation.toFloat(), 0f, 0f, 1f)
        Matrix.scaleM(
            mvp, 0,
            badgeWidth / displayWidth,
            badgeHeight / displayHeight,
            1f
        )

        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glViewport(0, 0, outputWidth, outputHeight)
        GLES20.glEnable(GLES20.GL_BLEND)
        GLES20.glBlendFunc(GLES20.GL_ONE, GLES20.GL_ONE_MINUS_SRC_ALPHA)
        GLES20.glUseProgram(programId)

        positions.position(0)
        texCoords.position(0)
        GLES20.glEnableVertexAttribArray(positionLocation)
        GLES20.glVertexAttribPointer(positionLocation, 2, GLES20.GL_FLOAT, false, 0, positions)
        GLES20.glEnableVertexAttribArray(texCoordLocation)
        GLES20.glVertexAttribPointer(texCoordLocation, 2, GLES20.GL_FLOAT, false, 0, texCoords)
        GLES20.glUniformMatrix4fv(mvpLocation, 1, false, mvp, 0)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
        GLES20.glUniform1i(textureLocation, 0)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        GLES20.glDisableVertexAttribArray(positionLocation)
        GLES20.glDisableVertexAttribArray(texCoordLocation)
        GLES20.glUseProgram(0)
        GLES20.glDisable(GLES20.GL_BLEND)
    }

    fun release() {
        if (textureId != 0) GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
        if (programId != 0) GLES20.glDeleteProgram(programId)
        textureId = 0
        programId = 0
        positionLocation = -1
        texCoordLocation = -1
        mvpLocation = -1
        textureLocation = -1
    }

    private fun ensureInitialized() {
        if (programId != 0 && textureId != 0) return
        release()
        val vertex = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
        val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
        try {
            val program = GLES20.glCreateProgram()
            GLES20.glAttachShader(program, vertex)
            GLES20.glAttachShader(program, fragment)
            GLES20.glLinkProgram(program)
            val link = IntArray(1)
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, link, 0)
            if (link[0] == 0) {
                val log = GLES20.glGetProgramInfoLog(program)
                GLES20.glDeleteProgram(program)
                error("Special Video watermark shader link failed: $log")
            }
            programId = program
            positionLocation = GLES20.glGetAttribLocation(programId, "aPosition")
            texCoordLocation = GLES20.glGetAttribLocation(programId, "aTexCoord")
            mvpLocation = GLES20.glGetUniformLocation(programId, "uMvpMatrix")
            textureLocation = GLES20.glGetUniformLocation(programId, "uTexture")

            val bitmap = createBadgeBitmap()
            try {
                val ids = IntArray(1)
                GLES20.glGenTextures(1, ids, 0)
                textureId = ids[0]
                check(textureId != 0) { "Unable to allocate Special Video watermark texture" }
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureId)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bitmap, 0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            } finally {
                bitmap.recycle()
            }
        } catch (error: Throwable) {
            release()
            throw error
        } finally {
            GLES20.glDeleteShader(vertex)
            GLES20.glDeleteShader(fragment)
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            error("Special Video watermark shader compilation failed: $log")
        }
        return shader
    }

    private fun createBadgeBitmap(): Bitmap {
        val bitmap = Bitmap.createBitmap(BADGE_WIDTH, BADGE_HEIGHT, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val bounds = RectF(2f, 2f, BADGE_WIDTH - 2f, BADGE_HEIGHT - 2f)
        val backgroundPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(178, 9, 12, 17)
            style = Paint.Style.FILL
        }
        canvas.drawRoundRect(bounds, 30f, 30f, backgroundPaint)

        val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(92, 242, 246, 255)
            style = Paint.Style.STROKE
            strokeWidth = 2f
        }
        canvas.drawRoundRect(bounds, 30f, 30f, borderPaint)

        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(255, 193, 7)
            style = Paint.Style.FILL
        }
        canvas.drawCircle(39f, BADGE_HEIGHT / 2f, 11f, accentPaint)

        val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(246, 255, 255, 255)
            textSize = 39f
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            textAlign = Paint.Align.LEFT
        }
        val metrics = textPaint.fontMetrics
        val baseline = BADGE_HEIGHT / 2f - (metrics.ascent + metrics.descent) / 2f
        canvas.drawText("SPECIAL VIDEO", 72f, baseline, textPaint)
        return bitmap
    }

    private fun directFloatBuffer(values: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(values.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply { put(values); position(0) }

    private companion object {
        const val BADGE_WIDTH = 480
        const val BADGE_HEIGHT = 112

        const val VERTEX_SHADER = """
            attribute vec4 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uMvpMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = uMvpMatrix * aPosition;
                vTexCoord = aTexCoord;
            }
        """

        const val FRAGMENT_SHADER = """
            precision mediump float;
            varying vec2 vTexCoord;
            uniform sampler2D uTexture;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """
    }
}
