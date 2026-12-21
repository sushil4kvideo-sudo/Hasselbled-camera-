package com.example.camera

import android.opengl.GLES20
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.ShortBuffer

/** 12-strip rolling-shutter mesh used by the native EIS+ pose engine. */
internal class EisPlusGlMesh {
    companion object {
        const val ROW_COUNT = 12
        private const val VERTEX_COUNT = (ROW_COUNT + 1) * 2
        private const val POSITION_COMPONENTS = 4
        private const val TEX_COMPONENTS = 2
        private const val INDEX_COUNT = ROW_COUNT * 6
        private fun floatBuffer(size: Int) = ByteBuffer.allocateDirect(size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder()).asFloatBuffer()
        private fun shortBuffer(values: ShortArray) = ByteBuffer.allocateDirect(values.size * Short.SIZE_BYTES).order(ByteOrder.nativeOrder()).asShortBuffer().apply { put(values); position(0) }
        private val texCoords = FloatArray(VERTEX_COUNT * 2).also { out ->
            for (row in 0..ROW_COUNT) { val y=row.toFloat()/ROW_COUNT; val o=row*4; out[o]=0f; out[o+1]=y; out[o+2]=1f; out[o+3]=y }
        }
        private val screenCoords = FloatArray(VERTEX_COUNT * 2).also { out ->
            for (row in 0..ROW_COUNT) { val y=1f-row.toFloat()/ROW_COUNT; val o=row*4; out[o]=0f; out[o+1]=y; out[o+2]=1f; out[o+3]=y }
        }
        private val indices = ShortArray(INDEX_COUNT).also { out ->
            for (triangle in 0 until ROW_COUNT*2) for (corner in 0..2) out[triangle*3+corner]=(triangle+corner).toShort()
        }
        fun droppedFrameHomographies() = FloatArray(ROW_COUNT*9).also { out -> repeat(ROW_COUNT) { row -> val o=row*9; out[o]=1f; out[o+4]=1f; out[o+8]=0.9f } }
    }
    private val positions=FloatArray(VERTEX_COUNT*POSITION_COMPONENTS)
    private val positionBuffer=floatBuffer(positions.size)
    private val texBuffer=floatBuffer(texCoords.size).apply { put(texCoords); position(0) }
    private val screenBuffer=floatBuffer(screenCoords.size).apply { put(screenCoords); position(0) }
    private val indexBuffer=shortBuffer(indices)

    /** Set 12-strip mesh vertex attributes; draw is deliberately deferred until uniforms are set. */
    fun bind(positionLocation:Int, yuvCoordinateLocation:Int, screenCoordinateLocation:Int, rowHomographies:FloatArray) {
        require(rowHomographies.size==ROW_COUNT*9) { "Invalid EIS+ row homography count: ${rowHomographies.size}" }
        for (boundary in 0..ROW_COUNT) {
            val m=(if(boundary==0) 0 else boundary-1)*9
            val y=1f-2f*boundary.toFloat()/ROW_COUNT
            for(side in 0..1) {
                val x=if(side==0) -1f else 1f
                val o=(boundary*2+side)*POSITION_COMPONENTS
                positions[o]=x*rowHomographies[m]+y*rowHomographies[m+1]+rowHomographies[m+2]
                positions[o+1]=x*rowHomographies[m+3]+y*rowHomographies[m+4]+rowHomographies[m+5]
                positions[o+2]=0f
                positions[o+3]=x*rowHomographies[m+6]+y*rowHomographies[m+7]+rowHomographies[m+8]
            }
        }
        positionBuffer.clear(); positionBuffer.put(positions); positionBuffer.position(0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER,0); GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER,0)
        GLES20.glEnableVertexAttribArray(positionLocation)
        GLES20.glVertexAttribPointer(positionLocation,POSITION_COMPONENTS,GLES20.GL_FLOAT,false,0,positionBuffer)
        GLES20.glEnableVertexAttribArray(yuvCoordinateLocation)
        GLES20.glVertexAttribPointer(yuvCoordinateLocation,TEX_COMPONENTS,GLES20.GL_FLOAT,false,0,texBuffer)
        GLES20.glEnableVertexAttribArray(screenCoordinateLocation)
        GLES20.glVertexAttribPointer(screenCoordinateLocation,TEX_COMPONENTS,GLES20.GL_FLOAT,false,0,screenBuffer)
    }

    fun draw() {
        GLES20.glBindBuffer(GLES20.GL_ELEMENT_ARRAY_BUFFER,0)
        GLES20.glDrawElements(GLES20.GL_TRIANGLES,INDEX_COUNT,GLES20.GL_UNSIGNED_SHORT,indexBuffer)
    }

    fun unbind(positionLocation:Int,yuvCoordinateLocation:Int,screenCoordinateLocation:Int) {
        GLES20.glDisableVertexAttribArray(positionLocation)
        GLES20.glDisableVertexAttribArray(yuvCoordinateLocation)
        GLES20.glDisableVertexAttribArray(screenCoordinateLocation)
    }
}
