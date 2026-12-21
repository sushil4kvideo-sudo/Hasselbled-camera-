package com.example.camera

import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer

/**
 * Camera Pro's MGC 12-strip rolling-shutter mesh, implemented on the target's GLES 2 context.
 * Homographies are forward projective transforms emitted by the native MGC engine.
 */
internal class MgcEisMesh {
    companion object {
        private const val ROW_COUNT = 12
        private const val POSITION_COMPONENTS = 4
        private const val TEX_COMPONENTS = 2
        private const val VERTEX_COUNT = (ROW_COUNT + 1) * 2
        private const val INDEX_COUNT = ROW_COUNT * 6

        private val textureCoordinates = FloatArray(VERTEX_COUNT * TEX_COMPONENTS).also { output ->
            for (boundary in 0..ROW_COUNT) {
                val y = boundary.toFloat() / ROW_COUNT.toFloat()
                val offset = boundary * 4
                output[offset] = 0f
                output[offset + 1] = y
                output[offset + 2] = 1f
                output[offset + 3] = y
            }
        }

        private val indices = ShortArray(INDEX_COUNT).also { output ->
            for (triangle in 0 until ROW_COUNT * 2) {
                for (corner in 0..2) output[triangle * 3 + corner] = (triangle + corner).toShort()
            }
        }

        fun droppedFrameHomographies(): FloatArray =
            FloatArray(ROW_COUNT * 9).also { values ->
                repeat(ROW_COUNT) { row ->
                    val offset = row * 9
                    values[offset] = 1f
                    values[offset + 4] = 1f
                    // Keep the MGC video safety crop (1 / 1.1111111) even without pose coverage.
                    values[offset + 8] = 0.9f
                }
            }

        private fun directFloatBuffer(values: FloatArray): FloatBuffer =
            ByteBuffer.allocateDirect(values.size * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply { put(values); position(0) }

        private fun directShortBuffer(values: ShortArray): ShortBuffer =
            ByteBuffer.allocateDirect(values.size * Short.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asShortBuffer()
                .apply { put(values); position(0) }
    }

    private var positionBufferId = 0
    private var textureBufferId = 0
    private var indexBufferId = 0
    private val positionScratch = FloatArray(VERTEX_COUNT * POSITION_COMPONENTS)
    private val positionUpload = directFloatBuffer(positionScratch)

    fun draw(positionLocation: Int, textureCoordinateLocation: Int, rowHomographies: FloatArray) {
        require(rowHomographies.size == ROW_COUNT * 9) {
            "MGC returned ${rowHomographies.size} homography values; expected ${ROW_COUNT * 9}"
        }
        if (positionBufferId == 0 || textureBufferId == 0 || indexBufferId == 0) initialize()

        for (boundary in 0..ROW_COUNT) {
            val matrixOffset = (if (boundary == 0) 0 else boundary - 1) * 9
            val y = 1f - 2f * boundary.toFloat() / ROW_COUNT.toFloat()
            for (side in 0..1) {
                val x = if (side == 0) -1f else 1f
                val out = (boundary * 2 + side) * POSITION_COMPONENTS
                positionScratch[out] =
                    x * rowHomographies[matrixOffset] + y * rowHomographies[matrixOffset + 1] +
                        rowHomographies[matrixOffset + 2]
                positionScratch[out + 1] =
                    x * rowHomographies[matrixOffset + 3] + y * rowHomographies[matrixOffset + 4] +
                        rowHomographies[matrixOffset + 5]
                positionScratch[out + 2] = 0f
                positionScratch[out + 3] =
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
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, indexBufferId)
        GLES20.glDrawElements(
            GLES20.GL_TRIANGLES, INDEX_COUNT, GLES20.GL_UNSIGNED_SHORT, 0
        )
        GLES20.glDisableVertexAttribArray(positionLocation)
        GLES20.glDisableVertexAttribArray(textureCoordinateLocation)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0)
    }

    fun initialize() {
        release()
        val ids = IntArray(3)
        GLES20.glGenBuffers(ids.size, ids, 0)
        positionBufferId = ids[0]
        textureBufferId = ids[1]
        indexBufferId = ids[2]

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
            directFloatBuffer(textureCoordinates),
            GLES20.GL_STATIC_DRAW
        )
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, indexBufferId)
        GLES20.glBufferData(
            GLES20.GL_ELEMENT_ARRAY_BUFFER,
            indices.size * Short.SIZE_BYTES,
            directShortBuffer(indices),
            GLES20.GL_STATIC_DRAW
        )
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER, 0)
    }

    fun resetAfterContextLoss() {
        positionBufferId = 0
        textureBufferId = 0
        indexBufferId = 0
    }

    fun release() {
        val ids = intArrayOf(positionBufferId, textureBufferId, indexBufferId)
            .filter { it != 0 }.toIntArray()
        if (ids.isNotEmpty()) GLES20.glDeleteBuffers(ids.size, ids, 0)
        resetAfterContextLoss()
    }
}
