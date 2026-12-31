package com.example.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PortraitMaskMathTest {

    @Test
    fun computeLetterbox_preservesAspectRatioAndRoundTripsUv() {
        val cases = listOf(
            4000 to 3000, // 4:3 landscape
            3000 to 4000, // 3:4 portrait
            1920 to 1080, // 16:9 landscape
            1080 to 1920, // 9:16 portrait
            1024 to 1024  // 1:1 square
        )
        for ((w, h) in cases) {
            val spec = PortraitMaskMath.computeLetterbox(w, h, 256)
            assertEquals(256, spec.dstSize)
            assertTrue(spec.scaledWidth in 1..256)
            assertTrue(spec.scaledHeight in 1..256)
            val expectedAspect = w.toFloat() / h.toFloat()
            val actualAspect = spec.scaledWidth.toFloat() / spec.scaledHeight.toFloat()
            assertEquals("Aspect mismatch for ${w}x$h", expectedAspect, actualAspect, 0.02f)

            // Center maps near (127.5, 127.5)
            assertEquals(127.5f, spec.imageUvToMaskX(0.5f), 1.5f)
            assertEquals(127.5f, spec.imageUvToMaskY(0.5f), 1.5f)
            // Edges land strictly inside padded region
            assertEquals(spec.padX.toFloat(), spec.imageUvToMaskX(0f), 0.01f)
            assertEquals(spec.padY.toFloat(), spec.imageUvToMaskY(0f), 0.01f)
        }
    }

    @Test
    fun decodeMulticlassOutput_handlesBothSoftmaxProbabilitiesAndRawLogits() {
        val w = 4
        val h = 1
        val n = w * h
        // Pixel 0: pure background
        // Pixel 1: wispy hair blend (0.45 bg, 0.55 hair)
        // Pixel 2: face skin
        // Pixel 3: clothes
        val softmaxProbs = floatArrayOf(
            0.98f, 0.01f, 0.00f, 0.00f, 0.01f, 0.00f,
            0.45f, 0.55f, 0.00f, 0.00f, 0.00f, 0.00f,
            0.01f, 0.00f, 0.02f, 0.95f, 0.01f, 0.01f,
            0.02f, 0.00f, 0.01f, 0.00f, 0.96f, 0.01f
        )
        val decodedProb = PortraitMaskMath.decodeMulticlassOutput(softmaxProbs, w, h)
        assertTrue("Background should be ~0", decodedProb.subjectAlpha[0] < 0.05f)
        assertTrue("Hair wisp should preserve soft mid-high alpha", decodedProb.subjectAlpha[1] in 0.50f..0.70f)
        assertEquals(0.55f, decodedProb.hairWeight[1], 0.01f)
        assertTrue("Face skin should be 1.0", decodedProb.subjectAlpha[2] > 0.98f)
        assertTrue("Clothes should be 1.0", decodedProb.subjectAlpha[3] > 0.98f)

        // Equivalent raw logits (definitely NOT summing to 1)
        val rawLogits = floatArrayOf(
            6.0f, -2.0f, -3.0f, -3.0f, -2.0f, -3.0f,
            0.0f, 0.2f, -6.0f, -6.0f, -6.0f, -6.0f,
            -4.0f, -4.0f, -2.0f, 5.0f, -3.0f, -3.0f,
            -4.0f, -4.0f, -3.0f, -4.0f, 5.5f, -3.0f
        )
        val decodedLogit = PortraitMaskMath.decodeMulticlassOutput(rawLogits, w, h)
        assertTrue("Logit background should be ~0", decodedLogit.subjectAlpha[0] < 0.05f)
        assertTrue("Logit hair should preserve soft alpha", decodedLogit.subjectAlpha[1] in 0.50f..0.75f)
        assertTrue("Logit face should be ~1", decodedLogit.subjectAlpha[2] > 0.95f)
        assertTrue("Logit clothes should be ~1", decodedLogit.subjectAlpha[3] > 0.95f)
        assertEquals(n, decodedLogit.backgroundProb.size)
    }

    @Test
    fun softConfidenceCurveAndRefineSelfieAlpha_suppressMistKeepHairSoft() {
        assertEquals(0f, PortraitMaskMath.softConfidenceCurve(0.05f), 0.0001f)
        assertEquals(1f, PortraitMaskMath.softConfidenceCurve(0.95f), 0.0001f)
        val mid = PortraitMaskMath.softConfidenceCurve(0.49f)
        assertTrue("Mid confidence must stay soft, got $mid", mid in 0.35f..0.65f)

        val raw = floatArrayOf(0.05f, 0.50f, 0.95f)
        val dst = FloatArray(3)
        PortraitMaskMath.refineSelfieAlpha(raw, dst, 3)
        assertEquals(0f, dst[0], 0.0001f)
        assertTrue(dst[1] in 0.40f..0.60f)
        assertEquals(1f, dst[2], 0.0001f)
    }

    @Test
    fun stabilizeTemporally_smoothsJitterAndTracksFastMotion() {
        val prev = floatArrayOf(0.50f, 0.10f)
        val curr = floatArrayOf(0.54f, 0.90f) // pixel 0: tiny jitter (+0.04), pixel 1: large motion (+0.80)
        val out = FloatArray(2)
        PortraitMaskMath.stabilizeTemporally(prev, curr, out, count = 2, hasPrevious = true)

        // Small jitter should stay close to previous (strong smoothing)
        val deltaJitter = abs(out[0] - prev[0])
        assertTrue("Expected heavy jitter damping, got delta=$deltaJitter", deltaJitter < 0.02f)

        // Large motion should track rapidly toward current (no ghosting)
        assertTrue("Expected fast tracking on large motion, got ${out[1]}", out[1] > 0.78f)
    }

    @Test
    fun guidedFilterRefine_snapsMaskToLuminanceEdge() {
        val w = 16
        val h = 16
        val guide = FloatArray(w * h)
        val coarse = FloatArray(w * h)
        val out = FloatArray(w * h)

        // True sharp edge at x = 8 (bright subject left, dark background right)
        for (y in 0 until h) {
            for (x in 0 until w) {
                guide[y * w + x] = if (x < 8) 0.92f else 0.08f
                // Coarse blurry alpha ramping over x = 5..11
                coarse[y * w + x] = ((11f - x) / 6f).coerceIn(0f, 1f)
            }
        }
        PortraitMaskMath.guidedFilterRefine(guide, coarse, out, w, h, radius = 3, eps = 0.002f)

        val leftOfEdge = out[8 * w + 7]
        val rightOfEdge = out[8 * w + 8]
        val refinedStep = leftOfEdge - rightOfEdge
        val coarseStep = coarse[8 * w + 7] - coarse[8 * w + 8]
        assertTrue(
            "Guided filter should sharpen step at luminance edge: refined=$refinedStep vs coarse=$coarseStep",
            refinedStep > coarseStep + 0.15f
        )
    }

    @Test
    fun computeBackgroundDepthField_foregroundZeroAndIncreasesWithDistanceAndHeight() {
        val w = 48
        val h = 48
        val alpha = FloatArray(w * h)
        // Small subject block in the lower center
        for (y in 24 until 44) {
            for (x in 18 until 30) {
                alpha[y * w + x] = 1f
            }
        }
        val depth = FloatArray(w * h)
        PortraitMaskMath.computeBackgroundDepthField(alpha, depth, w, h)

        // Inside subject core -> 0.0
        assertEquals(0f, depth[32 * w + 24], 0.0001f)
        // Near background right beside subject < far background top corner
        val nearBg = depth[32 * w + 16]
        val farTopBg = depth[2 * w + 2]
        assertTrue("Expected nearBg ($nearBg) < farTopBg ($farTopBg)", nearBg < farTopBg)
        assertTrue("Expected far top background strongly blurred ($farTopBg)", farTopBg > 0.70f)
    }

    @Test
    fun premultipliedBackgroundBlur_preventsBrightForegroundHaloBleeding() {
        val w = 24
        val h = 24
        val src = IntArray(w * h)
        val alpha = FloatArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val isFg = x in 8..15 && y in 6..18
                alpha[y * w + x] = if (isFg) 1f else 0f
                // Blazing white subject against deep black background
                src[y * w + x] = if (isFg) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
            }
        }

        val blurred = PortraitMaskMath.premultipliedBackgroundBlur(src, alpha, w, h, radius = 4)
        // Background pixel directly adjacent to the bright subject must NOT glow white
        val adjacentBgR = (blurred[12 * w + 7] shr 16) and 0xFF
        assertTrue("Foreground color bled halo into background: R=$adjacentBgR", adjacentBgR < 20)
    }

    @Test
    fun fillTensorFromPackedYuv_respectsRotationAndMirroring() {
        val srcW = 8
        val srcH = 6
        val y = ByteArray(srcW * srcH) { 16 } // dark base
        val u = ByteArray((srcW / 2) * (srcH / 2)) { 128.toByte() }
        val v = ByteArray((srcW / 2) * (srcH / 2)) { 128.toByte() }
        // Place a bright pixel at raw sensor (sx=0, sy=0)
        y[0] = 250.toByte()

        val tensor = FloatArray(16 * 16 * 3)
        val guide = FloatArray(16 * 16)

        // rot=90: raw (0,0) -> upright (ux = srcH - 1 - 0 = 5, uy = 0) -> top-right!
        val spec90 = PortraitMaskMath.fillTensorFromPackedYuv(
            y, u, v, srcW, srcH, rotationDegrees = 90, mirrorHorizontal = false,
            outTensor = tensor, outGuideLuma = guide, zeroToOne = true, dstSize = 16
        )
        val brightTopRight = guide[spec90.padY * 16 + (spec90.padX + spec90.scaledWidth - 1)]
        val darkTopLeft = guide[spec90.padY * 16 + spec90.padX]
        assertTrue("rot=90 unmirrored should put raw(0,0) at top-right: $brightTopRight vs $darkTopLeft", brightTopRight > 0.7f && darkTopLeft < 0.2f)

        // rot=90 + mirrorHorizontal=true -> top-left!
        val spec90m = PortraitMaskMath.fillTensorFromPackedYuv(
            y, u, v, srcW, srcH, rotationDegrees = 90, mirrorHorizontal = true,
            outTensor = tensor, outGuideLuma = guide, zeroToOne = true, dstSize = 16
        )
        val brightTopLeft = guide[spec90m.padY * 16 + spec90m.padX]
        assertTrue("rot=90 mirrored should put raw(0,0) at top-left: $brightTopLeft", brightTopLeft > 0.7f)

        // rot=0 unmirrored -> top-left, [-1, 1] normalization verified
        val spec0 = PortraitMaskMath.fillTensorFromPackedYuv(
            y, u, v, srcW, srcH, rotationDegrees = 0, mirrorHorizontal = false,
            outTensor = tensor, outGuideLuma = guide, zeroToOne = false, dstSize = 16
        )
        val idx0 = spec0.padY * 16 + spec0.padX
        assertTrue("rot=0 should normalize bright pixel near +1.0, got ${tensor[idx0 * 3]}", tensor[idx0 * 3] > 0.8f)
        val darkIdx = (spec0.padY + spec0.scaledHeight - 1) * 16 + (spec0.padX + spec0.scaledWidth - 1)
        assertTrue("rot=0 should normalize dark pixel near -1.0, got ${tensor[darkIdx * 3]}", tensor[darkIdx * 3] < -0.7f)
    }

    @Test
    fun compositeTwoLayerPortrait_preservesResolutionAndKeepsForegroundRazorSharp() {
        val w = 32
        val h = 24
        val sharp = IntArray(w * h) { 0xFF102030.toInt() }
        val nearBlur = IntArray(w * h) { 0xFF405060.toInt() }
        val farBlur = IntArray(w * h) { 0xFFAA2211.toInt() }
        val out = IntArray(w * h)
        val alpha = FloatArray(16 * 16)
        val depth = FloatArray(16 * 16) { 1f }
        val spec = PortraitMaskMath.computeLetterbox(w, h, 16)

        // Mark upper-left quadrant as solid foreground (alpha = 1)
        for (my in 0 until 8) {
            for (mx in 0 until 8) {
                alpha[my * 16 + mx] = 1f
                depth[my * 16 + mx] = 0f
            }
        }
        // Distinctive foreground color
        sharp[2 * w + 2] = 0xFF123456.toInt()

        PortraitMaskMath.compositeTwoLayerPortrait(
            sharpSrcArgb = sharp,
            outArgb = out,
            srcW = w,
            srcH = h,
            blurNearArgb = nearBlur,
            blurFarArgb = farBlur,
            blurW = w,
            blurH = h,
            alphaMask = alpha,
            depthField = depth,
            spec = spec,
            strength = 1.0f
        )

        // Foreground pixel untouched at exact original value
        assertEquals(0xFF123456.toInt(), out[2 * w + 2])
        // Far background corner receives far blur layer color
        val bgIdx = (h - 2) * w + (w - 2)
        assertEquals(0xFFAA2211.toInt(), out[bgIdx])
    }

    @Test
    fun bokehStyle_fromStorage_defaultsSafelyToNatural() {
        assertEquals(PortraitBokehStyle.NATURAL, PortraitBokehStyle.fromStorage(null))
        assertEquals(PortraitBokehStyle.NATURAL, PortraitBokehStyle.fromStorage("unknown"))
        assertEquals(PortraitBokehStyle.NATURAL, PortraitBokehStyle.fromStorage("natural"))
        assertEquals(PortraitBokehStyle.CREAMY, PortraitBokehStyle.fromStorage("CREAMY"))
        assertEquals(PortraitBokehStyle.CREAMY, PortraitBokehStyle.fromStorage("creamy"))
    }

    @Test
    fun isMaskFresh_checksTimestampAndLensKey() {
        assertTrue(
            PortraitMaskMath.isMaskFresh(
                maskTimestampNs = 1_000_000_000L,
                frameTimestampNs = 1_100_000_000L,
                maskLensKey = "0:",
                expectedLensKey = "0:"
            )
        )
        // Stale mask beyond default threshold
        assertTrue(
            !PortraitMaskMath.isMaskFresh(
                maskTimestampNs = 1_000_000_000L,
                frameTimestampNs = 1_600_000_000L,
                maskLensKey = "0:",
                expectedLensKey = "0:"
            )
        )
        // Lens switched -> mask invalid immediately even if timestamp is fresh
        assertTrue(
            !PortraitMaskMath.isMaskFresh(
                maskTimestampNs = 1_000_000_000L,
                frameTimestampNs = 1_033_000_000L,
                maskLensKey = "0:",
                expectedLensKey = "1:"
            )
        )
    }

    @Test
    fun refineHairAndEdgeMatte_preservesCoreSuppressesBackgroundAndKeepsWisps() {
        val w = 8
        val h = 4
        val guide = FloatArray(w * h) { x -> if (x % 2 == 0) 0.85f else 0.15f }
        val alpha = FloatArray(w * h) { 0.01f }
        val hair = FloatArray(w * h) { 0f }
        val out = FloatArray(w * h)

        // Solid interior foreground pixel
        alpha[1 * w + 1] = 0.99f
        // Wispy hair transition pixel with strong hair weight
        alpha[1 * w + 4] = 0.48f
        hair[1 * w + 4] = 0.8f
        // Clean distant background
        alpha[2 * w + 6] = 0.02f

        PortraitMaskMath.refineHairAndEdgeMatte(guide, alpha, out, w, h, hair)

        assertEquals(1f, out[1 * w + 1], 0.0001f)
        assertEquals(0f, out[2 * w + 6], 0.0001f)
        assertTrue("Expected wispy hair alpha preserved in mid-range, got ${out[1 * w + 4]}", out[1 * w + 4] in 0.35f..0.65f)
    }

    @Test
    fun decontaminateForegroundColor_pullsEdgeTowardCoreWithoutChangingInterior() {
        val w = 12
        val h = 12
        val src = IntArray(w * h) { 0xFF00FF00.toInt() } // green background
        val alpha = FloatArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (x in 4..8 && y in 4..8) {
                    alpha[y * w + x] = 1f
                    src[y * w + x] = 0xFFDC9678.toInt() // warm skin core
                }
            }
        }
        // Semi-transparent edge pixel contaminated by green background spill
        val edgeIdx = 6 * w + 3
        alpha[edgeIdx] = 0.5f
        src[edgeIdx] = 0xFF20E020.toInt()

        val cleaned = PortraitMaskMath.decontaminateForegroundColor(src, alpha, w, h, searchRadius = 2)
        // Interior pixel unchanged
        assertEquals(0xFFDC9678.toInt(), cleaned[6 * w + 6])
        // Edge pixel shifted away from green toward warm skin red channel
        val beforeR = (src[edgeIdx] shr 16) and 0xFF
        val afterR = (cleaned[edgeIdx] shr 16) and 0xFF
        assertTrue("Expected red channel restored on edge pixel: $beforeR -> $afterR", afterR > beforeR + 30)
    }

    @Test
    fun premultipliedOpticalBokeh_creamyDiffersFromNaturalAndExcludesForegroundHalo() {
        val w = 24
        val h = 24
        val src = IntArray(w * h) { 0xFF101014.toInt() }
        val alpha = FloatArray(w * h)
        for (y in 0 until h) {
            for (x in 0 until w) {
                if (x in 9..14 && y in 8..16) {
                    alpha[y * w + x] = 1f
                    src[y * w + x] = 0xFFFFFFFF.toInt() // bright foreground block
                }
            }
        }
        // Specular point light far from foreground
        src[3 * w + 3] = 0xFFFFFFFF.toInt()

        val natural = PortraitMaskMath.premultipliedOpticalBokeh(src, alpha, w, h, radius = 4, PortraitBokehStyle.NATURAL)
        val creamy = PortraitMaskMath.premultipliedOpticalBokeh(src, alpha, w, h, radius = 4, PortraitBokehStyle.CREAMY)

        // Adjacent background pixel next to bright foreground must stay dark (no bright halo)
        val adjNatR = (natural[12 * w + 8] shr 16) and 0xFF
        val adjCreamR = (creamy[12 * w + 8] shr 16) and 0xFF
        assertTrue("Natural halo leak: R=$adjNatR", adjNatR < 35)
        assertTrue("Creamy halo leak: R=$adjCreamR", adjCreamR < 35)

        // Creamy boosts and spreads total specular point-light bokeh energy relative to Natural.
        var energyNat = 0
        var energyCream = 0
        for (y in 0..7) {
            for (x in 0..7) {
                val i = y * w + x
                energyNat += (((natural[i] shr 16) and 0xFF) - 16).coerceAtLeast(0)
                energyCream += (((creamy[i] shr 16) and 0xFF) - 16).coerceAtLeast(0)
            }
        }
        assertTrue(
            "Expected CREAMY specular bokeh energy ($energyCream) > NATURAL ($energyNat)",
            energyCream > energyNat
        )
    }

    @Test
    fun compositeTwoLayerPortraitStyled_preservesForegroundAndDifferentiatesStyles() {
        val w = 16
        val h = 16
        val sharp = IntArray(w * h) { 0xFF202020.toInt() }
        val nearBlur = IntArray(w * h) { 0xFF406080.toInt() }
        val farBlur = IntArray(w * h) { 0xFFE0A040.toInt() }
        val outNat = IntArray(w * h)
        val outCream = IntArray(w * h)
        val alpha = FloatArray(16 * 16) { 0f }
        val depth = FloatArray(16 * 16) { 0.45f }
        val spec = PortraitMaskMath.computeLetterbox(w, h, 16)

        // Solid foreground block
        sharp[2 * w + 2] = 0xFF112233.toInt()
        alpha[2 * 16 + 2] = 1f
        depth[2 * 16 + 2] = 0f

        PortraitMaskMath.compositeTwoLayerPortraitStyled(
            sharpSrcArgb = sharp,
            outArgb = outNat,
            srcW = w, srcH = h,
            blurNearArgb = nearBlur, blurFarArgb = farBlur,
            blurW = w, blurH = h,
            alphaMask = alpha, depthField = depth, spec = spec,
            strength = 1.0f, bokehStyle = PortraitBokehStyle.NATURAL
        )
        PortraitMaskMath.compositeTwoLayerPortraitStyled(
            sharpSrcArgb = sharp,
            outArgb = outCream,
            srcW = w, srcH = h,
            blurNearArgb = nearBlur, blurFarArgb = farBlur,
            blurW = w, blurH = h,
            alphaMask = alpha, depthField = depth, spec = spec,
            strength = 1.0f, bokehStyle = PortraitBokehStyle.CREAMY
        )

        // Foreground core untouched in both styles
        assertEquals(0xFF112233.toInt(), outNat[2 * w + 2])
        assertEquals(0xFF112233.toInt(), outCream[2 * w + 2])

        // Mid-depth background pixel receives stronger far-layer creamy mix in CREAMY style
        val bgIdx = 12 * w + 12
        val natR = (outNat[bgIdx] shr 16) and 0xFF
        val creamR = (outCream[bgIdx] shr 16) and 0xFF
        assertTrue("Expected CREAMY mid-depth mix ($creamR) > NATURAL ($natR)", creamR > natR)
    }
}
