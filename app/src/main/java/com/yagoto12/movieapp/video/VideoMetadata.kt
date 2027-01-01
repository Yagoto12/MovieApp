package com.yagoto12.movieapp.video

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.provider.OpenableColumns

data class VideoInfo(
    val uri: Uri,
    val displayName: String,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val sourceFps: Float,
    val rotationDegrees: Int,
    val hasAudio: Boolean,
    val estimatedFrameCount: Int
) {
    val resolutionLabel: String
        get() {
            val shortSide = minOf(width, height)
            return "${width}×${height} (${shortSide}p)"
        }
}

object VideoMetadataReader {
    fun read(context: Context, uri: Uri): VideoInfo {
        val displayName = queryDisplayName(context, uri) ?: "selected_video.mp4"
        var width = 0
        var height = 0
        var durationMs = 0L
        var rotation = 0
        var sourceFps = 30f
        var hasAudio = false

        val retriever = MediaMetadataRetriever()
        runCatching {
            retriever.setDataSource(context, uri)
            width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
        }.also {
            runCatching { retriever.release() }
        }

        val extractor = MediaExtractor()
        runCatching {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    if (width == 0 && format.containsKey(MediaFormat.KEY_WIDTH)) {
                        width = format.getInteger(MediaFormat.KEY_WIDTH)
                    }
                    if (height == 0 && format.containsKey(MediaFormat.KEY_HEIGHT)) {
                        height = format.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                    if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                        sourceFps = runCatching {
                            format.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat()
                        }.getOrElse {
                            runCatching { format.getFloat(MediaFormat.KEY_FRAME_RATE) }.getOrDefault(30f)
                        }
                    }
                    if (format.containsKey(MediaFormat.KEY_DURATION) && durationMs == 0L) {
                        durationMs = format.getLong(MediaFormat.KEY_DURATION) / 1000L
                    }
                } else if (mime.startsWith("audio/")) {
                    hasAudio = true
                }
            }
        }.also {
            runCatching { extractor.release() }
        }

        val safeFps = if (sourceFps in 1f..240f) sourceFps else 30f
        val estimatedFrames = ((durationMs / 1000.0) * safeFps).toInt().coerceAtLeast(2)

        return VideoInfo(
            uri = uri,
            displayName = displayName,
            width = width.coerceAtLeast(16),
            height = height.coerceAtLeast(16),
            durationMs = durationMs,
            sourceFps = safeFps,
            rotationDegrees = rotation,
            hasAudio = hasAudio,
            estimatedFrameCount = estimatedFrames
        )
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
    }
}
