package com.example.camera

/**
 * Central, explicit OpenGL ES texture-unit allocation for all video & portrait shaders.
 *
 * Keeping every texture role on a dedicated, non-overlapping unit eliminates the critical
 * YUV V-plane / AI mask collision where uploading the portrait mask to GL_TEXTURE2 replaced
 * the V chroma plane and caused green/red colour distortion.
 *
 * GLES 2.0 guarantees at least 8 combined texture image units (GL_TEXTURE0..GL_TEXTURE7).
 * Every rendering pass must explicitly bind its own texture dependencies via [glEnum]
 * rather than relying on bindings left behind by previous passes.
 */
object VideoTextureUnits {
    const val Y_PLANE = 0
    const val U_PLANE = 1
    const val V_PLANE = 2
    const val UV_PACKED = 3
    const val PORTRAIT_MASK = 4
    const val LUT_3D = 5
    const val SCENE_COLOR = 6
    const val BOKEH_BLUR = 7

    /** External OES camera texture used exclusively by [GlLutPreviewView]. */
    const val OES_CAMERA = 0

    const val MAX_SUPPORTED_GLES20_UNITS = 8

    val allVideoUnits: IntArray = intArrayOf(
        Y_PLANE,
        U_PLANE,
        V_PLANE,
        UV_PACKED,
        PORTRAIT_MASK,
        LUT_3D,
        SCENE_COLOR,
        BOKEH_BLUR
    )

    val unitLabels: Map<Int, String> = mapOf(
        Y_PLANE to "Y_PLANE",
        U_PLANE to "U_PLANE",
        V_PLANE to "V_PLANE",
        UV_PACKED to "UV_PACKED",
        PORTRAIT_MASK to "PORTRAIT_MASK",
        LUT_3D to "LUT_3D",
        SCENE_COLOR to "SCENE_COLOR",
        BOKEH_BLUR to "BOKEH_BLUR"
    )

    /** Returns `GLES20.GL_TEXTURE0 + unit` as an integer constant. */
    fun glTextureEnum(unit: Int): Int {
        require(unit in 0 until MAX_SUPPORTED_GLES20_UNITS) {
            "Texture unit $unit out of GLES 2.0 guaranteed range [0..${MAX_SUPPORTED_GLES20_UNITS - 1}]"
        }
        return 0x84C0 + unit // GL_TEXTURE0 == 0x84C0
    }

    /** Verifies all allocated video texture units are distinct and within GLES 2.0 guarantees. */
    fun verifyNoCollisions(): Boolean {
        return allVideoUnits.size == allVideoUnits.toSet().size &&
            allVideoUnits.all { it in 0 until MAX_SUPPORTED_GLES20_UNITS } &&
            PORTRAIT_MASK != Y_PLANE &&
            PORTRAIT_MASK != U_PLANE &&
            PORTRAIT_MASK != V_PLANE &&
            PORTRAIT_MASK != UV_PACKED &&
            PORTRAIT_MASK != LUT_3D
    }
}
