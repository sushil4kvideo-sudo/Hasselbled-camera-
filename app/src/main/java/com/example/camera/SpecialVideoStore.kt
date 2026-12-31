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
 * The published 1x MP4 owns the 0.5x and optional telephoto video tracks. Hasselbled Gallery
 * extracts temporary cache clips from the in-file track map after app data is cleared.
 */
object SpecialVideoStore {
    private const val TAG = "SpatialVideoStore"
    private const val SPECIAL_TIMELINE_TAG = "SpecialVideoTimeline"
    private const val DIRECTORY_NAME = "spatial_video"
    private const val CACHE_DIRECTORY_NAME = "spatial_video_cache"
    private const val SUFFIX = "_0_5x.mp4"
    private const val TELEPHOTO_SUFFIX = "_4x.mp4"
    private const val MAIN_PLAYBACK_SUFFIX = "_main_1x.mp4"
    private const val SPECIAL_MEDIA_PREFIX = "VID_SPECIAL_"
    private const val FALLBACK_BUFFER_SIZE = 4 * 1024 * 1024
    private const val MEDIASTORE_REPLACE_BUFFER_SIZE = 1024 * 1024
    private const val MIN_PLAYABLE_VIDEO_DURATION_US = 100_000L
    private const val LENS_MAP_MIME = "application/x-hasselbled-lens-map"
    private const val LENS_MAP_MAGIC = "HASSELBLed_SPECIAL_VIDEO_V1"

    data class CompanionFiles(
        val ultraWide: File?,
        val telephoto: File?,
    )

    private data class LensTrackMap(
        val main: Int,
        val ultraWide: Int,
        val telephoto: Int,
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
            ?: "video_" + primaryVideoUri.toString().hashCode()
        return rawKey
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .take(120)
            .ifBlank { "video" }
    }

    private fun cacheCompanionFile(context: Context, primaryVideoUri: Uri, suffix: String): File {
        val directory = File(context.cacheDir, CACHE_DIRECTORY_NAME)
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IllegalStateException("Unable to create Special Video cache directory: " + directory.absolutePath)
        }
        return File(directory, safeVideoKey(primaryVideoUri) + suffix)
    }

    private fun legacyCompanionFile(context: Context, primaryVideoUri: Uri, suffix: String): File =
        File(File(context.filesDir, DIRECTORY_NAME), safeVideoKey(primaryVideoUri) + suffix)

    /** Temporary, regenerable extraction used by Photon Gallery's existing multi-preview UI. */
    fun ultraWideFile(context: Context, primaryVideoUri: Uri): File =
        cacheCompanionFile(context, primaryVideoUri, SUFFIX)

    /** Temporary, regenerable extraction used by Photon Gallery's existing multi-preview UI. */
    fun telephotoFile(context: Context, primaryVideoUri: Uri): File =
        cacheCompanionFile(context, primaryVideoUri, TELEPHOTO_SUFFIX)

    /** Single-track 1x source used by Photon Gallery to avoid ambiguous MP4 track selection. */
    private fun mainPlaybackFile(context: Context, primaryVideoUri: Uri): File =
        cacheCompanionFile(context, primaryVideoUri, MAIN_PLAYBACK_SUFFIX)

    /**
     * Restores the exact 1x stream recorded in the Special Video lens map.
     *
     * The published MP4 intentionally contains several video tracks. ExoPlayer's default
     * selector is free to choose a different supported track, so Photon Gallery plays this
     * bit-for-bit extracted main stream instead. Ordinary and legacy single-track videos return
     * null and continue to use their original URI.
     */
    fun restoreMainPlaybackFile(context: Context, primaryVideoUri: Uri): File? {
        val destination = mainPlaybackFile(context, primaryVideoUri)
        if (isUsableVideoFile(destination)) return destination
        if (destination.exists() && !destination.delete()) {
            Log.w(TAG, "Unable to clear invalid cached 1x playback file: " + destination.absolutePath)
            return null
        }

        val source = MediaExtractor()
        try {
            setExtractorDataSource(context, source, primaryVideoUri)
            val trackMap = resolveLensTrackMap(source) ?: return null
            if (!isVideoTrack(source, trackMap.main)) {
                Log.w(TAG, "Special Video lens map points to an invalid 1x track: " + trackMap.main)
                return null
            }
            val audioTrack = (0 until source.trackCount).firstOrNull { index ->
                source.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }
            val extracted = extractVideoTrackWithAudio(
                context = context,
                primaryVideoUri = primaryVideoUri,
                videoTrackIndex = trackMap.main,
                audioTrackIndex = audioTrack,
                destination = destination,
            )
            return destination.takeIf { extracted && isUsableVideoFile(it) }
        } catch (error: Exception) {
            Log.w(TAG, "Unable to restore the Special Video 1x playback track: " + error.message, error)
            return null
        } finally {
            runCatching { source.release() }
        }
    }

    /**
     * Rebuilds the gallery's temporary lens previews from the multi-video-track MP4.
     *
     * The canonical 0.5x/4x footage is stored inside the public primary MP4. These extracted
     * files are only playback caches, so clearing app data never destroys the alternate footage.
     */
    fun restoreCompanionFiles(context: Context, primaryVideoUri: Uri): CompanionFiles {
        val wideDestination = ultraWideFile(context, primaryVideoUri)
        val telephotoDestination = telephotoFile(context, primaryVideoUri)

        if (!isUsableVideoFile(wideDestination)) {
            val legacy = legacyCompanionFile(context, primaryVideoUri, SUFFIX)
            if (isUsableVideoFile(legacy)) {
                runCatching { legacy.copyTo(wideDestination, overwrite = true) }
            }
        }
        if (!isUsableVideoFile(telephotoDestination)) {
            val legacy = legacyCompanionFile(context, primaryVideoUri, TELEPHOTO_SUFFIX)
            if (isUsableFile(legacy)) {
                runCatching { legacy.copyTo(telephotoDestination, overwrite = true) }
            }
        }

        var wideReady = isUsableVideoFile(wideDestination)
        var telephotoReady = isUsableVideoFile(telephotoDestination)
        if (wideReady && telephotoReady) {
            return CompanionFiles(wideDestination, telephotoDestination)
        }

        val source = MediaExtractor()
        try {
            setExtractorDataSource(context, source, primaryVideoUri)
            val trackMap = resolveLensTrackMap(source)
            if (trackMap == null) {
                Log.w(TAG, "No Hasselbled multi-lens track map in " + primaryVideoUri)
                return CompanionFiles(wideDestination.takeIf { wideReady }, telephotoDestination.takeIf { telephotoReady })
            }
            val audioTrack = (0 until source.trackCount).firstOrNull { index ->
                source.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }
            if (!wideReady && isVideoTrack(source, trackMap.ultraWide)) {
                wideReady = extractVideoTrackWithAudio(
                    context = context,
                    primaryVideoUri = primaryVideoUri,
                    videoTrackIndex = trackMap.ultraWide,
                    audioTrackIndex = audioTrack,
                    destination = wideDestination,
                )
            }
            if (!telephotoReady && isVideoTrack(source, trackMap.telephoto)) {
                telephotoReady = extractVideoTrackWithAudio(
                    context = context,
                    primaryVideoUri = primaryVideoUri,
                    videoTrackIndex = trackMap.telephoto,
                    audioTrackIndex = audioTrack,
                    destination = telephotoDestination,
                )
            }
        } catch (error: Exception) {
            Log.w(TAG, "Unable to restore Special Video companion tracks: " + error.message, error)
        } finally {
            runCatching { source.release() }
        }

        return CompanionFiles(
            wideDestination.takeIf { wideReady && isUsableFile(wideDestination) },
            telephotoDestination.takeIf { telephotoReady && isUsableFile(telephotoDestination) },
        )
    }


    private fun hasSpecialMediaName(context: Context, uri: Uri): Boolean {
        val displayName = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        val name = displayName ?: uri.lastPathSegment?.substringAfterLast('/')
        return name?.startsWith(SPECIAL_MEDIA_PREFIX, ignoreCase = true) == true
    }

    private fun specialMediaDisplayName(context: Context, uri: Uri): String {
        val currentName = runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
        val currentStem = currentName
            ?.substringAfterLast('/')
            ?.let { it.substringBeforeLast('.', missingDelimiterValue = it) }
            ?.takeIf { it.isNotBlank() }
            ?: "VID_${System.currentTimeMillis()}"
        val markedStem = if (currentStem.startsWith(SPECIAL_MEDIA_PREFIX, ignoreCase = true)) {
            currentStem
        } else {
            SPECIAL_MEDIA_PREFIX + currentStem.removePrefix("VID_")
        }
        return "$markedStem.mp4"
    }

    /** Copies a saved companion MediaStore item into a private, regenerable mux input file. */
    fun copyCompanionUriToCache(context: Context, companionUri: Uri): File? {
        val destination = File(
            context.cacheDir,
            "special_video_companion_" + companionUri.toString().hashCode().toUInt().toString(16) + ".mp4"
        )
        return runCatching {
            context.contentResolver.openInputStream(companionUri)?.use { input ->
                destination.outputStream().buffered().use { output -> input.copyTo(output) }
            } ?: throw IllegalStateException("Unable to open companion video URI")
            destination.takeIf { isUsableVideoFile(it) }
                ?: throw IllegalStateException("Companion video file is empty")
        }.onFailure {
            runCatching { destination.delete() }
            Log.e(TAG, "Unable to cache companion video URI", it)
        }.getOrNull()
    }

    /** Reads only the app's lens-map metadata; ordinary single-track videos return false. */
    fun isSpecialVideo(context: Context, primaryVideoUri: Uri): Boolean {
        val extractor = MediaExtractor()
        return try {
            setExtractorDataSource(context, extractor, primaryVideoUri)
            // Prefer the in-container metadata map. Some Android extractors do not expose
            // application-defined MP4 tracks; for recordings created by this app, the stable
            // MediaStore filename marker allows deterministic track-order recovery in that case.
            val trackMap = readLensTrackMap(extractor)
            if (trackMap != null &&
                isVideoTrack(extractor, trackMap.main) &&
                isVideoTrack(extractor, trackMap.ultraWide) &&
                (trackMap.telephoto < 0 || isVideoTrack(extractor, trackMap.telephoto))
            ) return true
            // Multi-video-track MP4 is the authoritative signal. MediaStore DISPLAY_NAME
            // updates can be delayed or rejected by a provider, so playback must not depend on
            // the optional VID_SPECIAL_ filename marker.
            val videoTrackCount = (0 until extractor.trackCount).count { isVideoTrack(extractor, it) }
            videoTrackCount >= 2 && resolveLensTrackMap(extractor) != null
        } catch (error: Exception) {
            Log.w(TAG, "Unable to inspect Special Video metadata", error)
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * Repackages 1x + 0.5x + optional 4x streams into the published primary MP4.
     * Video track order is deliberate: main 1x is first/default for ordinary gallery players.
     * A small application-defined MP4 metadata track records the exact track indices for Photon.
     */
    fun muxSpecialVideoIntoPrimary(
        context: Context,
        primaryVideoUri: Uri,
        ultraWideFile: File,
        telephotoFile: File?,
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            Log.e(TAG, "Multi-video-track MP4 requires Android O or newer")
            return false
        }
        if (!isUsableVideoFile(ultraWideFile) ||
            (telephotoFile != null && !isUsableVideoFile(telephotoFile))
        ) {
            Log.e(TAG, "Special Video mux rejected an empty companion source")
            return false
        }

        val temporaryOutput = File(
            context.cacheDir,
            "special_video_" + safeVideoKey(primaryVideoUri) + ".muxing.mp4",
        )
        if (temporaryOutput.exists()) temporaryOutput.delete()

        val primaryExtractor = MediaExtractor()
        val wideExtractor = MediaExtractor()
        val telephotoExtractor = if (telephotoFile != null) MediaExtractor() else null
        val retriever = MediaMetadataRetriever()
        var muxer: MediaMuxer? = null
        var muxerStarted = false

        try {
            setExtractorDataSource(context, primaryExtractor, primaryVideoUri)
            wideExtractor.setDataSource(ultraWideFile.absolutePath)
            telephotoFile?.let { telephotoExtractor?.setDataSource(it.absolutePath) }

            val mainVideoSource = firstTrack(primaryExtractor, "video/")
                ?: throw IllegalStateException("Primary Special Video has no 1x video track")
            val wideVideoSource = firstTrack(wideExtractor, "video/")
                ?: throw IllegalStateException("0.5x Special Video companion has no video track")
            val telephotoVideoSource = telephotoExtractor?.let { firstTrack(it, "video/") }
            if (telephotoFile != null && telephotoVideoSource == null) {
                throw IllegalStateException("4x Special Video companion has no video track")
            }
            val primaryAudioSource = firstTrack(primaryExtractor, "audio/")

            val muxerInstance = MediaMuxer(
                temporaryOutput.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            )
            muxer = muxerInstance
            runCatching {
                retriever.setDataSource(context, primaryVideoUri)
                val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull()
                if (rotation != null && rotation in setOf(0, 90, 180, 270)) {
                    muxerInstance.setOrientationHint(rotation)
                }
            }

            // Add the 1x stream first so normal Android gallery playback opens the main view.
            val mainOutputTrack = muxerInstance.addTrack(primaryExtractor.getTrackFormat(mainVideoSource))
            val wideOutputTrack = muxerInstance.addTrack(wideExtractor.getTrackFormat(wideVideoSource))
            val telephotoOutputTrack = if (telephotoVideoSource != null && telephotoExtractor != null) {
                muxerInstance.addTrack(telephotoExtractor.getTrackFormat(telephotoVideoSource))
            } else {
                -1
            }
            val audioOutputTrack = if (primaryAudioSource != null) {
                muxerInstance.addTrack(primaryExtractor.getTrackFormat(primaryAudioSource))
            } else {
                -1
            }
            val metadataFormat = MediaFormat().apply {
                setString(MediaFormat.KEY_MIME, LENS_MAP_MIME)
            }
            val metadataOutputTrack = muxerInstance.addTrack(metadataFormat)

            muxerInstance.start()
            muxerStarted = true

            val sources = mutableListOf(
                TrackCopySource(
                    primaryExtractor,
                    mainVideoSource,
                    mainOutputTrack,
                    ByteBuffer.allocateDirect(maxBufferSize(primaryExtractor.getTrackFormat(mainVideoSource))),
                ),
                TrackCopySource(
                    wideExtractor,
                    wideVideoSource,
                    wideOutputTrack,
                    ByteBuffer.allocateDirect(maxBufferSize(wideExtractor.getTrackFormat(wideVideoSource))),
                ),
            )
            if (telephotoVideoSource != null && telephotoExtractor != null) {
                sources += TrackCopySource(
                    telephotoExtractor,
                    telephotoVideoSource,
                    telephotoOutputTrack,
                    ByteBuffer.allocateDirect(maxBufferSize(telephotoExtractor.getTrackFormat(telephotoVideoSource))),
                )
            }
            if (primaryAudioSource != null && audioOutputTrack >= 0) {
                val audioFormat = primaryExtractor.getTrackFormat(primaryAudioSource)
                sources += TrackCopySource(
                    primaryExtractor,
                    primaryAudioSource,
                    audioOutputTrack,
                    ByteBuffer.allocateDirect(maxBufferSize(audioFormat)),
                )
            }
            copyTracksInTimestampOrder(muxerInstance, sources)

            val mapText = buildString {
                append("magic=").append(LENS_MAP_MAGIC).append('\n')
                append("main=").append(mainOutputTrack).append('\n')
                append("ultraWide=").append(wideOutputTrack).append('\n')
                append("telephoto=").append(telephotoOutputTrack).append('\n')
            }
            val mapBytes = mapText.toByteArray(Charsets.UTF_8)
            val metadataBuffer = ByteBuffer.allocateDirect(mapBytes.size)
            metadataBuffer.put(mapBytes)
            metadataBuffer.position(0)
            val metadataInfo = MediaCodec.BufferInfo().apply {
                set(0, mapBytes.size, 0L, 0)
            }
            muxerInstance.writeSampleData(metadataOutputTrack, metadataBuffer, metadataInfo)

            muxerInstance.stop()
            muxerStarted = false
            muxerInstance.release()
            muxer = null

            val expectedVideoCount = if (telephotoFile != null) 3 else 2
            if (!validateMuxedOutput(temporaryOutput, expectedVideoCount)) {
                throw IllegalStateException("Muxed Special Video failed its multi-track validation")
            }

            // Keep the original 1x file untouched until all companion tracks have been muxed
            // and validated successfully.
            val descriptor = context.contentResolver.openFileDescriptor(primaryVideoUri, "rwt")
            if (descriptor != null) {
                descriptor.use { pfd ->
                    val output = FileOutputStream(pfd.fileDescriptor)
                    temporaryOutput.inputStream().use { input ->
                        input.copyTo(output, bufferSize = MEDIASTORE_REPLACE_BUFFER_SIZE)
                    }
                    output.flush()
                    runCatching { output.fd.sync() }
                }
            } else {
                context.contentResolver.openOutputStream(primaryVideoUri, "wt")?.use { output ->
                    temporaryOutput.inputStream().use { input ->
                        input.copyTo(output, bufferSize = MEDIASTORE_REPLACE_BUFFER_SIZE)
                    }
                    output.flush()
                } ?: throw IllegalStateException("Unable to replace primary Special Video MP4")
            }

            runCatching {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.SIZE, temporaryOutput.length())
                    put(MediaStore.MediaColumns.DATE_MODIFIED, System.currentTimeMillis() / 1000L)
                    specialMediaDisplayName(context, primaryVideoUri)?.let {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, it)
                    }
                }
                context.contentResolver.update(primaryVideoUri, values, null, null)
            }
            Log.i(
                TAG,
                "Special Video converted to one multi-track MP4: uri=" + primaryVideoUri +
                    ", videoTracks=" + expectedVideoCount +
                    ", audioTrack=" + (audioOutputTrack >= 0),
            )
            return true
        } catch (error: Exception) {
            Log.e(TAG, "Special Video multi-track mux failed; keeping the original 1x recording: " + error.message, error)
            return false
        } finally {
            if (muxer != null) {
                runCatching {
                    if (muxerStarted) muxer.stop()
                }
                runCatching { muxer.release() }
            }
            runCatching { primaryExtractor.release() }
            runCatching { wideExtractor.release() }
            runCatching { telephotoExtractor?.release() }
            runCatching { retriever.release() }
            if (temporaryOutput.exists()) temporaryOutput.delete()
        }
    }

    private fun extractVideoTrackWithAudio(
        context: Context,
        primaryVideoUri: Uri,
        videoTrackIndex: Int,
        audioTrackIndex: Int?,
        destination: File,
    ): Boolean {
        val temporaryOutput = File(destination.parentFile, destination.nameWithoutExtension + ".tmp.mp4")
        if (temporaryOutput.exists()) temporaryOutput.delete()
        val extractor = MediaExtractor()
        val retriever = MediaMetadataRetriever()
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        try {
            setExtractorDataSource(context, extractor, primaryVideoUri)
            if (!isVideoTrack(extractor, videoTrackIndex)) return false
            val videoFormat = extractor.getTrackFormat(videoTrackIndex)
            val usableAudioTrack = audioTrackIndex?.takeIf { index ->
                index in 0 until extractor.trackCount &&
                    extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            }
            val audioFormat = usableAudioTrack?.let(extractor::getTrackFormat)

            val muxerInstance = MediaMuxer(
                temporaryOutput.absolutePath,
                MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
            )
            muxer = muxerInstance
            runCatching {
                retriever.setDataSource(context, primaryVideoUri)
                val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull()
                if (rotation != null && rotation in setOf(0, 90, 180, 270)) {
                    muxerInstance.setOrientationHint(rotation)
                }
            }
            val outputVideoTrack = muxerInstance.addTrack(videoFormat)
            val outputAudioTrack = audioFormat?.let(muxerInstance::addTrack) ?: -1
            muxerInstance.start()
            muxerStarted = true
            extractor.selectTrack(videoTrackIndex)
            if (usableAudioTrack != null) extractor.selectTrack(usableAudioTrack)

            val videoBuffer = ByteBuffer.allocateDirect(maxBufferSize(videoFormat))
            val audioBuffer = audioFormat?.let { ByteBuffer.allocateDirect(maxBufferSize(it)) }
            val bufferInfo = MediaCodec.BufferInfo()

            // MediaMuxer expects a clean, non-negative output timeline. Use the earliest sample
            // across the selected video/audio tracks as the common origin so audio stays aligned
            // with the 1x video while no source timestamp leaks into the playback cache.
            val firstSampleTimeUs = extractor.sampleTime
            if (firstSampleTimeUs < 0L) {
                throw IllegalStateException("Special Video track selection produced no samples")
            }
            var copiedVideoSamples = 0
            var copiedAudioSamples = 0
            while (extractor.sampleTime >= 0L) {
                val sourceTrack = extractor.sampleTrackIndex
                val buffer = when {
                    sourceTrack == videoTrackIndex -> videoBuffer
                    sourceTrack == usableAudioTrack && audioBuffer != null -> audioBuffer
                    else -> null
                }
                val outputTrack = when {
                    sourceTrack == videoTrackIndex -> outputVideoTrack
                    sourceTrack == usableAudioTrack && outputAudioTrack >= 0 -> outputAudioTrack
                    else -> -1
                }
                if (buffer != null && outputTrack >= 0) {
                    buffer.clear()
                    val sampleTimeUs = extractor.sampleTime
                    val size = extractor.readSampleData(buffer, 0)
                    if (size > 0) {
                        val outputPtsUs = (sampleTimeUs - firstSampleTimeUs).coerceAtLeast(0L)
                        bufferInfo.set(0, size, outputPtsUs, extractor.sampleFlags)
                        muxerInstance.writeSampleData(outputTrack, buffer, bufferInfo)
                        if (sourceTrack == videoTrackIndex) copiedVideoSamples++ else copiedAudioSamples++
                    }
                }
                if (!extractor.advance()) break
            }
            muxerInstance.stop()
            muxerStarted = false
            muxerInstance.release()
            muxer = null
            if (!isUsableVideoFile(temporaryOutput)) {
                throw IllegalStateException(
                    "Extracted Special Video track has no playable video samples " +
                        "(copiedVideoSamples=$copiedVideoSamples, copiedAudioSamples=$copiedAudioSamples)"
                )
            }
            temporaryOutput.copyTo(destination, overwrite = true)
            if (!isUsableVideoFile(destination)) {
                destination.delete()
                throw IllegalStateException("Extracted Special Video destination failed playback validation")
            }
            Log.i(
                TAG,
                "Extracted Special Video track: sourceTrack=$videoTrackIndex, " +
                    "videoSamples=$copiedVideoSamples, audioSamples=$copiedAudioSamples, " +
                    "timelineOriginUs=$firstSampleTimeUs, output=${destination.name}",
            )
            return true
        } catch (error: Exception) {
            Log.w(TAG, "Unable to extract Special Video lens track " + videoTrackIndex + ": " + error.message, error)
            return false
        } finally {
            if (muxer != null) {
                runCatching {
                    if (muxerStarted) muxer.stop()
                }
                runCatching { muxer.release() }
            }
            runCatching { extractor.release() }
            runCatching { retriever.release() }
            if (temporaryOutput.exists()) temporaryOutput.delete()
        }
    }

    private fun validateMuxedOutput(file: File, expectedVideoCount: Int): Boolean {
        if (!isUsableFile(file)) return false
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val videoTracks = (0 until extractor.trackCount).filter { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            }
            // The temporary file was just produced by our muxer. Allow deterministic
            // track-order recovery when this Android extractor hides the app-defined map track.
            val map = resolveLensTrackMap(extractor)
            val allVideoTracksPlayable = videoTracks.isNotEmpty() &&
                videoTracks.all { probeVideoTrack(extractor, it) != null }
            allVideoTracksPlayable &&
                videoTracks.size == expectedVideoCount &&
                map != null &&
                videoTracks.contains(map.main) &&
                videoTracks.contains(map.ultraWide) &&
                (map.telephoto < 0 || videoTracks.contains(map.telephoto))
        } catch (error: Exception) {
            Log.w(TAG, "Unable to validate multi-track Special Video output", error)
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * The finalizer deliberately adds video tracks in this order: 1x, 0.5x, optional 3.5x.
     * Some Android extractors omit application-defined metadata tracks. In that case, recover
     * the deterministic video-track map rather than silently sending the multi-track container
     * straight to ExoPlayer, which may choose an unintended lens track.
     */
    private fun resolveLensTrackMap(extractor: MediaExtractor): LensTrackMap? {
        val stored = readLensTrackMap(extractor)
        if (stored != null &&
            isVideoTrack(extractor, stored.main) &&
            isVideoTrack(extractor, stored.ultraWide) &&
            (stored.telephoto < 0 || isVideoTrack(extractor, stored.telephoto))
        ) {
            return stored
        }

        val videoTracks = (0 until extractor.trackCount).filter { isVideoTrack(extractor, it) }
        if (videoTracks.size < 2) return null
        val fallback = LensTrackMap(
            main = videoTracks[0],
            ultraWide = videoTracks[1],
            telephoto = videoTracks.getOrNull(2) ?: -1,
        )
        Log.w(
            TAG,
            "Special Video metadata map unavailable; using deterministic video-track order: " +
                "main=${fallback.main}, ultraWide=${fallback.ultraWide}, telephoto=${fallback.telephoto}",
        )
        return fallback
    }

    private fun readLensTrackMap(extractor: MediaExtractor): LensTrackMap? {
        val metadataTrack = (0 until extractor.trackCount).firstOrNull { index ->
            extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME) == LENS_MAP_MIME
        } ?: return null
        return try {
            extractor.selectTrack(metadataTrack)
            val sampleSize = extractor.sampleSize
            if (sampleSize <= 0L || sampleSize > 64L * 1024L) return null
            val buffer = ByteBuffer.allocateDirect(sampleSize.toInt())
            val read = extractor.readSampleData(buffer, 0)
            if (read <= 0) return null
            val bytes = ByteArray(read)
            buffer.position(0)
            buffer.get(bytes)
            val values = String(bytes, Charsets.UTF_8).lineSequence().mapNotNull { line ->
                val separator = line.indexOf('=')
                if (separator <= 0) null
                else line.substring(0, separator).trim() to line.substring(separator + 1).trim()
            }.toMap()
            if (values["magic"] != LENS_MAP_MAGIC) return null
            LensTrackMap(
                main = values["main"]?.toIntOrNull() ?: return null,
                ultraWide = values["ultraWide"]?.toIntOrNull() ?: return null,
                telephoto = values["telephoto"]?.toIntOrNull() ?: -1,
            )
        } catch (error: Exception) {
            Log.w(TAG, "Unable to read Photon lens track metadata", error)
            null
        } finally {
            runCatching { extractor.unselectTrack(metadataTrack) }
        }
    }

    private fun copyTracksInTimestampOrder(
        muxer: MediaMuxer,
        sources: List<TrackCopySource>,
    ) {
        sources.forEach { it.extractor.selectTrack(it.sourceTrack) }
        val bufferInfo = MediaCodec.BufferInfo()
        while (true) {
            val next = sources
                .filter { it.extractor.sampleTime >= 0L && it.extractor.sampleTrackIndex == it.sourceTrack }
                .minByOrNull { it.extractor.sampleTime }
                ?: break
            val ptsUs = next.extractor.sampleTime
            next.buffer.clear()
            val size = next.extractor.readSampleData(next.buffer, 0)
            if (size > 0) {
                bufferInfo.set(0, size, ptsUs.coerceAtLeast(0L), next.extractor.sampleFlags)
                muxer.writeSampleData(next.outputTrack, next.buffer, bufferInfo)
            }
            if (!next.extractor.advance()) {
                // The extractor has reached EOS; its sampleTime will be -1 on the next pass.
            }
        }
    }

    private fun setExtractorDataSource(context: Context, extractor: MediaExtractor, uri: Uri) {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            extractor.setDataSource(uri.path ?: throw IllegalArgumentException("File URI has no path"))
        } else {
            extractor.setDataSource(context, uri, null)
        }
    }

    private fun firstTrack(extractor: MediaExtractor, mimePrefix: String): Int? =
        (0 until extractor.trackCount).firstOrNull { index ->
            extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith(mimePrefix) == true
        }

    private fun isVideoTrack(extractor: MediaExtractor, index: Int): Boolean =
        index >= 0 && index < extractor.trackCount &&
            extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true

    private fun isUsableFile(file: File): Boolean = file.isFile && file.length() > 0L

    private data class VideoTrackProbe(
        val sampleCount: Int,
        val firstPresentationTimeUs: Long,
        val lastPresentationTimeUs: Long,
    ) {
        val durationUs: Long
            get() = (lastPresentationTimeUs - firstPresentationTimeUs).coerceAtLeast(0L)
    }

    /**
     * A non-empty MP4 with a video track is not necessarily playable. Old/partial cache files
     * can contain an empty sample table or a zero-length timeline and leave ExoPlayer black at
     * 00:00. Probe actual samples before reusing or publishing an extracted clip.
     */
    private fun probeVideoTrack(extractor: MediaExtractor, trackIndex: Int): VideoTrackProbe? {
        if (!isVideoTrack(extractor, trackIndex)) return null
        val format = extractor.getTrackFormat(trackIndex)
        val width = runCatching { format.getInteger(MediaFormat.KEY_WIDTH) }.getOrDefault(0)
        val height = runCatching { format.getInteger(MediaFormat.KEY_HEIGHT) }.getOrDefault(0)
        if (width <= 0 || height <= 0) return null

        var selected = false
        try {
            extractor.selectTrack(trackIndex)
            selected = true
            // The previous track probe may have advanced this shared extractor to EOS.
            // Rewind after selecting each track so every video stream is validated from frame 0.
            extractor.seekTo(0L, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var sampleCount = 0
            var firstPtsUs = Long.MAX_VALUE
            var lastPtsUs = Long.MIN_VALUE
            while (extractor.sampleTime >= 0L) {
                val ptsUs = extractor.sampleTime
                val sampleSize = extractor.sampleSize
                if (sampleSize > 0L && ptsUs >= 0L) {
                    sampleCount++
                    firstPtsUs = minOf(firstPtsUs, ptsUs)
                    lastPtsUs = maxOf(lastPtsUs, ptsUs)
                }
                if (!extractor.advance()) break
            }

            if (sampleCount < 2 || firstPtsUs == Long.MAX_VALUE ||
                lastPtsUs == Long.MIN_VALUE || lastPtsUs - firstPtsUs < MIN_PLAYABLE_VIDEO_DURATION_US
            ) {
                return null
            }
            return VideoTrackProbe(sampleCount, firstPtsUs, lastPtsUs)
        } finally {
            if (selected) runCatching { extractor.unselectTrack(trackIndex) }
        }
    }

    private fun isUsableVideoFile(file: File): Boolean {
        if (!isUsableFile(file)) return false
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            val videoTrack = firstTrack(extractor, "video/") ?: return false
            val probe = probeVideoTrack(extractor, videoTrack) ?: return false
            Log.d(
                TAG,
                "Validated video file: name=${file.name}, bytes=${file.length()}, " +
                    "samples=${probe.sampleCount}, durationUs=${probe.durationUs}",
            )
            true
        } catch (error: Exception) {
            Log.w(TAG, "Video file failed playback validation: ${file.absolutePath}: ${error.message}")
            false
        } finally {
            runCatching { extractor.release() }
        }
    }

    /**
     * Copies the primary recording's AAC audio samples into the ultra-wide MP4 without
     * re-encoding either stream. Both recorders use the same elapsed-realtime timeline origin.
     * The source video remains playable even when the primary file has no audio track.
     */
    fun attachPrimaryAudioTrack(
        context: Context,
        primaryVideoUri: Uri,
        ultraWideFile: File,
        lensLabel: String = "0.5x",
    ): Boolean {
        if (!ultraWideFile.isFile || ultraWideFile.length() <= 0L) return false

        val tempFile = File(ultraWideFile.parentFile, ultraWideFile.nameWithoutExtension + ".muxing.mp4")
        if (tempFile.exists()) tempFile.delete()

        val wideExtractor = MediaExtractor()
        val primaryExtractor = MediaExtractor()
        val retriever = MediaMetadataRetriever()
        var muxer: MediaMuxer? = null
        var primaryVideoPfd: ParcelFileDescriptor? = null
        var muxerStarted = false

        try {
            wideExtractor.setDataSource(ultraWideFile.absolutePath)
            primaryVideoPfd = context.contentResolver.openFileDescriptor(primaryVideoUri, "r")
                ?: throw IllegalStateException("Unable to open primary video URI: $primaryVideoUri")
            primaryExtractor.setDataSource(primaryVideoPfd!!.fileDescriptor)

            val wideVideoTrack = (0 until wideExtractor.trackCount).firstOrNull { index ->
                wideExtractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: throw IllegalStateException("Ultra-wide MP4 has no video track")
            val primaryAudioTrack = (0 until primaryExtractor.trackCount).firstOrNull { index ->
                primaryExtractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: return true

            val videoFormat = wideExtractor.getTrackFormat(wideVideoTrack)
            val audioFormat = primaryExtractor.getTrackFormat(primaryAudioTrack)
            muxer = MediaMuxer(tempFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            runCatching {
                retriever.setDataSource(ultraWideFile.absolutePath)
                val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull()
                if (rotation != null && rotation in setOf(0, 90, 180, 270)) {
                    muxer.setOrientationHint(rotation)
                }
            }

            val outputVideoTrack = muxer.addTrack(videoFormat)
            val outputAudioTrack = muxer.addTrack(audioFormat)
            muxer.start()
            muxerStarted = true
            wideExtractor.selectTrack(wideVideoTrack)
            primaryExtractor.selectTrack(primaryAudioTrack)

            val videoBuffer = ByteBuffer.allocateDirect(maxBufferSize(videoFormat))
            val audioBuffer = ByteBuffer.allocateDirect(maxBufferSize(audioFormat))
            val bufferInfo = MediaCodec.BufferInfo()
            var videoTimeUs = wideExtractor.sampleTime
            var audioTimeUs = primaryExtractor.sampleTime

            while (videoTimeUs >= 0L || audioTimeUs >= 0L) {
                if (videoTimeUs >= 0L && (audioTimeUs < 0L || videoTimeUs <= audioTimeUs)) {
                    writeNextSample(
                        extractor = wideExtractor,
                        outputTrack = outputVideoTrack,
                        buffer = videoBuffer,
                        bufferInfo = bufferInfo,
                        muxer = muxer
                    )
                    videoTimeUs = wideExtractor.sampleTime
                } else {
                    writeNextSample(
                        extractor = primaryExtractor,
                        outputTrack = outputAudioTrack,
                        buffer = audioBuffer,
                        bufferInfo = bufferInfo,
                        muxer = muxer
                    )
                    audioTimeUs = primaryExtractor.sampleTime
                }
            }

            muxer.stop()
            muxerStarted = false
            muxer.release()
            muxer = null

            if (!tempFile.isFile || tempFile.length() <= 0L) {
                throw IllegalStateException("Spatial MP4 audio mux produced an empty file")
            }
            tempFile.copyTo(ultraWideFile, overwrite = true)
            tempFile.delete()
            Log.i(TAG, "Copied primary AAC audio into $lensLabel Special Video companion: ${ultraWideFile.name}")
            return true
        } catch (error: Exception) {
            Log.w(TAG, "Could not attach primary audio to ultra-wide companion: ${error.message}", error)
            return false
        } finally {
            if (muxer != null) {
                runCatching {
                    if (muxerStarted) muxer.stop()
                }
                runCatching { muxer.release() }
            }
            runCatching { wideExtractor.release() }
            runCatching { primaryExtractor.release() }
            runCatching { primaryVideoPfd?.close() }
            runCatching { retriever.release() }
            if (tempFile.exists()) tempFile.delete()
            logFinalDurations(context, primaryVideoUri, ultraWideFile, lensLabel)
        }
    }

    private fun logFinalDurations(
        context: Context,
        primaryVideoUri: Uri,
        ultraWideFile: File,
        lensLabel: String,
    ) {
        val primaryDurationMs = runCatching {
            MediaMetadataRetriever().run {
                try {
                    setDataSource(context, primaryVideoUri)
                    extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                } finally {
                    release()
                }
            }
        }.getOrNull()
        val ultraWideDurationMs = runCatching {
            MediaMetadataRetriever().run {
                try {
                    setDataSource(ultraWideFile.absolutePath)
                    extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                } finally {
                    release()
                }
            }
        }.getOrNull()

        val primaryVideoEndUs = lastTrackSampleTimeUs(
            context = context,
            uri = primaryVideoUri,
            file = null,
            trackMimePrefix = "video/",
        )
        val ultraWideVideoEndUs = lastTrackSampleTimeUs(
            context = context,
            uri = null,
            file = ultraWideFile,
            trackMimePrefix = "video/",
        )
        val videoEndDeltaUs = if (primaryVideoEndUs != null && ultraWideVideoEndUs != null) {
            kotlin.math.abs(primaryVideoEndUs - ultraWideVideoEndUs)
        } else {
            null
        }
        Log.i(
            SPECIAL_TIMELINE_TAG,
            "Final muxed Special Video video-track ends: 1x=$primaryVideoEndUs us, " +
                "$lensLabel=$ultraWideVideoEndUs us, deltaUs=$videoEndDeltaUs"
        )
        if (videoEndDeltaUs != null && videoEndDeltaUs > 40_000L) {
            Log.e(
                SPECIAL_TIMELINE_TAG,
                "Final Special Video video tracks differ by more than 40ms: " +
                    "1xEndUs=$primaryVideoEndUs, $lensLabel EndUs=$ultraWideVideoEndUs, " +
                    "deltaUs=$videoEndDeltaUs"
            )
        }

        if (primaryDurationMs != null && ultraWideDurationMs != null) {
            val deltaMs = kotlin.math.abs(primaryDurationMs - ultraWideDurationMs)
            Log.i(
                TAG,
                "Final Special Video container durations: main=${primaryDurationMs}ms, " +
                    "$lensLabel=${ultraWideDurationMs}ms, delta=${deltaMs}ms"
            )
            if (deltaMs > 40L) {
                Log.w(
                    SPECIAL_TIMELINE_TAG,
                    "Special Video container duration mismatch exceeds 40ms: " +
                        "main=${primaryDurationMs}ms, $lensLabel=${ultraWideDurationMs}ms, delta=${deltaMs}ms"
                )
            }
        } else {
            Log.w(
                TAG,
                "Unable to read final Special Video durations: main=$primaryDurationMs, " +
                    "ultraWide=$ultraWideDurationMs"
            )
        }
    }

    /**
     * Reads the last encoded sample PTS for one track. This deliberately inspects the actual
     * video track rather than relying on container duration, which may be extended by AAC audio.
     */
    private fun lastTrackSampleTimeUs(
        context: Context,
        uri: Uri?,
        file: File?,
        trackMimePrefix: String,
    ): Long? {
        val extractor = MediaExtractor()
        var descriptor: ParcelFileDescriptor? = null
        return try {
            if (file != null) {
                extractor.setDataSource(file.absolutePath)
            } else {
                val sourceUri = uri ?: return null
                descriptor = context.contentResolver.openFileDescriptor(sourceUri, "r")
                    ?: return null
                extractor.setDataSource(descriptor!!.fileDescriptor)
            }
            val trackIndex = (0 until extractor.trackCount).firstOrNull { index ->
                extractor.getTrackFormat(index).getString(MediaFormat.KEY_MIME)
                    ?.startsWith(trackMimePrefix) == true
            } ?: return null
            extractor.selectTrack(trackIndex)
            var lastSampleTimeUs: Long? = null
            while (true) {
                val sampleTimeUs = extractor.sampleTime
                if (sampleTimeUs < 0L) break
                lastSampleTimeUs = lastSampleTimeUs?.let { maxOf(it, sampleTimeUs) } ?: sampleTimeUs
                if (!extractor.advance()) break
            }
            lastSampleTimeUs
        } catch (error: Exception) {
            Log.w(
                SPECIAL_TIMELINE_TAG,
                "Unable to inspect final $trackMimePrefix track PTS: ${error.message}",
                error,
            )
            null
        } finally {
            runCatching { extractor.release() }
            runCatching { descriptor?.close() }
        }
    }

    private fun maxBufferSize(format: MediaFormat): Int {
        val advertised = runCatching {
            if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else {
                FALLBACK_BUFFER_SIZE
            }
        }.getOrDefault(FALLBACK_BUFFER_SIZE)
        return advertised.coerceAtLeast(FALLBACK_BUFFER_SIZE)
    }

    private fun writeNextSample(
        extractor: MediaExtractor,
        outputTrack: Int,
        buffer: ByteBuffer,
        bufferInfo: MediaCodec.BufferInfo,
        muxer: MediaMuxer
    ) {
        buffer.clear()
        val size = extractor.readSampleData(buffer, 0)
        if (size < 0) return
        bufferInfo.set(
            0,
            size,
            extractor.sampleTime.coerceAtLeast(0L),
            extractor.sampleFlags
        )
        muxer.writeSampleData(outputTrack, buffer, bufferInfo)
        extractor.advance()
    }
}
