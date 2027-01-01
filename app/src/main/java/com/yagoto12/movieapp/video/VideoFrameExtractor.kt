package com.yagoto12.movieapp.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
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
 * Uses MediaCodec (YUV_420_888) with exact BT.709 / BT.601 limited/full-range color
 * conversion (avoiding YuvImage's BT.601 full-range color shift), and falls back to
 * MediaMetadataRetriever for 10-bit HDR (P010) or unsupported codec outputs.
 */
class VideoFrameExtractor(private val context: Context) {

    suspend fun extractFrames(
        uri: Uri,
        outputDir: File,
        jpegQuality: Int = 94,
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
            Log.w(TAG, "MediaCodec extraction failed, falling back to MediaMetadataRetriever: ${t.javaClass.simpleName}: ${t.message}")
        }.getOrElse { emptyList() }

        if (codecFrames.size >= 2) {
            return@withContext codecFrames
        }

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

            var colorStandard = readIntOrDefault(videoFormat, MediaFormat.KEY_COLOR_STANDARD, -1)
            var colorRange = readIntOrDefault(videoFormat, MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)

            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(videoFormat, null, null, 0)
            decoder.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var sawInputEos = false
            var sawOutputEos = false
            var frameIndex = 0
            var consecutiveNoOutput = 0
            var lastPtsUs = -1L
            var reusableRowPixels: IntArray? = null
            var reusableBitmap: Bitmap? = null

            try {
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
                                        val crop = evenCropRect(image)
                                        val w = crop.width()
                                        val h = crop.height()
                                        if (reusableBitmap == null || reusableBitmap!!.width != w || reusableBitmap!!.height != h) {
                                            reusableBitmap?.recycle()
                                            reusableBitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                            reusableRowPixels = IntArray(w)
                                        }
                                        val useBt709 = when (colorStandard) {
                                            MediaFormat.COLOR_STANDARD_BT709,
                                            MediaFormat.COLOR_STANDARD_BT2020 -> true
                                            MediaFormat.COLOR_STANDARD_BT601_NTSC,
                                            MediaFormat.COLOR_STANDARD_BT601_PAL -> false
                                            else -> minOf(w, h) >= 720
                                        }
                                        val isFullRange = colorRange == MediaFormat.COLOR_RANGE_FULL

                                        yuv420888ToBitmap(
                                            image = image,
                                            crop = crop,
                                            dest = reusableBitmap!!,
                                            rowBuf = reusableRowPixels!!,
                                            useBt709 = useBt709,
                                            isFullRange = isFullRange
                                        )

                                        val outFile = File(outputDir, "src_%06d.jpg".format(frameIndex))
                                        FileOutputStream(outFile).use { fos ->
                                            reusableBitmap!!.compress(Bitmap.CompressFormat.JPEG, jpegQuality, fos)
                                        }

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
                            val outFmt = decoder.outputFormat
                            colorStandard = readIntOrDefault(outFmt, MediaFormat.KEY_COLOR_STANDARD, colorStandard)
                            colorRange = readIntOrDefault(outFmt, MediaFormat.KEY_COLOR_RANGE, colorRange)
                            Log.d(TAG, "Decoder output format: std=$colorStandard range=$colorRange")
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
                reusableBitmap?.recycle()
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

    private fun evenCropRect(image: Image): Rect {
        val rawCrop = image.cropRect
        val left = rawCrop.left.coerceIn(0, (image.width - 2).coerceAtLeast(0)) and 1.inv()
        val top = rawCrop.top.coerceIn(0, (image.height - 2).coerceAtLeast(0)) and 1.inv()
        val right = rawCrop.right.coerceIn(left + 2, image.width) and 1.inv()
        val bottom = rawCrop.bottom.coerceIn(top + 2, image.height) and 1.inv()
        return Rect(left, top, right, bottom)
    }

    /**
     * Exact fixed-point YUV_420_888 -> ARGB_8888 conversion supporting both BT.709 (HD)
     * and BT.601 (SD), limited and full range, with strict buffer bounds checks.
     */
    private fun yuv420888ToBitmap(
        image: Image,
        crop: Rect,
        dest: Bitmap,
        rowBuf: IntArray,
        useBt709: Boolean,
        isFullRange: Boolean
    ) {
        val width = crop.width()
        val height = crop.height()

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
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride

        val cropTopHalf = crop.top / 2
        val cropLeftHalf = crop.left / 2

        // 10-bit fixed-point coefficients (scaled by 1024)
        val yScale: Int
        val yOffset: Int
        val rv: Int
        val gu: Int
        val gv: Int
        val bu: Int

        if (isFullRange) {
            yScale = 1024
            yOffset = 0
            if (useBt709) {
                rv = 1612; gu = 192; gv = 479; bu = 1900
            } else {
                rv = 1436; gu = 352; gv = 731; bu = 1815
            }
        } else {
            // Standard video limited range (Y: 16..235, UV: 16..240)
            yScale = 1192
            yOffset = 16
            if (useBt709) {
                rv = 1836; gu = 218; gv = 546; bu = 2163
            } else {
                rv = 1634; gu = 401; gv = 833; bu = 2066
            }
        }

        for (row in 0 until height) {
            val yRowOff = (row + crop.top) * yRowStride + crop.left * yPixelStride
            val uvRow = (row ushr 1) + cropTopHalf
            val uRowOff = uvRow * uRowStride + cropLeftHalf * uPixelStride
            val vRowOff = uvRow * vRowStride + cropLeftHalf * vPixelStride

            for (col in 0 until width) {
                val yIdx = yRowOff + col * yPixelStride
                val uvCol = col ushr 1
                val uIdx = uRowOff + uvCol * uPixelStride
                val vIdx = vRowOff + uvCol * vPixelStride

                val yRaw = if (yIdx in 0 until yLimit) (yBuf.get(yIdx).toInt() and 0xFF) else 16
                val uRaw = if (uIdx in 0 until uLimit) (uBuf.get(uIdx).toInt() and 0xFF) else 128
                val vRaw = if (vIdx in 0 until vLimit) (vBuf.get(vIdx).toInt() and 0xFF) else 128

                val yVal = (yRaw - yOffset).coerceAtLeast(0) * yScale
                val uVal = uRaw - 128
                val vVal = vRaw - 128

                val r = ((yVal + rv * vVal + 512) shr 10).coerceIn(0, 255)
                val g = ((yVal - gu * uVal - gv * vVal + 512) shr 10).coerceIn(0, 255)
                val b = ((yVal + bu * uVal + 512) shr 10).coerceIn(0, 255)

                rowBuf[col] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            dest.setPixels(rowBuf, 0, width, 0, row, width, 1)
        }
    }

    private fun readIntOrDefault(format: MediaFormat, key: String, defaultValue: Int): Int {
        return if (format.containsKey(key)) {
            runCatching { format.getInteger(key) }.getOrDefault(defaultValue)
        } else {
            defaultValue
        }
    }

    companion object {
        private const val TAG = "VideoFrameExtractor"
        private const val TIMEOUT_US = 10_000L
        private const val MAX_EOS_RETRIES = 120
    }
}
