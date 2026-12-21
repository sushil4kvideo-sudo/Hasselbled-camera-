package com.example.camera

import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer

/** Camera Pro's 12-strip rolling-shutter mesh, on the target's GLES2 video context. */
internal class MgcEisMesh {
    companion object {
        private const val ROW_COUNT = 12
        private const val POSITION_COMPONENTS = 4
        private const val TEX_COMPONENTS = 2
        private const val VERTEX_COUNT = (ROW_COUNT + 1) * 2
        private const val INDEX_COUNT = ROW_COUNT * 6

        private val textureCoordinates = FloatArray(VERTEX_COUNT * TEX_COMPONENTS).also { out ->
            for (boundary in 0..ROW_COUNT) {
                val v = boundary.toFloat() / ROW_COUNT
                val offset = boundary * 4
                out[offset] = 0f
                out[offset + 1] = v
                out[offset + 2] = 1f
                out[offset + 3] = v
            }
        }
        private val screenCoordinates = FloatArray(VERTEX_COUNT * TEX_COMPONENTS).also { out ->
            for (boundary in 0..ROW_COUNT) {
                val v = 1f - boundary.toFloat() / ROW_COUNT
                val offset = boundary * 4
                out[offset] = 0f
                out[offset + 1] = v
                out[offset + 2] = 1f
                out[offset + 3] = v
            }
        }
        private val indices = ShortArray(INDEX_COUNT).also { out ->
            for (triangle in 0 until ROW_COUNT * 2) {
                for (corner in 0..2) out[triangle * 3 + corner] = (triangle + corner).toShort()
            }
        }

        fun droppedFrameHomographies(): FloatArray = FloatArray(ROW_COUNT * 9).also { out ->
            repeat(ROW_COUNT) { row ->
                val offset = row * 9
                out[offset] = 1f
                out[offset + 4] = 1f
                out[offset + 8] = 0.9f
            }
        }

        private fun floatBuffer(values: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply { put(values); position(0) }

        private fun shortBuffer(values: ShortArray): ShortBuffer =
            ByteBuffer.allocateDirect(values.size * Short.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asShortBuffer()
                .apply { put(values); position(0) }
    }

    private var positionBufferId = 0
    private var textureBufferId = 0
    private var screenBufferId = 0
    private val indexUpload = shortBuffer(indices)
    private val positionScratch = FloatArray(VERTEX_COUNT * POSITION_COMPONENTS)
    private val positionUpload = floatBuffer(positionScratch)

    fun draw(
        positionLocation: Int,
        textureCoordinateLocation: Int,
        screenCoordinateLocation: Int,
        rowHomographies: FloatArray,
    ) {
        require(rowHomographies.size == ROW_COUNT * 9) {
            "MGC emitted ${rowHomographies.size} homography values; expected ${ROW_COUNT * 9}"
        }
        if (positionBufferId == 0 || textureBufferId == 0 || screenBufferId == 0) initialize()

        for (boundary in 0..ROW_COUNT) {
            val matrixOffset = (if (boundary == 0) 0 else boundary - 1) * 9
            val y = 1f - 2f * boundary.toFloat() / ROW_COUNT
            for (side in 0..1) {
                val x = if (side == 0) -1f else 1f
                val offset = (boundary * 2 + side) * POSITION_COMPONENTS
                positionScratch[offset] =
                    x * rowHomographies[matrixOffset] + y * rowHomographies[matrixOffset + 1] +
                        rowHomographies[matrixOffset + 2]
                positionScratch[offset + 1] =
                    x * rowHomographies[matrixOffset + 3] + y * rowHomographies[matrixOffset + 4] +
                        rowHomographies[matrixOffset + 5]
                positionScratch[offset + 2] = 0f
                positionScratch[offset + 3] =
                    x * rowHomographies[matrixOffset + 6] + y * rowHomographies[matrixOffset + 7] +
                        rowHomographies[matrixOffset + 8]
            }
        }
        positionUpload.position(0)
        positionUpload.put(positionScratch)
        positionUpload.position(0)

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, positionBufferId)
        GLES20.glBufferSubData(
            GLES20.GL_ARRAY_BUFFER, 0,
            positionScratch.size * Float.SIZE_BYTES, positionUpload
        )
        GLES20.glEnableVertexAttribArray(positionLocation)
        GLES20.glVertexAttribPointer(
            positionLocation, POSITION_COMPONENTS, GLES20.GL_FLOAT, false, 0, 0
        )

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, textureBufferId)
        GLES20.glEnableVertexAttribArray(textureCoordinateLocation)
        GLES20.glVertexAttribPointer(
            textureCoordinateLocation, TEX_COMPONENTS, GLES20.GL_FLOAT, false, 0, 0
        )

        if (screenCoordinateLocation >= 0) {
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, screenBufferId)
            GLES20.glEnableVertexAttribArray(screenCoordinateLocation)
            GLES20.glVertexAttribPointer(
                screenCoordinateLocation, TEX_COMPONENTS, GLES20.GL_FLOAT, false, 0, 0
            )
        }

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0)
        indexUpload.position(0)
        GLES20.glDrawElements(
            GLES20.GL_TRIANGLES, INDEX_COUNT, GLES20.GL_UNSIGNED_SHORT, indexUpload
        )
        GLES20.glDisableVertexAttribArray(positionLocation)
        GLES20.glDisableVertexAttribArray(textureCoordinateLocation)
        if (screenCoordinateLocation >= 0) GLES20.glDisableVertexAttribArray(screenCoordinateLocation)
    }

    fun initialize() {
        release()
        val ids = IntArray(3)
        GLES20.glGenBuffers(ids.size, ids, 0)
        positionBufferId = ids[0]
        textureBufferId = ids[1]
        screenBufferId = ids[2]

        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, positionBufferId)
        GLES20.glBufferData(
            GLES20.GL_ARRAY_BUFFER,
            VERTEX_COUNT * POSITION_COMPONENTS * Float.SIZE_BYTES,
            null,
            GLES20.GL_DYNAMIC_DRAW
        )
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, textureBufferId)
        GLES20.glBufferData(
            GLES20.GL_ARRAY_BUFFER,
            textureCoordinates.size * Float.SIZE_BYTES,
            floatBuffer(textureCoordinates),
            GLES20.GL_STATIC_DRAW
        )
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, screenBufferId)
        GLES20.glBufferData(
            GLES20.GL_ARRAY_BUFFER,
            screenCoordinates.size * Float.SIZE_BYTES,
            floatBuffer(screenCoordinates),
            GLES20.GL_STATIC_DRAW
        )
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
    }

    fun resetAfterContextLoss() {
        positionBufferId = 0
        textureBufferId = 0
        screenBufferId = 0
    }

    fun release() {
        val ids = intArrayOf(positionBufferId, textureBufferId, screenBufferId)
            .filter { it != 0 }
            .toIntArray()
        if (ids.isNotEmpty()) GLES20.glDeleteBuffers(ids.size, ids, 0)
        resetAfterContextLoss()
    }
}
