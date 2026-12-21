package com.example.camera.stabilization

/** CPU-side 12-strip mesh matching the MGC forward row-homography contract. */
internal object MgcEisMesh {
    const val ROW_COUNT = 12
    const val VERTEX_COUNT = (ROW_COUNT + 1) * 2
    const val INDEX_COUNT = ROW_COUNT * 6

    val indices: ShortArray = ShortArray(INDEX_COUNT).also { out ->
        var cursor = 0
        for (row in 0 until ROW_COUNT) {
            val tl = row * 2
            val tr = tl + 1
            val bl = tl + 2
            val br = tl + 3
            out[cursor++] = tl.toShort()
            out[cursor++] = bl.toShort()
            out[cursor++] = tr.toShort()
            out[cursor++] = tr.toShort()
            out[cursor++] = bl.toShort()
            out[cursor++] = br.toShort()
        }
    }

    val textureCoordinates: FloatArray = FloatArray(VERTEX_COUNT * 2).also { out ->
        for (boundary in 0..ROW_COUNT) {
            val y = boundary.toFloat() / ROW_COUNT
            val offset = boundary * 4
            out[offset] = 0f
            out[offset + 1] = y
            out[offset + 2] = 1f
            out[offset + 3] = y
        }
    }

    /** Four-component clip-space vertices preserve projective W for the GPU divide. */
    fun warpedPositions(rowHomographies: FloatArray): FloatArray {
        require(rowHomographies.size == ROW_COUNT * 9)
        val output = FloatArray(VERTEX_COUNT * 4)
        for (boundary in 0..ROW_COUNT) {
            val m = (if (boundary == 0) 0 else boundary - 1) * 9
            val y = 1f - 2f * boundary.toFloat() / ROW_COUNT
            for (side in 0..1) {
                val x = if (side == 0) -1f else 1f
                val p = (boundary * 2 + side) * 4
                output[p] = x * rowHomographies[m] + y * rowHomographies[m + 1] + rowHomographies[m + 2]
                output[p + 1] = x * rowHomographies[m + 3] + y * rowHomographies[m + 4] + rowHomographies[m + 5]
                output[p + 2] = 0f
                output[p + 3] = x * rowHomographies[m + 6] + y * rowHomographies[m + 7] + rowHomographies[m + 8]
            }
        }
        return output
    }
}
