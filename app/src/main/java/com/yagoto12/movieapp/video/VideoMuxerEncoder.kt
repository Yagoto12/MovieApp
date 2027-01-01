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
import android.util.Log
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
        val encWidth = (width and 1.inv()).coerceAtLeast(16)
        val encHeight = (height and 1.inv()).coerceAtLeast(16)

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
        } catch (t: Throwable) {
            Log.w(TAG, "Audio extraction unavailable; continuing video-only: ${t.message}")
            audioTrackSourceIndex = -1
            audioSourceFormat = null
        }

        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer.setOrientationHint(rotationDegrees)

        var muxerVideoTrack = -1
        var muxerAudioTrack = -1
        var muxerStarted = false
        var wroteAnyVideoSample = false

        val bufferInfo = MediaCodec.BufferInfo()
        val pixels = IntArray(encWidth * encHeight)

        try {
            encoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            fun drainEncoder(endOfStream: Boolean) {
                var eosQueued = !endOfStream
                var tryAgainCount = 0

                while (true) {
                    if (!eosQueued) {
                        val eosIdx = encoder.dequeueInputBuffer(TIMEOUT_US)
                        if (eosIdx >= 0) {
                            encoder.queueInputBuffer(eosIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            eosQueued = true
                        }
                    }

                    val outIdx = encoder.dequeueOutputBuffer(bufferInfo, TIMEOUT_US)
                    when {
                        outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            tryAgainCount++
                            if (!endOfStream) break
                            if (tryAgainCount > MAX_EOS_DRAIN_RETRIES) {
                                Log.w(TAG, "Encoder EOS drain timed out after $tryAgainCount retries")
                                break
                            }
                        }
                        outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            tryAgainCount = 0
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
                            tryAgainCount = 0
                            val outBuf = encoder.getOutputBuffer(outIdx)
                            if (outBuf != null && bufferInfo.size > 0 &&
                                (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 &&
                                muxerStarted && muxerVideoTrack >= 0
                            ) {
                                outBuf.position(bufferInfo.offset)
                                outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                muxer.writeSampleData(muxerVideoTrack, outBuf, bufferInfo)
                                wroteAnyVideoSample = true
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
                val safePtsUs = if (frame.ptsUs <= lastPtsUs) {
                    lastPtsUs + (1_000_000L / targetFps.coerceAtLeast(1))
                } else {
                    frame.ptsUs.coerceAtLeast(0L)
                }
                lastPtsUs = safePtsUs

                var submitted = false
                var inputRetry = 0
                while (!submitted && isActive && inputRetry < 200) {
                    val inIdx = encoder.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val inputImage = runCatching { encoder.getInputImage(inIdx) }.getOrNull()
                        if (inputImage != null) {
                            fillImageFromBitmap(sized, encWidth, encHeight, pixels, inputImage)
                            val yuvByteCount = encWidth * encHeight * 3 / 2
                            encoder.queueInputBuffer(inIdx, 0, yuvByteCount, safePtsUs, 0)
                        } else {
                            val inBuf = encoder.getInputBuffer(inIdx)
                            if (inBuf != null) {
                                val nv12 = bitmapToNv12(sized, encWidth, encHeight, pixels)
                                inBuf.clear()
                                val writeLen = minOf(nv12.size, inBuf.remaining())
                                inBuf.put(nv12, 0, writeLen)
                                encoder.queueInputBuffer(inIdx, 0, writeLen, safePtsUs, 0)
                            }
                        }
                        submitted = true
                    } else {
                        inputRetry++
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
            if (muxerStarted && wroteAnyVideoSample && muxerAudioTrack >= 0 && audioTrackSourceIndex >= 0) {
                runCatching {
                    audioExtractor.selectTrack(audioTrackSourceIndex)
                    val maxInput = audioSourceFormat?.let { fmt ->
                        if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                            fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
                        } else 0
                    } ?: 0
                    val audioBuffer = ByteBuffer.allocate(maxOf(512 * 1024, maxInput))
                    val audioInfo = MediaCodec.BufferInfo()
                    var lastAudioPts = -1L

                    while (isActive) {
                        audioBuffer.clear()
                        audioInfo.offset = 0
                        val sampleSize = audioExtractor.readSampleData(audioBuffer, 0)
                        if (sampleSize < 0) break
                        val sampleTime = audioExtractor.sampleTime
                        if (sampleTime >= 0L && sampleTime >= lastAudioPts) {
                            audioInfo.size = sampleSize
                            audioInfo.presentationTimeUs = sampleTime
                            audioInfo.flags = audioExtractor.sampleFlags
                            muxer.writeSampleData(muxerAudioTrack, audioBuffer, audioInfo)
                            lastAudioPts = sampleTime
                        }
                        audioExtractor.advance()
                    }
                }.onFailure { t ->
                    Log.w(TAG, "Audio muxing warning (video track saved): ${t.message}")
                }
            }
        } finally {
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
            runCatching { if (muxerStarted && wroteAnyVideoSample) muxer.stop() }
            runCatching { muxer.release() }
            runCatching { audioExtractor.release() }
        }

        require(wroteAnyVideoSample && outputFile.exists() && outputFile.length() > 0L) {
            "動画エンコード出力が空になりました"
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

        val yBuf = yPlane.buffer.duplicate()
        val uBuf = uPlane.buffer.duplicate()
        val vBuf = vPlane.buffer.duplicate()

        if (yBuf.isReadOnly || uBuf.isReadOnly || vBuf.isReadOnly) {
            throw IllegalStateException("Encoder input Image buffer is read-only")
        }

        val yLimit = yBuf.limit()
        val uLimit = uBuf.limit()
        val vLimit = vBuf.limit()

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

                val yIdx = yOutRow + i * yPixelStride
                if (yIdx in 0 until yLimit) {
                    val y = ((66 * r + 129 * g + 25 * b + 128) ushr 8) + 16
                    yBuf.put(yIdx, y.coerceIn(0, 255).toByte())
                }

                if ((j and 1) == 0 && (i and 1) == 0) {
                    val uvCol = i ushr 1
                    val uIdx = uOutRow + uvCol * uPixelStride
                    val vIdx = vOutRow + uvCol * vPixelStride
                    if (uIdx in 0 until uLimit) {
                        val u = ((-38 * r - 74 * g + 112 * b + 128) ushr 8) + 128
                        uBuf.put(uIdx, u.coerceIn(0, 255).toByte())
                    }
                    if (vIdx in 0 until vLimit) {
                        val v = ((112 * r - 94 * g - 18 * b + 128) ushr 8) + 128
                        vBuf.put(vIdx, v.coerceIn(0, 255).toByte())
                    }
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
                if ((j and 1) == 0 && (i and 1) == 0 && uvPos + 1 < out.size) {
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
        private const val TAG = "VideoMuxerEncoder"
        private const val TIMEOUT_US = 10_000L
        private const val MAX_EOS_DRAIN_RETRIES = 150
    }
}
