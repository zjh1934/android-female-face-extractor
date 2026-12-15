package com.example.faceextract

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri

/**
 * Pulls bitmaps out of a video URI, by frame index (API 28+) or by timestamp as a fallback.
 * No FFmpeg / NDK needed, so CI only needs the plain Android SDK.
 */
class FrameExtractor(context: Context, uri: Uri) : AutoCloseable {

    private val retriever = MediaMetadataRetriever()

    /** 0 when the container does not expose a frame count. */
    val totalFrames: Long
    val durationMs: Long
    val estimatedFps: Float

    init {
        retriever.setDataSource(context, uri)
        totalFrames = retriever
            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
            ?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        durationMs = retriever
            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        estimatedFps = if (totalFrames > 0 && durationMs > 0) {
            (totalFrames * 1000f / durationMs).coerceIn(1f, 120f)
        } else 30f
    }

    /** Returns null for a bad/empty index instead of crashing the whole run. */
    fun frameAtIndex(index: Int): Bitmap? = try {
        retriever.getFrameAtIndex(index)
    } catch (t: Throwable) {
        null
    }

    /** Timestamp fallback for videos without METADATA_KEY_VIDEO_FRAME_COUNT. */
    fun frameAtTime(timeUs: Long): Bitmap? = try {
        retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
    } catch (t: Throwable) {
        null
    }

    override fun close() {
        try { retriever.release() } catch (_: Throwable) {}
    }
}
