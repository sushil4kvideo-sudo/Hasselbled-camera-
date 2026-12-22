package com.example.camera

import android.view.Surface
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class SlowMoAndTimeLapseTest {

    @Test
    fun slowMo_120_240_480_to_30fps_producesExactMonotonicDurations() {
        // 1 second captured at 120fps played at 30fps -> 4s output (4x)
        assertEquals(4_000L, SlowMoTimestampMath.computeExpectedOutputDurationMs(120L, 30))
        // 1 second captured at 240fps played at 30fps -> 8s output (8x)
        assertEquals(8_000L, SlowMoTimestampMath.computeExpectedOutputDurationMs(240L, 30))
        // 1 second captured at 480fps played at 30fps -> 16s output (16x)
        assertEquals(16_000L, SlowMoTimestampMath.computeExpectedOutputDurationMs(480L, 30))

        // Verify strictly monotonic PTS with zero duplicates over 500 frames
        var prev = -1L
        for (idx in 0L until 500L) {
            val pts = SlowMoTimestampMath.computePlaybackPtsUs(idx, 30)
            assertTrue("PTS must strictly increase at frame $idx ($pts <= $prev)", pts > prev)
            prev = pts
        }
        assertEquals(0L, SlowMoTimestampMath.computePlaybackPtsUs(0L, 30))
        assertEquals(1_000_000L, SlowMoTimestampMath.computePlaybackPtsUs(30L, 30))
    }

    @Test
    fun slowMo_measuredCaptureFps_and_dropEstimation() {
        // 241 frames over exactly 1.0 second = 240.0 FPS, 0 drops
        val fps240 = SlowMoTimestampMath.computeMeasuredCaptureFps(241L, 0L, 1_000_000_000L)
        assertEquals(240.0, fps240, 0.01)
        assertEquals(0L, SlowMoTimestampMath.estimateDroppedFrames(241L, 0L, 1_000_000_000L, 240))
        assertEquals(8.0, SlowMoTimestampMath.computeEffectiveSlowFactor(fps240, 240, 30), 0.01)

        // 201 frames over 1.0 second when targeting 240fps -> 40 drops
        val drops = SlowMoTimestampMath.estimateDroppedFrames(201L, 0L, 1_000_000_000L, 240)
        assertEquals(40L, drops)
    }

    @Test
    fun timeLapse_intervals_speedup_and_monotonicPts() {
        assertEquals(500L, TimeLapseScheduleMath.intervalSecondsToMs(0.5))
        assertEquals(1_000L, TimeLapseScheduleMath.intervalSecondsToMs(1.0))
        assertEquals(60_000L, TimeLapseScheduleMath.intervalSecondsToMs(60.0))

        assertEquals(15.0, TimeLapseScheduleMath.computeSpeedupFactor(0.5, 30), 0.001)
        assertEquals(30.0, TimeLapseScheduleMath.computeSpeedupFactor(1.0, 30), 0.001)
        assertEquals(60.0, TimeLapseScheduleMath.computeSpeedupFactor(2.0, 30), 0.001)
        assertEquals(150.0, TimeLapseScheduleMath.computeSpeedupFactor(5.0, 30), 0.001)
        assertEquals(300.0, TimeLapseScheduleMath.computeSpeedupFactor(10.0, 30), 0.001)
        assertEquals(900.0, TimeLapseScheduleMath.computeSpeedupFactor(30.0, 30), 0.001)
        assertEquals(1800.0, TimeLapseScheduleMath.computeSpeedupFactor(60.0, 30), 0.001)

        // 60 captured frames played back at 30fps = exact 2s output MP4
        assertEquals(2_000L, TimeLapseScheduleMath.computeExpectedOutputDurationMs(60L, 30))

        assertEquals("0.5s", TimeLapseScheduleMath.formatIntervalShort(0.5))
        assertEquals("1s", TimeLapseScheduleMath.formatIntervalShort(1.0))
        assertEquals("30s", TimeLapseScheduleMath.formatIntervalShort(30.0))

        var prev = -1L
        for (idx in 0L until 300L) {
            val pts = TimeLapseScheduleMath.computePlaybackPtsUs(idx, 30)
            assertTrue("Time-lapse PTS must strictly increase at $idx", pts > prev)
            prev = pts
        }
    }

    @Test
    fun highSpeedFilter_excludesNormalVideoFpsRanges() {
        val mixedRanges = listOf(
            30 to 30,
            15 to 30,
            30 to 60,
            60 to 60,
            30 to 90,
            30 to 120,
            120 to 120,
            30 to 240,
            240 to 240,
            480 to 480
        )
        val result = HighSpeedMatrixMath.filterGenuineSlowMoFpsTargets(mixedRanges)
        assertEquals(listOf(120, 240, 480), result)

        // Device with only normal 30/60 FPS ranges must return ZERO Slow-Mo options
        val normalOnly = listOf(15 to 30, 30 to 30, 30 to 60, 60 to 60)
        assertTrue(HighSpeedMatrixMath.filterGenuineSlowMoFpsTargets(normalOnly).isEmpty())
    }

    @Test
    fun previewTransform_zeroStretch_and_fullCoverage_portraitAndLandscape() {
        val streams = listOf(1280 to 720, 1920 to 1080, 3840 to 2160)
        val portraitViews = listOf(1080f to 1920f, 1080f to 2400f, 1080f to 1440f)
        val landscapeViews = listOf(1920f to 1080f, 2400f to 1080f, 1440f to 1080f)
        val sensorOrients = listOf(90, 270, 0, 180)

        for ((sw, sh) in streams) {
            for (sensor in sensorOrients) {
                val portraitMounted = (sensor == 90 || sensor == 270)
                val rot0Aspect = if (portraitMounted) sh.toFloat() / sw.toFloat() else sw.toFloat() / sh.toFloat()

                for ((vw, vh) in portraitViews) {
                    for (rot in listOf(Surface.ROTATION_0, Surface.ROTATION_180)) {
                        val p = NativePreviewTransformMath.computeTransform(vw, vh, sw, sh, sensor, rot)
                        assertNotNull(p)
                        val rw = p!!.renderedContentWidth(vw, vh)
                        val rh = p.renderedContentHeight(vw, vh)
                        assertTrue("Portrait rendered width $rw < view $vw", rw + 0.5f >= vw)
                        assertTrue("Portrait rendered height $rh < view $vh", rh + 0.5f >= vh)
                        val actualAspect = rw / rh
                        assertTrue(
                            "Portrait stretch detected: actual=$actualAspect expected=$rot0Aspect (view=${vw}x$vh stream=${sw}x$sh sensor=$sensor rot=$rot)",
                            abs(actualAspect - rot0Aspect) < 0.002f
                        )
                    }
                }

                for ((vw, vh) in landscapeViews) {
                    val expectedLandscapeAspect = 1f / rot0Aspect
                    for (rot in listOf(Surface.ROTATION_90, Surface.ROTATION_270)) {
                        val p = NativePreviewTransformMath.computeTransform(vw, vh, sw, sh, sensor, rot)
                        assertNotNull(p)
                        val rw = p!!.renderedContentWidth(vw, vh)
                        val rh = p.renderedContentHeight(vw, vh)
                        assertTrue("Landscape rendered width $rw < view $vw", rw + 0.5f >= vw)
                        assertTrue("Landscape rendered height $rh < view $vh", rh + 0.5f >= vh)
                        val actualAspect = rw / rh
                        assertTrue(
                            "Landscape stretch detected: actual=$actualAspect expected=$expectedLandscapeAspect (view=${vw}x$vh stream=${sw}x$sh sensor=$sensor rot=$rot)",
                            abs(actualAspect - expectedLandscapeAspect) < 0.002f
                        )
                    }
                }
            }
        }
    }
}
