package com.yagoto12.movieapp.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

data class ExtractedFrame(
    val index: Int,
    val file: File,
    val ptsUs: Long
)

/**
 * Streams video frames directly from an MP4 [Uri] to disk-backed JPEG files in cache
 * without holding decoded Bitmaps in RAM.
 *
 * Uses MediaCodec (YUV_420_888) as the fast path, and automatically falls back to
 * MediaMetadataRetriever for formats like 10-bit HDR (P010) or codecs whose output
 * Image buffers cannot be converted directly.
 */
class VideoFrameExtractor(private val context: Context) {

    suspend fun extractFrames(
        uri: Uri,
        outputDir: File,
        jpegQuality: Int = 92,
        targetWidth: Int = 0,
        targetHeight: Int = 0,
        durationMs: Long = 0L,
        sourceFps: Float = 30f,
        onFrameExtracted: suspend (ExtractedFrame) -> Unit
    ): List<ExtractedFrame> = withContext(Dispatchers.IO) {
        outputDir.mkdirs()

        val codecFrames = runCatching {
            extractWithMediaCodec(uri, outputDir, jpegQuality, onFrameExtracted)
        }.onFailure { t ->
            Log.w(TAG, "MediaCodec extraction failed, will fall back to MediaMetadataRetriever: ${t.javaClass.simpleName}: ${t.message}")
        }.getOrElse { emptyList() }

        if (codecFrames.size >= 2) {
            return@withContext codecFrames
        }

        // Clean any partial frames before fallback extraction
        outputDir.listFiles()?.forEach { runCatching { it.delete() } }
        return@withContext extractWithRetrieverFallback(
            uri = uri,
            outputDir = outputDir,
            jpegQuality = jpegQuality,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            durationMs = durationMs,
            sourceFps = sourceFps,
            onFrameExtracted = onFrameExtracted
        )
    }

    private suspend fun extractWithMediaCodec(
        uri: Uri,
        outputDir: File,
        jpegQuality: Int,
        onFrameExtracted: suspend (ExtractedFrame) -> Unit
    ): List<ExtractedFrame> = withContext(Dispatchers.IO) {
        val extracted = mutableListOf<ExtractedFrame>()
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null

        try {
            extractor.setDataSource(context, uri, null)
            var videoTrackIndex = -1
            var videoFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    videoTrackIndex = i
                    videoFormat = format
                    break
                }
            }
            require(videoTrackIndex >= 0 && videoFormat != null) { "動画トラックが見つかりません" }

            extractor.selectTrack(videoTrackIndex)
            val mime = videoFormat.getString(MediaFormat.KEY_MIME)!!

            // Do not force KEY_COLOR_FORMAT on decoder format; Tensor/Exynos hardware decoders
            // select their native YUV format and may reject forced values.
            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(videoFormat, null, null, 0)
            decoder.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var sawInputEos = false
            var sawOutputEos = false
            var frameIndex = 0
            var consecutiveNoOutput = 0
            var lastPtsUs = -1L

            while (!sawOutputEos && isActive) {
                if (!sawInputEos) {
                    val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)
                        if (inBuf != null) {
                            inBuf.clear()
                            val sampleSize = extractor.readSampleData(inBuf, 0)
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(
                                    inIdx,
                                    0,
                                    0,
                                    0L,
                                    MediaCodec.BUFFER_FLAG_END_OF_STREAM
                                )
                                sawInputEos = true
                            } else {
                                val ptsUs = extractor.sampleTime.coerceAtLeast(0L)
                                decoder.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                                extractor.advance()
                            }
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                when {
                    outIdx >= 0 -> {
                        consecutiveNoOutput = 0
                        val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                        if (bufferInfo.size > 0) {
                            val image = runCatching { decoder.getOutputImage(outIdx) }.getOrNull()
                            if (image != null) {
                                try {
                                    if (image.format != ImageFormat.YUV_420_888 || image.planes.size < 3) {
                                        throw UnsupportedOperationException("Unsupported image format: ${image.format}")
                                    }
                                    val outFile = File(outputDir, "src_%06d.jpg".format(frameIndex))
                                    saveYuvImageAsJpeg(image, outFile, jpegQuality)
                                    val safePts = if (bufferInfo.presentationTimeUs <= lastPtsUs) {
                                        lastPtsUs + 33_333L
                                    } else {
                                        bufferInfo.presentationTimeUs.coerceAtLeast(0L)
                                    }
                                    lastPtsUs = safePts
                                    val item = ExtractedFrame(
                                        index = frameIndex,
                                        file = outFile,
                                        ptsUs = safePts
                                    )
                                    extracted += item
                                    onFrameExtracted(item)
                                    frameIndex++
                                } finally {
                                    runCatching { image.close() }
                                }
                            }
                        }
                        decoder.releaseOutputBuffer(outIdx, false)
                        if (isEos) {
                            sawOutputEos = true
                        }
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        Log.d(TAG, "Decoder output format changed: ${decoder.outputFormat}")
                    }
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        consecutiveNoOutput++
                        if (sawInputEos && consecutiveNoOutput > MAX_EOS_RETRIES) {
                            break
                        }
                    }
                }
            }
        } finally {
            runCatching { decoder?.stop() }
            runCatching { decoder?.release() }
            runCatching { extractor.release() }
        }

        extracted
    }

    private suspend fun extractWithRetrieverFallback(
        uri: Uri,
        outputDir: File,
        jpegQuality: Int,
        targetWidth: Int,
        targetHeight: Int,
        durationMs: Long,
        sourceFps: Float,
        onFrameExtracted: suspend (ExtractedFrame) -> Unit
    ): List<ExtractedFrame> = withContext(Dispatchers.IO) {
        val extracted = mutableListOf<ExtractedFrame>()
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val actualDurationMs = if (durationMs > 0L) durationMs else {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            }
            require(actualDurationMs > 0L) { "動画の長さを取得できませんでした" }

            val safeFps = if (sourceFps in 5f..120f) sourceFps else 30f
            val stepUs = (1_000_000.0 / safeFps).toLong().coerceAtLeast(10_000L)
            val totalUs = actualDurationMs * 1000L
            var ptsUs = 0L
            var index = 0

            while (ptsUs <= totalUs && isActive) {
                val frameBmp = retriever.getFrameAtTime(ptsUs, MediaMetadataRetriever.OPTION_CLOSEST)
                if (frameBmp != null) {
                    val outBmp = if (targetWidth >= 16 && targetHeight >= 16 &&
                        (frameBmp.width != targetWidth || frameBmp.height != targetHeight)
                    ) {
                        Bitmap.createScaledBitmap(frameBmp, targetWidth, targetHeight, true).also {
                            frameBmp.recycle()
                        }
                    } else {
                        frameBmp
                    }
                    val outFile = File(outputDir, "src_%06d.jpg".format(index))
                    FileOutputStream(outFile).use { fos ->
                        outBmp.compress(Bitmap.CompressFormat.JPEG, jpegQuality, fos)
                    }
                    outBmp.recycle()

                    val item = ExtractedFrame(index = index, file = outFile, ptsUs = ptsUs)
                    extracted += item
                    onFrameExtracted(item)
                    index++
                }
                ptsUs += stepUs
            }
        } finally {
            runCatching { retriever.release() }
        }
        extracted
    }

    private fun saveYuvImageAsJpeg(image: Image, outputFile: File, quality: Int) {
        val rawCrop = image.cropRect
        val left = rawCrop.left.coerceIn(0, (image.width - 2).coerceAtLeast(0)) and 1.inv()
        val top = rawCrop.top.coerceIn(0, (image.height - 2).coerceAtLeast(0)) and 1.inv()
        val right = rawCrop.right.coerceIn(left + 2, image.width) and 1.inv()
        val bottom = rawCrop.bottom.coerceIn(top + 2, image.height) and 1.inv()
        val crop = Rect(left, top, right, bottom)
        val width = crop.width()
        val height = crop.height()
        require(width >= 2 && height >= 2) { "Invalid video frame dimensions: ${width}x$height" }

        val nv21 = yuv420888ToNv21(image, crop)
        FileOutputStream(outputFile).use { fos ->
            val yuvImage = YuvImage(nv21, ImageFormat.NV21, width, height, null)
            yuvImage.compressToJpeg(Rect(0, 0, width, height), quality, fos)
        }
    }

    private fun yuv420888ToNv21(image: Image, crop: Rect): ByteArray {
        val width = crop.width()
        val height = crop.height()
        val ySize = width * height
        val uvSize = (width / 2) * (height / 2) * 2
        val out = ByteArray(ySize + uvSize)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer.duplicate()
        val uBuf = uPlane.buffer.duplicate()
        val vBuf = vPlane.buffer.duplicate()

        val yLimit = yBuf.limit()
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()

        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var dstPos = 0
        for (row in 0 until height) {
            val srcRowOffset = (row + crop.top) * yRowStride + crop.left * yPixelStride
            if (yPixelStride == 1 && srcRowOffset >= 0 && srcRowOffset + width <= yLimit) {
                yBuf.position(srcRowOffset)
                yBuf.get(out, dstPos, width)
                dstPos += width
            } else {
                for (col in 0 until width) {
                    val idx = srcRowOffset + col * yPixelStride
                    out[dstPos++] = if (idx in 0 until yLimit) yBuf.get(idx) else 0
                }
            }
        }

        val chromaHeight = height / 2
        val chromaWidth = width / 2
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride

        val cropTopHalf = crop.top / 2
        val cropLeftHalf = crop.left / 2

        for (row in 0 until chromaHeight) {
            val uRowOff = (row + cropTopHalf) * uRowStride + cropLeftHalf * uPixelStride
            val vRowOff = (row + cropTopHalf) * vRowStride + cropLeftHalf * vPixelStride
            for (col in 0 until chromaWidth) {
                val vIdx = vRowOff + col * vPixelStride
                val uIdx = uRowOff + col * uPixelStride
                // NV21 expects V then U interleaved
                out[dstPos++] = if (vIdx in 0 until vLimit) vBuf.get(vIdx) else 128.toByte()
                out[dstPos++] = if (uIdx in 0 until uLimit) uBuf.get(uIdx) else 128.toByte()
            }
        }

        return out
    }

    companion object {
        private const val TAG = "VideoFrameExtractor"
        private const val TIMEOUT_US = 10_000L
        private const val MAX_EOS_RETRIES = 120
    }
}
