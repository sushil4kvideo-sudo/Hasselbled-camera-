package com.example.camera

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer

/**
 * Multi-lens Special Video container and regenerable playback-cache support.
 *
 * Compatible with Camera Pro's exact MP4 layout:
 * - Track 0: 1× main video stream (so standard Android galleries open the main angle)
 * - Track 1: 0.5× ultra-wide video stream
 * - Optional Track 2: 3.5× virtual telephoto video stream
 * - Optional Audio track copied from primary 1× recording
 * - Metadata track `application/x-photon-lens-map` with magic `PHOTON_SPECIAL_VIDEO_V1`
 *
 * The in-app Gallery extracts cached single-track clips (`_main_1x.mp4`, `_0_5x.mp4`, `_4x.mp4`)
 * on demand so playback can switch camera angles instantaneously with frame-accurate sync.
 */
object SpecialVideoCompanionMatcher {
    enum class LensRole { MAIN, ULTRA_WIDE, TELEPHOTO }

    data class CompanionMatch(
        val groupKey: String,
        val role: LensRole,
        val isExplicitSuffix: Boolean,
    )

    private val WIDE_SUFFIXES = listOf("_0_5x", "_0.5x", "_05x", "_ultrawide", "_ultra_wide", "_uw", "_wide")
    private val TELE_SUFFIXES = listOf("_3_5x", "_3.5x", "_35x", "_4x", "_telephoto", "_tele")
    private val MAIN_SUFFIXES = listOf("_main_1x", "_main", "_1x")

    /**
     * Classifies a video filename + relative folder to detect companion-file Special Video sets
     * produced by older Hasselbled builds, Camera Pro exports, or third-party multi-lens apps.
     */
    fun classify(relativePath: String, displayName: String): CompanionMatch {
        val normDir = relativePath.trim().replace('\\', '/').trimEnd('/').lowercase()
        val stem = displayName.substringBeforeLast('.')
        val lower = stem.lowercase()
        for (suffix in WIDE_SUFFIXES) {
            if (lower.endsWith(suffix) && stem.length > suffix.length) {
                val base = stem.dropLast(suffix.length).trimEnd('_', '-', '.', ' ').lowercase()
                return CompanionMatch("$normDir/$base", LensRole.ULTRA_WIDE, isExplicitSuffix = true)
            }
        }
        for (suffix in TELE_SUFFIXES) {
            if (lower.endsWith(suffix) && stem.length > suffix.length) {
                val base = stem.dropLast(suffix.length).trimEnd('_', '-', '.', ' ').lowercase()
                return CompanionMatch("$normDir/$base", LensRole.TELEPHOTO, isExplicitSuffix = true)
            }
        }
        for (suffix in MAIN_SUFFIXES) {
            if (lower.endsWith(suffix) && stem.length > suffix.length) {
                val base = stem.dropLast(suffix.length).trimEnd('_', '-', '.', ' ').lowercase()
                return CompanionMatch("$normDir/$base", LensRole.MAIN, isExplicitSuffix = true)
            }
        }
        return CompanionMatch("$normDir/$lower", LensRole.MAIN, isExplicitSuffix = false)
    }

    fun isLikelySpecialFilename(displayName: String): Boolean {
        val lower = displayName.lowercase()
        return lower.startsWith("vid_sp_") ||
            lower.contains("special_video") ||
            lower.contains("spatial_video") ||
            lower.contains("_multilens") ||
            lower.contains("_multi_lens")
    }
}

object SpatialVideoStore {
    private const val TAG = "SpatialVideoStore"
    private const val DIRECTORY_NAME = "spatial_video"
    private const val CACHE_DIRECTORY_NAME = "spatial_video_cache"
    private const val SUFFIX_WIDE = "_0_5x.mp4"
    private const val SUFFIX_TELE = "_4x.mp4"
    private const val SUFFIX_MAIN = "_main_1x.mp4"
    private const val FALLBACK_BUFFER_SIZE = 4 * 1024 * 1024
    private const val COPY_BUFFER_SIZE = 1024 * 1024
    private const val MIN_PLAYABLE_DURATION_US = 100_000L
    const val LENS_MAP_MIME = "application/x-photon-lens-map"
    const val LENS_MAP_MAGIC = "PHOTON_SPECIAL_VIDEO_V1"

    data class CompanionFiles(
        val ultraWide: File?,
        val telephoto: File?,
    )

    data class LensTrackMap(
        val main: Int,
        val ultraWide: Int,
        val telephoto: Int,
    )

    data class SpecialVideoTrackSummary(
        val label: String,
        val zoomRatio: Float,
        val width: Int,
        val height: Int,
        val durationMs: Long,
        val mimeType: String,
        val fps: Int,
    )

    private data class TrackCopySource(
        val extractor: MediaExtractor,
        val sourceTrack: Int,
        val outputTrack: Int,
        val buffer: ByteBuffer,
    )

    private fun safeVideoKey(primaryVideoUri: Uri): String {
        val rawKey = primaryVideoUri.lastPathSegment
            ?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() }
            ?: ("video_" + primaryVideoUri.toString().hashCode())
        return rawKey
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(120)
            .ifBlank { "video" }
    }

    private fun cacheFile(context: Context, primaryVideoUri: Uri, suffix: String): File {
        val dir = File(context.cacheDir, CACHE_DIRECTORY_NAME)
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
            throw IllegalStateException("Unable to create Special Video cache dir: ${dir.absolutePath}")
        }
        return File(dir, safeVideoKey(primaryVideoUri) + suffix)
    }

    private fun legacyFile(context: Context, primaryVideoUri: Uri, suffix: String): File =
        File(File(context.filesDir, DIRECTORY_NAME), safeVideoKey(primaryVideoUri) + suffix)

    fun ultraWideFile(context: Context, primaryVideoUri: Uri): File =
        cacheFile(context, primaryVideoUri, SUFFIX_WIDE)

    fun telephotoFile(context: Context, primaryVideoUri: Uri): File =
        cacheFile(context, primaryVideoUri, SUFFIX_TELE)

    fun mainPlaybackFile(context: Context, primaryVideoUri: Uri): File =
        cacheFile(context, primaryVideoUri, SUFFIX_MAIN)

    /** Fast check used by the Gallery grid to display the multi-lens badge. */
    fun hasSpecialVideoTracks(context: Context, videoUri: Uri): Boolean {
        val extractor = MediaExtractor()
        return try {
            setExtractorDataSource(context, extractor, videoUri)
            resolveLensTrackMap(extractor) != null
        } catch (_: Exception) {
            // Check legacy companion cache fallback
            isUsableVideoFile(ultraWideFile(context, videoUri)) ||
                isUsableVideoFile(legacyFile(context, videoUri, SUFFIX_WIDE))
        } finally {
            runCatching { extractor.release() }
        }
    }

    /** Returns detailed per-track info for the Gallery Info bottom sheet. */
    fun inspectSpecialVideoTracks(context: Context, videoUri: Uri): List<SpecialVideoTrackSummary> {
        val extractor = MediaExtractor()
        return try {
            setExtractorDataSource(context, extractor, videoUri)
            val map = resolveLensTrackMap(extractor) ?: return emptyList()
            buildList {
                readTrackSummary(extractor, map.main, "1× Main", 1f)?.let(::add)
                if (map.ultraWide >= 0) {
                    readTrackSummary(extractor, map.ultraWide, "0.5× Ultra-Wide", 0.5f)?.let(::add)
                }
                if (map.telephoto >= 0) {
                    readTrackSummary(extractor, map.telephoto, "3.5× Telephoto", 3.5f)?.let(::add)
                }
            }
        } catch (_: Exception) {
            emptyList()
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun readTrackSummary(
        extractor: MediaExtractor,
        trackIndex: Int,
        label: String,
        zoomRatio: Float,
    ): SpecialVideoTrackSummary? {
        if (trackIndex < 0 || trackIndex >= extractor.trackCount) return null
        val format = extractor.getTrackFormat(trackIndex)
        val mime = format.getString(MediaFormat.KEY_MIME) ?: return null
        if (!mime.startsWith("video/")) return null
        val width = format.optInt(MediaFormat.KEY_WIDTH, 0)
        val height = format.optInt(MediaFormat.KEY_HEIGHT, 0)
        val durationMs = format.optLong(MediaFormat.KEY_DURATION, 0L) / 1_000L
        val fps = format.optInt(MediaFormat.KEY_FRAME_RATE, 30)
        return SpecialVideoTrackSummary(
            label = label,
            zoomRatio = zoomRatio,
            width = width,
            height = height,
            durationMs = durationMs,
            mimeType = mime,
            fps = fps,
        )
    }

    /**
     * Restores the exact single-track 1× main stream from a multi-track Special Video MP4.
     * Ordinary single-track videos return null and play from their original URI.
     */
    fun restoreMainPlaybackFile(context: Context, primaryVideoUri: Uri): File? {
        val dest = mainPlaybackFile(context, primaryVideoUri)
        if (isUsableVideoFile(dest)) return dest
        if (dest.exists()) dest.delete()

        val source = MediaExtractor()
        return try {
            setExtractorDataSource(context, source, primaryVideoUri)
            val map = resolveLensTrackMap(source) ?: return null
            if (!isVideoTrack(source, map.main)) return null
            val audioTrack = firstTrack(source, "audio/")
            val ok = extractVideoTrackWithAudio(
                context = context,
                primaryVideoUri = primaryVideoUri,
                videoTrackIndex = map.main,
                audioTrackIndex = audioTrack,
                destination = dest,
            )
            dest.takeIf { ok && isUsableVideoFile(it) }
        } catch (error: Exception) {
            Log.w(TAG, "Unable to restore 1x track: ${error.message}")
            null
        } finally {
            runCatching { source.release() }
        }
    }

    /** Extracts 0.5× and optional 3.5× tracks into temporary cache files for multi-player sync. */
    fun restoreCompanionFiles(context: Context, primaryVideoUri: Uri): CompanionFiles {
        val wideDest = ultraWideFile(context, primaryVideoUri)
        val teleDest = telephotoFile(context, primaryVideoUri)

        if (!isUsableVideoFile(wideDest)) {
            val legacy = legacyFile(context, primaryVideoUri, SUFFIX_WIDE)
            if (isUsableVideoFile(legacy)) runCatching { legacy.copyTo(wideDest, overwrite = true) }
        }
        if (!isUsableVideoFile(teleDest)) {
            val legacy = legacyFile(context, primaryVideoUri, SUFFIX_TELE)
            if (isUsableVideoFile(legacy)) runCatching { legacy.copyTo(teleDest, overwrite = true) }
        }

        var wideReady = isUsableVideoFile(wideDest)
        var teleReady = isUsableVideoFile(teleDest)
        if (wideReady && teleReady) return CompanionFiles(wideDest, teleDest)

        val extractor = MediaExtractor()
        try {
            setExtractorDataSource(context, extractor, primaryVideoUri)
            val map = resolveLensTrackMap(extractor)
            if (map != null) {
                val audioTrack = firstTrack(extractor, "audio/")
                if (!wideReady && map.ultraWide >= 0 && isVideoTrack(extractor, map.ultraWide)) {
                    wideReady = (extractVideoTrackWithAudio(
                        context = context,
                        primaryVideoUri = primaryVideoUri,
                        videoTrackIndex = map.ultraWide,
                        audioTrackIndex = audioTrack,
                        destination = wideDest,
                    ) || (audioTrack != null && extractVideoTrackWithAudio(
                        context = context,
                        primaryVideoUri = primaryVideoUri,
                        videoTrackIndex = map.ultraWide,
                        audioTrackIndex = null,
                        destination = wideDest,
                    ))) && isUsableVideoFile(wideDest)
                }
                if (!teleReady && map.telephoto >= 0 && isVideoTrack(extractor, map.telephoto)) {
                    teleReady = (extractVideoTrackWithAudio(
                        context = context,
                        primaryVideoUri = primaryVideoUri,
                        videoTrackIndex = map.telephoto,
                        audioTrackIndex = audioTrack,
                        destination = teleDest,
                    ) || (audioTrack != null && extractVideoTrackWithAudio(
                        context = context,
                        primaryVideoUri = primaryVideoUri,
                        videoTrackIndex = map.telephoto,
                        audioTrackIndex = null,
                        destination = teleDest,
                    ))) && isUsableVideoFile(teleDest)
                }
            }
        } catch (error: Exception) {
            Log.w(TAG, "Unable to restore companion files: ${error.message}")
        } finally {
            runCatching { extractor.release() }
        }

        return CompanionFiles(
            ultraWide = wideDest.takeIf { wideReady },
            telephoto = teleDest.takeIf { teleReady },
        )
    }

    /**
     * Muxes local 1× main, 0.5× ultra-wide, optional 3.5× telephoto, and audio into a single
     * self-contained MP4 file BEFORE publishing to MediaStore (avoids Android 10–15 IS_PENDING/"rwt"
     * corruption). Retries cleanly without the custom metadata track if an OEM MediaMuxer rejects it.
     */
    fun muxSpecialVideoToFile(
        primaryFile: File,
        ultraWideFile: File? = null,
        telephotoFile: File? = null,
        outputFile: File,
        maxEndPtsUs: Long? = null,
    ): Boolean {
        val withMeta = muxSpecialVideoToFileInternal(
            primaryFile = primaryFile,
            ultraWideFile = ultraWideFile,
            telephotoFile = telephotoFile,
            outputFile = outputFile,
            maxEndPtsUs = maxEndPtsUs,
            includeLensMapTrack = true,
        )
        if (withMeta) return true
        Log.w(TAG, "Retrying Special Video mux without custom lens-map track for OEM compatibility")
        return muxSpecialVideoToFileInternal(
            primaryFile = primaryFile,
            ultraWideFile = ultraWideFile,
            telephotoFile = telephotoFile,
            outputFile = outputFile,
            maxEndPtsUs = maxEndPtsUs,
            includeLensMapTrack = false,
        )
    }

    private fun muxSpecialVideoToFileInternal(
        primaryFile: File,
        ultraWideFile: File?,
        telephotoFile: File?,
        outputFile: File,
        maxEndPtsUs: Long?,
        includeLensMapTrack: Boolean,
    ): Boolean {
        val wideFileUsable = ultraWideFile?.takeIf { isUsableVideoFile(it) }
        val teleFileUsable = telephotoFile?.takeIf { isUsableVideoFile(it) }
        if (!isUsableVideoFile(primaryFile)) return false
        if (wideFileUsable == null && teleFileUsable == null) return false

        val primaryExtractor = MediaExtractor()
        var wideExtractor: MediaExtractor? = null
        var teleExtractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        return try {
            primaryExtractor.setDataSource(primaryFile.absolutePath)
            val mainVideoTrack = firstTrack(primaryExtractor, "video/") ?: return false
            val audioTrack = firstTrack(primaryExtractor, "audio/")

            val wideVideoTrack = if (wideFileUsable != null) {
                wideExtractor = MediaExtractor().apply { setDataSource(wideFileUsable.absolutePath) }
                firstTrack(wideExtractor, "video/")
            } else null
            val teleVideoTrack = if (teleFileUsable != null) {
                teleExtractor = MediaExtractor().apply { setDataSource(teleFileUsable.absolutePath) }
                firstTrack(teleExtractor, "video/")
            } else null

            if (wideVideoTrack == null && teleVideoTrack == null) return false

            val mainFormat = primaryExtractor.getTrackFormat(mainVideoTrack)
            // Read rotation once (prefer track MediaFormat KEY_ROTATION, fallback to retriever).
            val rotationDeg = readTrackOrFileRotationDegrees(mainFormat, primaryFile)
            outputFile.parentFile?.mkdirs()
            if (outputFile.exists()) outputFile.delete()
            val muxerInstance = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = muxerInstance
            // Set rotation metadata ONCE on the container (normalized to 0/90/180/270).
            muxerInstance.setOrientationHint(rotationDeg)

            val mainOut = muxerInstance.addTrack(stripRotationKeyForMuxer(mainFormat))
            val wideOut = if (wideVideoTrack != null && wideExtractor != null) {
                muxerInstance.addTrack(stripRotationKeyForMuxer(wideExtractor.getTrackFormat(wideVideoTrack)))
            } else -1
            val teleOut = if (teleVideoTrack != null && teleExtractor != null) {
                muxerInstance.addTrack(stripRotationKeyForMuxer(teleExtractor.getTrackFormat(teleVideoTrack)))
            } else -1
            val audioOut = if (audioTrack != null) {
                muxerInstance.addTrack(primaryExtractor.getTrackFormat(audioTrack))
            } else -1

            val metadataOut = if (includeLensMapTrack) {
                val metadataFormat = MediaFormat().apply {
                    setString(MediaFormat.KEY_MIME, LENS_MAP_MIME)
                }
                runCatching { muxerInstance.addTrack(metadataFormat) }.getOrDefault(-1)
            } else -1

            muxerInstance.start()
            muxerStarted = true

            val sources = mutableListOf(
                TrackCopySource(
                    primaryExtractor, mainVideoTrack, mainOut,
                    ByteBuffer.allocateDirect(maxBufferSize(mainFormat)),
                ),
            )
            if (wideVideoTrack != null && wideExtractor != null && wideOut >= 0) {
                sources += TrackCopySource(
                    wideExtractor, wideVideoTrack, wideOut,
                    ByteBuffer.allocateDirect(maxBufferSize(wideExtractor.getTrackFormat(wideVideoTrack))),
                )
            }
            if (teleVideoTrack != null && teleExtractor != null && teleOut >= 0) {
                sources += TrackCopySource(
                    teleExtractor, teleVideoTrack, teleOut,
                    ByteBuffer.allocateDirect(maxBufferSize(teleExtractor.getTrackFormat(teleVideoTrack))),
                )
            }
            var audioExtractor: MediaExtractor? = null
            if (audioTrack != null && audioOut >= 0) {
                audioExtractor = MediaExtractor().apply { setDataSource(primaryFile.absolutePath) }
                sources += TrackCopySource(
                    audioExtractor, audioTrack, audioOut,
                    ByteBuffer.allocateDirect(maxBufferSize(audioExtractor.getTrackFormat(audioTrack))),
                )
            }
            try {
                copyTracksInTimestampOrder(muxerInstance, sources, maxEndPtsUs, rebaseToZero = true)
            } finally {
                runCatching { audioExtractor?.release() }
            }

            if (metadataOut >= 0) {
                val mapText = buildString {
                    append("magic=").append(LENS_MAP_MAGIC).append('\n')
                    append("main=").append(mainOut).append('\n')
                    append("ultraWide=").append(wideOut).append('\n')
                    append("telephoto=").append(teleOut).append('\n')
                    append("rotation=").append(rotationDeg).append('\n')
                }
                val bytes = mapText.toByteArray(Charsets.UTF_8)
                val metaBuf = ByteBuffer.allocateDirect(bytes.size).apply {
                    put(bytes)
                    position(0)
                }
                val metaInfo = MediaCodec.BufferInfo().apply { set(0, bytes.size, 0L, 0) }
                runCatching { muxerInstance.writeSampleData(metadataOut, metaBuf, metaInfo) }
            }

            muxerInstance.stop()
            muxerStarted = false
            muxerInstance.release()
            muxer = null

            val expectedVideoCount = 1 + (if (wideOut >= 0) 1 else 0) + (if (teleOut >= 0) 1 else 0)
            val valid = validateMuxedOutput(outputFile, expectedVideoCount)
            if (!valid) {
                Log.e(TAG, "Muxed Special Video failed validation (expected $expectedVideoCount video tracks, includeMeta=$includeLensMapTrack)")
                if (outputFile.exists()) outputFile.delete()
            }
            valid
        } catch (error: Exception) {
            Log.e(TAG, "muxSpecialVideoToFileInternal failed (includeMeta=$includeLensMapTrack): ${error.message}", error)
            if (outputFile.exists()) outputFile.delete()
            false
        } finally {
            if (muxer != null) {
                runCatching { if (muxerStarted) muxer.stop() }
                runCatching { muxer.release() }
            }
            runCatching { primaryExtractor.release() }
            runCatching { wideExtractor?.release() }
            runCatching { teleExtractor?.release() }
        }
    }

    /**
     * Legacy helper that copies an existing MediaStore primary video to cache, muxes with
     * companion tracks, and writes back cleanly.
     */
    fun muxSpecialVideoIntoPrimary(
        context: Context,
        primaryVideoUri: Uri,
        ultraWideFile: File,
        telephotoFile: File? = null,
        maxEndPtsUs: Long? = null,
    ): Boolean {
        val primaryCopy = File.createTempFile("special_src_", ".mp4", context.cacheDir)
        val tempFile = File.createTempFile("special_mux_", ".mp4", context.cacheDir)
        return try {
            context.contentResolver.openInputStream(primaryVideoUri)?.use { input ->
                primaryCopy.outputStream().use { out -> input.copyTo(out, COPY_BUFFER_SIZE) }
            } ?: return false
            val muxed = muxSpecialVideoToFile(
                primaryFile = primaryCopy,
                ultraWideFile = ultraWideFile,
                telephotoFile = telephotoFile,
                outputFile = tempFile,
                maxEndPtsUs = maxEndPtsUs,
            )
            if (!muxed) return false
            val replaced = replaceMediaStoreContent(context, primaryVideoUri, tempFile)
            if (replaced) clearCacheForUri(context, primaryVideoUri)
            replaced
        } catch (error: Exception) {
            Log.e(TAG, "muxSpecialVideoIntoPrimary failed: ${error.message}", error)
            false
        } finally {
            if (primaryCopy.exists()) primaryCopy.delete()
            if (tempFile.exists()) tempFile.delete()
        }
    }

    fun clearCacheForUri(context: Context, primaryVideoUri: Uri) {
        runCatching { mainPlaybackFile(context, primaryVideoUri).delete() }
        runCatching { ultraWideFile(context, primaryVideoUri).delete() }
        runCatching { telephotoFile(context, primaryVideoUri).delete() }
    }

    private fun extractVideoTrackWithAudio(
        context: Context,
        primaryVideoUri: Uri,
        videoTrackIndex: Int,
        audioTrackIndex: Int?,
        destination: File,
    ): Boolean {
        val tempFile = File.createTempFile("spatial_extract_", ".mp4", context.cacheDir)
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        return try {
            setExtractorDataSource(context, extractor, primaryVideoUri)
            val vFormat = extractor.getTrackFormat(videoTrackIndex)
            val rotationDeg = if (vFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                SpecialVideoMath.normalizeQuarterTurn(vFormat.optInt(MediaFormat.KEY_ROTATION, 0))
            } else {
                SpecialVideoMath.normalizeQuarterTurn(readRotationDegrees(context, primaryVideoUri))
            }
            val m = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            m.setOrientationHint(rotationDeg)

            val vOut = m.addTrack(stripRotationKeyForMuxer(vFormat))
            val aOut = if (audioTrackIndex != null && audioTrackIndex >= 0) {
                m.addTrack(extractor.getTrackFormat(audioTrackIndex))
            } else -1
            m.start()
            muxerStarted = true

            val sources = mutableListOf(
                TrackCopySource(extractor, videoTrackIndex, vOut, ByteBuffer.allocateDirect(maxBufferSize(vFormat)))
            )
            // Use a second extractor for audio so track pointers never fight each other.
            var audioExtractor: MediaExtractor? = null
            if (audioTrackIndex != null && aOut >= 0) {
                audioExtractor = MediaExtractor().also { setExtractorDataSource(context, it, primaryVideoUri) }
                val aFormat = audioExtractor.getTrackFormat(audioTrackIndex)
                sources += TrackCopySource(audioExtractor, audioTrackIndex, aOut, ByteBuffer.allocateDirect(maxBufferSize(aFormat)))
            }
            try {
                copyTracksInTimestampOrder(m, sources, maxEndPtsUs = null, rebaseToZero = true)
            } finally {
                runCatching { audioExtractor?.release() }
            }

            m.stop()
            muxerStarted = false
            m.release()
            muxer = null

            if (!isUsableVideoFile(tempFile)) return false
            val staging = File(destination.parentFile, "${destination.name}.tmp")
            if (staging.exists()) staging.delete()
            tempFile.copyTo(staging, overwrite = true)
            if (destination.exists()) destination.delete()
            if (!staging.renameTo(destination)) {
                staging.copyTo(destination, overwrite = true)
                staging.delete()
            }
            isUsableVideoFile(destination)
        } catch (error: Exception) {
            Log.w(TAG, "extractVideoTrackWithAudio failed: ${error.message}")
            false
        } finally {
            if (muxer != null) {
                runCatching { if (muxerStarted) muxer.stop() }
                runCatching { muxer.release() }
            }
            runCatching { extractor.release() }
            if (tempFile.exists()) tempFile.delete()
        }
    }

    private fun replaceMediaStoreContent(context: Context, uri: Uri, newFile: File): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val clearPending = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 1)
                }
                runCatching { context.contentResolver.update(uri, clearPending, null, null) }
            }
            context.contentResolver.openOutputStream(uri, "rwt")?.use { out ->
                newFile.inputStream().use { input ->
                    val buf = ByteArray(COPY_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buf)
                        if (read <= 0) break
                        out.write(buf, 0, read)
                    }
                    out.flush()
                }
            } ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val done = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                    put(MediaStore.MediaColumns.SIZE, newFile.length())
                }
                runCatching { context.contentResolver.update(uri, done, null, null) }
            }
            true
        } catch (error: Exception) {
            Log.e(TAG, "replaceMediaStoreContent failed: ${error.message}", error)
            // Make sure IS_PENDING is cleared even on failure so the user doesn't lose the 1x video.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                runCatching {
                    context.contentResolver.update(
                        uri,
                        ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                        null, null,
                    )
                }
            }
            false
        }
    }

    /** Creates a clean MediaStore video entry in DCIM/ProCamera. */
    fun createPrimaryVideoEntry(context: Context, prefix: String = "VID_SP"): Uri? {
        val name = "${prefix}_${System.currentTimeMillis()}.mp4"
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Video.Media.RELATIVE_PATH, "DCIM/ProCamera")
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
        }
        return runCatching {
            context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
        }.getOrNull()
    }

    fun markVideoReady(context: Context, uri: Uri) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                context.contentResolver.update(
                    uri,
                    ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) },
                    null, null,
                )
            }
        }
    }

    /** Copies a local recorded temp MP4 into a MediaStore URI, fsyncs, fills SIZE/DURATION, and clears IS_PENDING. */
    fun publishFileToMediaStore(context: Context, file: File, uri: Uri): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        return try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "rwt")
                ?: context.contentResolver.openFileDescriptor(uri, "w")
            if (pfd != null) {
                pfd.use { descriptor ->
                    FileOutputStream(descriptor.fileDescriptor).use { out ->
                        file.inputStream().use { input ->
                            input.copyTo(out, COPY_BUFFER_SIZE)
                        }
                        out.flush()
                        runCatching { out.fd.sync() }
                    }
                }
            } else {
                context.contentResolver.openOutputStream(uri, "w")?.use { out ->
                    file.inputStream().use { input ->
                        input.copyTo(out, COPY_BUFFER_SIZE)
                    }
                    out.flush()
                } ?: return false
            }
            val durationMs = readDurationMsFromFile(file)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                    put(MediaStore.MediaColumns.SIZE, file.length())
                    if (durationMs > 0L) {
                        put(MediaStore.Video.VideoColumns.DURATION, durationMs)
                    }
                }
                runCatching { context.contentResolver.update(uri, values, null, null) }
            }
            true
        } catch (error: Exception) {
            Log.e(TAG, "publishFileToMediaStore failed: ${error.message}", error)
            false
        }
    }

    private fun readDurationMsFromFile(file: File): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun readTrackOrFileRotationDegrees(format: MediaFormat, file: File): Int {
        val fromFormat = if (format.containsKey(MediaFormat.KEY_ROTATION)) {
            runCatching { format.getInteger(MediaFormat.KEY_ROTATION) }.getOrNull()
        } else null
        val raw = fromFormat ?: readRotationDegreesFromFile(file)
        return SpecialVideoMath.normalizeQuarterTurn(raw)
    }

    /**
     * Removes KEY_ROTATION before passing a source MediaFormat to MediaMuxer when we explicitly
     * apply `muxer.setOrientationHint(rotationDeg)` so OEM muxers never double-rotate tracks.
     */
    private fun stripRotationKeyForMuxer(source: MediaFormat): MediaFormat {
        if (!source.containsKey(MediaFormat.KEY_ROTATION)) return source
        val copy = MediaFormat()
        val mime = source.getString(MediaFormat.KEY_MIME) ?: return source
        copy.setString(MediaFormat.KEY_MIME, mime)
        if (source.containsKey(MediaFormat.KEY_WIDTH)) copy.setInteger(MediaFormat.KEY_WIDTH, source.getInteger(MediaFormat.KEY_WIDTH))
        if (source.containsKey(MediaFormat.KEY_HEIGHT)) copy.setInteger(MediaFormat.KEY_HEIGHT, source.getInteger(MediaFormat.KEY_HEIGHT))
        if (source.containsKey(MediaFormat.KEY_FRAME_RATE)) copy.setInteger(MediaFormat.KEY_FRAME_RATE, source.getInteger(MediaFormat.KEY_FRAME_RATE))
        if (source.containsKey(MediaFormat.KEY_BIT_RATE)) copy.setInteger(MediaFormat.KEY_BIT_RATE, source.getInteger(MediaFormat.KEY_BIT_RATE))
        if (source.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) copy.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, source.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
        if (source.containsKey(MediaFormat.KEY_COLOR_STANDARD)) copy.setInteger(MediaFormat.KEY_COLOR_STANDARD, source.getInteger(MediaFormat.KEY_COLOR_STANDARD))
        if (source.containsKey(MediaFormat.KEY_COLOR_RANGE)) copy.setInteger(MediaFormat.KEY_COLOR_RANGE, source.getInteger(MediaFormat.KEY_COLOR_RANGE))
        if (source.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) copy.setInteger(MediaFormat.KEY_COLOR_TRANSFER, source.getInteger(MediaFormat.KEY_COLOR_TRANSFER))
        if (source.containsKey(MediaFormat.KEY_DURATION)) copy.setLong(MediaFormat.KEY_DURATION, source.getLong(MediaFormat.KEY_DURATION))
        if (source.containsKey("csd-0")) source.getByteBuffer("csd-0")?.let { copy.setByteBuffer("csd-0", it.duplicate()) }
        if (source.containsKey("csd-1")) source.getByteBuffer("csd-1")?.let { copy.setByteBuffer("csd-1", it.duplicate()) }
        if (source.containsKey("csd-2")) source.getByteBuffer("csd-2")?.let { copy.setByteBuffer("csd-2", it.duplicate()) }
        if (source.containsKey("profile")) runCatching { copy.setInteger("profile", source.getInteger("profile")) }
        if (source.containsKey("level")) runCatching { copy.setInteger("level", source.getInteger("level")) }
        return copy
    }

    private fun readRotationDegreesFromFile(file: File): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (_: Exception) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** Saves a standalone companion copy to filesDir as fallback if multi-track mux fails. */
    fun saveFallbackCompanion(context: Context, primaryVideoUri: Uri, file: File, isTelephoto: Boolean): Boolean {
        return runCatching {
            val dest = legacyFile(context, primaryVideoUri, if (isTelephoto) SUFFIX_TELE else SUFFIX_WIDE)
            dest.parentFile?.mkdirs()
            file.copyTo(dest, overwrite = true)
            // Also populate cache directly for instant playback
            val cache = if (isTelephoto) telephotoFile(context, primaryVideoUri) else ultraWideFile(context, primaryVideoUri)
            file.copyTo(cache, overwrite = true)
            true
        }.getOrDefault(false)
    }

    fun validateMuxedOutput(file: File, expectedVideoCount: Int): Boolean {
        if (!file.isFile || file.length() <= 1024L) return false
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val videoTracks = (0 until extractor.trackCount).filter { isVideoTrack(extractor, it) }
            videoTracks.size >= expectedVideoCount &&
                videoTracks.all { probeVideoTrack(extractor, it) != null }
        } catch (_: Exception) {
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    internal fun resolveLensTrackMap(extractor: MediaExtractor): LensTrackMap? {
        val stored = readLensTrackMap(extractor)
        if (stored != null &&
            isVideoTrack(extractor, stored.main) &&
            (stored.ultraWide < 0 || isVideoTrack(extractor, stored.ultraWide)) &&
            (stored.telephoto < 0 || isVideoTrack(extractor, stored.telephoto)) &&
            (stored.ultraWide >= 0 || stored.telephoto >= 0)
        ) {
            return stored
        }
        val videoTracks = (0 until extractor.trackCount).filter { isVideoTrack(extractor, it) }
        if (videoTracks.size < 2) return null
        return LensTrackMap(
            main = videoTracks[0],
            ultraWide = videoTracks[1],
            telephoto = videoTracks.getOrNull(2) ?: -1,
        )
    }

    private fun readLensTrackMap(extractor: MediaExtractor): LensTrackMap? {
        val metaTrack = (0 until extractor.trackCount).firstOrNull { index ->
            extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) == LENS_MAP_MIME
        } ?: return null
        return try {
            extractor.selectTrack(metaTrack)
            val sampleSize = extractor.sampleSize
            if (sampleSize <= 0L || sampleSize > 64L * 1024L) return null
            val buffer = ByteBuffer.allocateDirect(sampleSize.toInt())
            val read = extractor.readSampleData(buffer, 0)
            if (read <= 0) return null
            val bytes = ByteArray(read)
            buffer.position(0)
            buffer.get(bytes)
            parseLensTrackMapText(String(bytes, Charsets.UTF_8))
        } catch (_: Exception) {
            null
        } finally {
            runCatching { extractor.unselectTrack(metaTrack) }
        }
    }

    internal fun parseLensTrackMapText(text: String): LensTrackMap? {
        val values = text.lineSequence().mapNotNull { line ->
            val sep = line.indexOf('=')
            if (sep <= 0) null
            else line.substring(0, sep).trim() to line.substring(sep + 1).trim()
        }.toMap()
        if (values["magic"] != LENS_MAP_MAGIC) return null
        return LensTrackMap(
            main = values["main"]?.toIntOrNull() ?: return null,
            ultraWide = values["ultraWide"]?.toIntOrNull() ?: return null,
            telephoto = values["telephoto"]?.toIntOrNull() ?: -1,
        )
    }

    private fun copyTracksInTimestampOrder(
        muxer: MediaMuxer,
        sources: List<TrackCopySource>,
        maxEndPtsUs: Long?,
        rebaseToZero: Boolean = false,
    ) {
        sources.forEach { it.extractor.selectTrack(it.sourceTrack) }
        val bufferInfo = MediaCodec.BufferInfo()
        val finished = BooleanArray(sources.size)
        val lastWrittenPts = LongArray(sources.size) { -1L }
        var globalOriginUs: Long? = null
        while (true) {
            var bestIndex = -1
            var bestPts = Long.MAX_VALUE
            for (i in sources.indices) {
                if (finished[i]) continue
                val ex = sources[i].extractor
                if (ex.sampleTrackIndex != sources[i].sourceTrack) {
                    finished[i] = true
                    continue
                }
                val pts = ex.sampleTime
                if (pts < 0L || (maxEndPtsUs != null && pts > maxEndPtsUs)) {
                    finished[i] = true
                    continue
                }
                if (pts < bestPts) {
                    bestPts = pts
                    bestIndex = i
                }
            }
            if (bestIndex < 0) break
            if (globalOriginUs == null) {
                globalOriginUs = bestPts
            }
            val src = sources[bestIndex]
            src.buffer.clear()
            val size = src.extractor.readSampleData(src.buffer, 0)
            if (size > 0) {
                val basePts = if (rebaseToZero) (bestPts - (globalOriginUs ?: 0L)).coerceAtLeast(0L)
                else bestPts.coerceAtLeast(0L)
                val safePts = if (basePts <= lastWrittenPts[bestIndex]) lastWrittenPts[bestIndex] + 1L else basePts
                lastWrittenPts[bestIndex] = safePts
                bufferInfo.set(0, size, safePts, src.extractor.sampleFlags)
                muxer.writeSampleData(src.outputTrack, src.buffer, bufferInfo)
            }
            if (!src.extractor.advance()) {
                finished[bestIndex] = true
            }
        }
    }

    private fun setExtractorDataSource(context: Context, extractor: MediaExtractor, uri: Uri) {
        if (uri.scheme == "file") {
            extractor.setDataSource(uri.path ?: throw IllegalArgumentException("Empty file path"))
        } else {
            val pfd: ParcelFileDescriptor = context.contentResolver.openFileDescriptor(uri, "r")
                ?: throw IllegalStateException("Cannot open descriptor for $uri")
            pfd.use { extractor.setDataSource(it.fileDescriptor) }
        }
    }

    private fun readRotationDegrees(context: Context, uri: Uri): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, uri)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        } catch (_: Exception) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun firstTrack(extractor: MediaExtractor, mimePrefix: String): Int? =
        (0 until extractor.trackCount).firstOrNull { idx ->
            extractor.getTrackFormat(idx).getString(MediaFormat.KEY_MIME)?.startsWith(mimePrefix) == true
        }

    private fun isVideoTrack(extractor: MediaExtractor, index: Int): Boolean =
        index in 0 until extractor.trackCount &&
            extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true

    private data class VideoTrackProbe(
        val sampleCount: Int,
        val hasSyncFrame: Boolean,
        val firstPtsUs: Long,
        val lastPtsUs: Long,
    )

    /**
     * Strictly verifies a video track matches Camera Pro's playability bar: valid dimensions,
     * >= 2 non-empty samples, >= 100ms timeline span, and at least one keyframe (SYNC sample).
     */
    private fun probeVideoTrack(extractor: MediaExtractor, trackIndex: Int): VideoTrackProbe? {
        if (!isVideoTrack(extractor, trackIndex)) return null
        val fmt = extractor.getTrackFormat(trackIndex)
        val w = fmt.optInt(MediaFormat.KEY_WIDTH, 0)
        val h = fmt.optInt(MediaFormat.KEY_HEIGHT, 0)
        if (w <= 0 || h <= 0) return null
        var selected = false
        return try {
            extractor.selectTrack(trackIndex)
            selected = true
            var count = 0
            var hasSync = false
            var firstPts = Long.MAX_VALUE
            var lastPts = Long.MIN_VALUE
            while (extractor.sampleTime >= 0L) {
                val pts = extractor.sampleTime
                val size = extractor.sampleSize
                if (size > 0L && pts >= 0L) {
                    count++
                    if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        hasSync = true
                    }
                    firstPts = minOf(firstPts, pts)
                    lastPts = maxOf(lastPts, pts)
                }
                if (!extractor.advance()) break
            }
            if (count < 2 || !hasSync || firstPts == Long.MAX_VALUE || lastPts == Long.MIN_VALUE ||
                (lastPts - firstPts) < MIN_PLAYABLE_DURATION_US
            ) {
                null
            } else {
                VideoTrackProbe(count, hasSync, firstPts, lastPts)
            }
        } catch (_: Exception) {
            null
        } finally {
            if (selected) runCatching { extractor.unselectTrack(trackIndex) }
        }
    }

    fun isUsableVideoFile(file: File): Boolean {
        if (!file.isFile || file.length() <= 1024L) return false
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val vTrack = firstTrack(extractor, "video/") ?: return false
            probeVideoTrack(extractor, vTrack) != null
        } catch (_: Exception) {
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun maxBufferSize(format: MediaFormat): Int {
        val advertised = runCatching {
            if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else FALLBACK_BUFFER_SIZE
        }.getOrDefault(FALLBACK_BUFFER_SIZE)
        return advertised.coerceAtLeast(FALLBACK_BUFFER_SIZE)
    }

    private fun MediaFormat.optInt(key: String, defaultValue: Int): Int =
        if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(defaultValue) else defaultValue

    private fun MediaFormat.optLong(key: String, defaultValue: Long): Long =
        if (containsKey(key)) runCatching { getLong(key) }.getOrDefault(defaultValue) else defaultValue
}
