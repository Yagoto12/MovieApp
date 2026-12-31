package com.yagoto12.movieapp.video

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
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
 */
class VideoFrameExtractor(private val context: Context) {

    suspend fun extractFrames(
        uri: Uri,
        outputDir: File,
        jpegQuality: Int = 92,
        onFrameExtracted: suspend (ExtractedFrame) -> Unit
    ): List<ExtractedFrame> = withContext(Dispatchers.IO) {
        outputDir.mkdirs()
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
            videoFormat.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )

            decoder = MediaCodec.createDecoderByType(mime)
            decoder.configure(videoFormat, null, null, 0)
            decoder.start()

            val bufferInfo = MediaCodec.BufferInfo()
            var sawInputEos = false
            var sawOutputEos = false
            var frameIndex = 0

            while (!sawOutputEos && isActive) {
                if (!sawInputEos) {
                    val inIdx = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inBuf = decoder.getInputBuffer(inIdx)!!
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
                            val ptsUs = extractor.sampleTime
                            decoder.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = decoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                if (outIdx >= 0) {
                    val isEos = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    if (bufferInfo.size > 0) {
                        val image = decoder.getOutputImage(outIdx)
                        if (image != null) {
                            val outFile = File(outputDir, "src_%06d.jpg".format(frameIndex))
                            saveYuvImageAsJpeg(image, outFile, jpegQuality)
                            image.close()

                            val item = ExtractedFrame(
                                index = frameIndex,
                                file = outFile,
                                ptsUs = bufferInfo.presentationTimeUs
                            )
                            extracted += item
                            onFrameExtracted(item)
                            frameIndex++
                        }
                    }
                    decoder.releaseOutputBuffer(outIdx, false)
                    if (isEos) {
                        sawOutputEos = true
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

    private fun saveYuvImageAsJpeg(image: Image, outputFile: File, quality: Int) {
        val crop: Rect = image.cropRect
        val width = crop.width()
        val height = crop.height()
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

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        var dstPos = 0
        for (row in 0 until height) {
            val srcRowOffset = (row + crop.top) * yRowStride + crop.left * yPixelStride
            if (yPixelStride == 1) {
                yBuf.position(srcRowOffset)
                yBuf.get(out, dstPos, width)
                dstPos += width
            } else {
                for (col in 0 until width) {
                    out[dstPos++] = yBuf.get(srcRowOffset + col * yPixelStride)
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
                // NV21 expects V then U interleaved
                out[dstPos++] = vBuf.get(vRowOff + col * vPixelStride)
                out[dstPos++] = uBuf.get(uRowOff + col * uPixelStride)
            }
        }

        return out
    }

    companion object {
        private const val TIMEOUT_US = 10_000L
    }
}
