package com.yagoto12.movieapp.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer

data class EncodableFrame(
    val file: File,
    val ptsUs: Long,
    val deleteAfterEncode: Boolean = true
)

/**
 * Encodes an ordered sequence of disk-backed frames into H.264 MP4 with exact
 * presentation timestamps (60FPS or 90FPS) and losslessly muxes the original
 * audio track from [sourceVideoUri] without re-encoding or A/V desync.
 */
class VideoMuxerEncoder(private val context: Context) {

    suspend fun encodeAndMux(
        frames: List<EncodableFrame>,
        sourceVideoUri: Uri,
        outputFile: File,
        width: Int,
        height: Int,
        targetFps: Int,
        rotationDegrees: Int,
        onProgress: suspend (encodedCount: Int, totalCount: Int) -> Unit
    ): File = withContext(Dispatchers.IO) {
        require(frames.isNotEmpty()) { "エンコード対象のフレームがありません" }
        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) outputFile.delete()

        // AVC encoders require even dimensions
        val encWidth = width and 1.inv()
        val encHeight = height and 1.inv()

        val bitrate = estimateBitrate(encWidth, encHeight, targetFps)
        val videoFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encWidth, encHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }

        val audioExtractor = MediaExtractor()
        var audioTrackSourceIndex = -1
        var audioSourceFormat: MediaFormat? = null
        try {
            audioExtractor.setDataSource(context, sourceVideoUri, null)
            for (i in 0 until audioExtractor.trackCount) {
                val fmt = audioExtractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrackSourceIndex = i
                    audioSourceFormat = fmt
                    break
                }
            }
        } catch (_: Throwable) {
            audioTrackSourceIndex = -1
            audioSourceFormat = null
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer.setOrientationHint(rotationDegrees)

        var muxerVideoTrack = -1
        var muxerAudioTrack = -1
        var muxerStarted = false

        val bufferInfo = MediaCodec.BufferInfo()
        val pixels = IntArray(encWidth * encHeight)

        try {
            encoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) {
                    val eosIdx = encoder.dequeueInputBuffer(TIMEOUT_US)
                    if (eosIdx >= 0) {
                        encoder.queueInputBuffer(eosIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    }
                }
                while (true) {
                    val outIdx = encoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                muxerVideoTrack = muxer.addTrack(encoder.outputFormat)
                                if (audioSourceFormat != null) {
                                    muxerAudioTrack = runCatching { muxer.addTrack(audioSourceFormat) }.getOrDefault(-1)
                                }
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        outIdx >= 0 -> {
                            val outBuf = encoder.getOutputBuffer(outIdx)
                            if (outBuf != null && bufferInfo.size > 0 &&
                                (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                                muxerStarted && muxerVideoTrack >= 0
                            ) {
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                muxer.writeSampleData(muxerVideoTrack, outBuf, bufferInfo)
                            }
                            encoder.releaseOutputBuffer(outIdx, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                break
                            }
                        }
                    }
                }
            }

            var lastPtsUs = -1L
            for ((index, frame) in frames.withIndex()) {
                if (!isActive) break

                val decoded = BitmapFactory.decodeFile(frame.file.absolutePath)
                    ?: continue
                val sized = if (decoded.width != encWidth || decoded.height != encHeight) {
                    Bitmap.createScaledBitmap(decoded, encWidth, encHeight, true).also { decoded.recycle() }
                } else {
                    decoded
                }

                // Ensure strictly monotonic PTS
                val safePtsUs = if (frame.ptsUs <= lastPtsUs) lastPtsUs + (1_000_000L / targetFps) else frame.ptsUs
                lastPtsUs = safePtsUs

                var submitted = false
                while (!submitted && isActive) {
                    val inIdx = encoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inputImage = encoder.getInputImage(inIdx)
                        if (inputImage != null) {
                            fillImageFromBitmap(sized, encWidth, encHeight, pixels, inputImage)
                            val yuvByteCount = encWidth * encHeight * 3 / 2
                            encoder.queueInputBuffer(inIdx, 0, yuvByteCount, safePtsUs, 0)
                        } else {
                            // Fallback if device encoder doesn't return Image
                            val inBuf = encoder.getInputBuffer(inIdx)!!
                            val nv12 = bitmapToNv12(sized, encWidth, encHeight, pixels)
                            inBuf.clear()
                            inBuf.put(nv12)
                            encoder.queueInputBuffer(inIdx, 0, nv12.size, safePtsUs, 0)
                        }
                        submitted = true
                    } else {
                        drainEncoder(false)
                    }
                }

                sized.recycle()
                if (frame.deleteAfterEncode) {
                    runCatching { frame.file.delete() }
                }

                drainEncoder(false)
                onProgress(index + 1, frames.size)
            }

            drainEncoder(true)

            // Lossless audio track passthrough muxing
            if (muxerStarted && muxerAudioTrack >= 0 && audioTrackSourceIndex >= 0) {
                audioExtractor.selectTrack(audioTrackSourceIndex)
                val audioBuffer = ByteBuffer.allocate(256 * 1024)
                val audioInfo = MediaCodec.BufferInfo()
                while (isActive) {
                    audioInfo.offset = 0
                    val sampleSize = audioExtractor.readSampleData(audioBuffer, 0)
                    if (sampleSize < 0) break
                    audioInfo.size = sampleSize
                    audioInfo.presentationTimeUs = audioExtractor.sampleTime
                    audioInfo.flags = audioExtractor.sampleFlags
                    muxer.writeSampleData(muxerAudioTrack, audioBuffer, audioInfo)
                    audioExtractor.advance()
                }
            }
        } finally {
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
            runCatching { if (muxerStarted) muxer.stop() }
            runCatching { muxer.release() }
            runCatching { audioExtractor.release() }
        }

        outputFile
    }

    private fun fillImageFromBitmap(
        bitmap: Bitmap,
        width: Int,
        height: Int,
        pixels: IntArray,
        image: Image
    ) {
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride

        for (j in 0 until height) {
            val rowOff = j * width
            val yOutRow = j * yRowStride
            val uvRow = j ushr 1
            val uOutRow = uvRow * uRowStride
            val vOutRow = uvRow * vRowStride

            for (i in 0 until width) {
                val p = pixels[rowOff + i]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF

                val y = ((66 * r + 129 * g + 25 * b + 128) ushr 8) + 16
                yBuf.put(yOutRow + i * yPixelStride, y.coerceIn(0, 255).toByte())

                if ((j and 1) == 0 && (i and 1) == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) ushr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) ushr 8) + 128
                    val uvCol = i ushr 1
                    uBuf.put(uOutRow + uvCol * uPixelStride, u.coerceIn(0, 255).toByte())
                    vBuf.put(vOutRow + uvCol * vPixelStride, v.coerceIn(0, 255).toByte())
                }
            }
        }
    }

    private fun bitmapToNv12(
        bitmap: Bitmap,
        width: Int,
        height: Int,
        pixels: IntArray
    ): ByteArray {
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val ySize = width * height
        val out = ByteArray(ySize + ySize / 2)
        var yPos = 0
        var uvPos = ySize
        for (j in 0 until height) {
            for (i in 0 until width) {
                val p = pixels[j * width + i]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                val y = ((66 * r + 129 * g + 25 * b + 128) ushr 8) + 16
                out[yPos++] = y.coerceIn(0, 255).toByte()
                if ((j and 1) == 0 && (i and 1) == 0) {
                    val u = ((-38 * r - 74 * g + 112 * b + 128) ushr 8) + 128
                    val v = ((112 * r - 94 * g - 18 * b + 128) ushr 8) + 128
                    out[uvPos++] = u.coerceIn(0, 255).toByte()
                    out[uvPos++] = v.coerceIn(0, 255).toByte()
                }
            }
        }
        return out
    }

    private fun estimateBitrate(width: Int, height: Int, fps: Int): Int {
        val pixels = width.toLong() * height.toLong()
        val base = when {
            pixels >= 1920L * 1080L -> 12_000_000
            pixels >= 1280L * 720L -> 7_000_000
            else -> 3_500_000
        }
        return if (fps >= 90) (base * 1.35f).toInt() else base
    }

    companion object {
        private const val TIMEOUT_US = 10_000L
    }
}
