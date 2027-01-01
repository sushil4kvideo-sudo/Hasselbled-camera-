package com.example.camera

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class StartupOptimizationTest {

    private fun readProjectFile(path: String): String {
        val f1 = File(path)
        val f2 = File("app/$path")
        val target = when {
            f1.exists() -> f1
            f2.exists() -> f2
            else -> throw AssertionError("File not found: $path")
        }
        return target.readText()
    }

    @Test
    fun cameraScreen_removesCustomPermissionScreenAndRequestsPermissionsLazily() {
        val screen = readProjectFile("src/main/java/com/example/ui/screens/CameraScreen.kt")
        assertFalse("Custom PermissionEmptyView must be completely removed", screen.contains("PermissionEmptyView"))
        assertTrue(
            "Cold start must request CAMERA, RECORD_AUDIO, and gallery permissions together after first frame",
            screen.contains("startupPermissionsLauncher.launch(") &&
                screen.contains("Manifest.permission.CAMERA") &&
                screen.contains("Manifest.permission.RECORD_AUDIO") &&
                screen.contains("Manifest.permission.READ_MEDIA_IMAGES")
        )
        assertTrue(
            "RECORD_AUDIO must also be requested on demand if previously denied",
            screen.contains("audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)")
        )
        assertTrue(
            "CameraScreen must refresh permissions on ON_RESUME for instant warm starts",
            screen.contains("Lifecycle.Event.ON_RESUME")
        )
        assertTrue(
            "CameraScreen must start background prewarm and mark TTID",
            screen.contains("cameraEngine.prewarmAsync()") &&
                screen.contains("StartupProfiler.markFirstComposeFrame()")
        )
        assertFalse(
            "CameraScreen must not eagerly construct GlLutPreviewView on cold start",
            screen.contains("val glLutPreviewView = remember { GlLutPreviewView(context) }")
        )
    }

    @Test
    fun cameraEngine_defersHeavyInitAndLensDiscoveryOffMainThread() {
        val engine = readProjectFile("src/main/java/com/example/camera/CameraEngine.kt")
        assertFalse(
            "CameraEngine must NOT call lensDetector.discoverAll() synchronously in constructor",
            engine.contains("var discoveryReport: AuxiliaryDiscoveryReport = lensDetector.discoverAll()")
        )
        assertTrue(
            "CameraEngine must expose background ensureLensDiscovery() and prewarmAsync()",
            engine.contains("suspend fun ensureLensDiscovery()") &&
                engine.contains("fun prewarmAsync()")
        )
        assertTrue(
            "CameraEngine must lazily initialize zoom/analyzer threads",
            engine.contains("nativeZoomThreadDelegate = lazy") &&
                engine.contains("yuvAnalyzerExecutorDelegate = lazy") &&
                engine.contains("portraitAnalyzerExecutorDelegate = lazy")
        )
    }

    @Test
    fun mlEngines_deferBuffersAndThreadsLazily() {
        val portrait = readProjectFile("src/main/java/com/example/camera/PortraitAiEngine.kt")
        val depth = readProjectFile("src/main/java/com/example/camera/DepthAnythingV2Engine.kt")
        val esrgan = readProjectFile("src/main/java/com/example/camera/RealEsrganZoomEngine.kt")

        assertTrue(portrait.contains("executorDelegate = lazy") && portrait.contains("inputTensorBuf by lazy"))
        assertTrue(depth.contains("executorDelegate = lazy") && depth.contains("inputTensorBuf by lazy"))
        assertTrue(esrgan.contains("executorDelegate = lazy") && esrgan.contains("vulkanInfo: Pair<Boolean, String> by lazy"))
    }

    @Test
    fun settingsRepoAndManifest_optimizeColdAndWarmStart() {
        val repo = readProjectFile("src/main/java/com/example/data/SettingsRepository.kt")
        val manifest = readProjectFile("src/main/AndroidManifest.xml")
        val splashTheme = readProjectFile("src/main/res/values-v31/themes.xml")

        assertFalse(
            "SettingsRepository must not force unconditional DataStore edit() via onStart on every cold start",
            repo.contains(".onStart {")
        )
        assertTrue(
            "MainActivity must use launchMode singleTop for instant warm starts",
            manifest.contains("android:launchMode=\"singleTop\"")
        )
        assertTrue(
            "Android 12+ splash screen must use 0ms animation duration",
            splashTheme.contains("windowSplashScreenAnimationDuration\">0<")
        )
    }
}
