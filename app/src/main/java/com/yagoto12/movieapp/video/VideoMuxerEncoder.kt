package com.yagoto12.movieapp.video

import android.content.Context
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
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

data class EncodeResult(
    val outputFile: File,
    val actualWidth: Int,
    val actualHeight: Int,
    val usedUltraHdrHlg: Boolean,
    val codecMime: String
)

/**
 * Encodes an ordered sequence of disk-backed frames via GPU EGL Surface (`COLOR_FormatSurface`)
 * with exact nanosecond presentation timestamps (60FPS / 90FPS), optional GPU upscaling
 * (WQHD 1440p / 4K 2160p with CAS sharpening), optional 10-bit HEVC Ultra HDR (BT.2020 HLG),
 * and lossless original audio track passthrough muxing.
 */
class VideoMuxerEncoder(private val context: Context) {

    suspend fun encodeAndMux(
        frames: List<EncodableFrame>,
        sourceVideoUri: Uri,
        outputFile: File,
        sourceWidth: Int,
        sourceHeight: Int,
        targetWidth: Int,
        targetHeight: Int,
        targetFps: Int,
        rotationDegrees: Int,
        enableUltraHdr: Boolean,
        onProgress: suspend (encodedCount: Int, totalCount: Int) -> Unit
    ): EncodeResult = withContext(Dispatchers.IO) {
        require(frames.isNotEmpty()) { "エンコード対象のフレームがありません" }
        outputFile.parentFile?.mkdirs()
        if (outputFile.exists()) outputFile.delete()

        // Align output dimensions to multiples of 16 for universal hardware encoder compatibility
        val encWidth = align16(targetWidth).coerceAtLeast(16)
        val encHeight = align16(targetHeight).coerceAtLeast(16)
        val isUpscaling = encWidth > sourceWidth || encHeight > sourceHeight

        // Try 10-bit HEVC Ultra HDR (BT.2020 HLG) if requested; gracefully fall back to 8-bit SDR BT.709 if unsupported
        val useHevc = enableUltraHdr || maxOf(encWidth, encHeight) >= 2560
        if (enableUltraHdr) {
            val hdrAttempt = runCatching {
                encodeInternal(
                    frames = frames,
                    sourceVideoUri = sourceVideoUri,
                    outputFile = outputFile,
                    encWidth = encWidth,
                    encHeight = encHeight,
                    targetFps = targetFps,
                    rotationDegrees = rotationDegrees,
                    mimeType = MediaFormat.MIMETYPE_VIDEO_HEVC,
                    ultraHdrHlg = true,
                    enableSharpening = isUpscaling,
                    deleteAfterEncode = false,
                    onProgress = onProgress
                )
            }
            if (hdrAttempt.isSuccess) {
                return@withContext hdrAttempt.getOrThrow()
            }
            Log.w(TAG, "10-bit HEVC Ultra HDR unavailable on this device, falling back to SDR BT.709", hdrAttempt.exceptionOrNull())
            if (outputFile.exists()) outputFile.delete()
        }

        val primaryMime = if (useHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val sdrAttempt = runCatching {
            encodeInternal(
                frames = frames,
                sourceVideoUri = sourceVideoUri,
                outputFile = outputFile,
                encWidth = encWidth,
                encHeight = encHeight,
                targetFps = targetFps,
                rotationDegrees = rotationDegrees,
                mimeType = primaryMime,
                ultraHdrHlg = false,
                enableSharpening = isUpscaling,
                deleteAfterEncode = primaryMime == MediaFormat.MIMETYPE_VIDEO_AVC,
                onProgress = onProgress
            )
        }
        if (sdrAttempt.isSuccess) {
            return@withContext sdrAttempt.getOrThrow()
        }

        // Last-resort fallback to AVC if HEVC failed
        if (primaryMime != MediaFormat.MIMETYPE_VIDEO_AVC) {
            Log.w(TAG, "HEVC SDR failed, falling back to AVC", sdrAttempt.exceptionOrNull())
            if (outputFile.exists()) outputFile.delete()
            return@withContext encodeInternal(
                frames = frames,
                sourceVideoUri = sourceVideoUri,
                outputFile = outputFile,
                encWidth = encWidth,
                encHeight = encHeight,
                targetFps = targetFps,
                rotationDegrees = rotationDegrees,
                mimeType = MediaFormat.MIMETYPE_VIDEO_AVC,
                ultraHdrHlg = false,
                enableSharpening = isUpscaling,
                deleteAfterEncode = true,
                onProgress = onProgress
            )
        }

        throw sdrAttempt.exceptionOrNull() ?: IllegalStateException("エンコードに失敗しました")
    }

    private suspend fun encodeInternal(
        frames: List<EncodableFrame>,
        sourceVideoUri: Uri,
        outputFile: File,
        encWidth: Int,
        encHeight: Int,
        targetFps: Int,
        rotationDegrees: Int,
        mimeType: String,
        ultraHdrHlg: Boolean,
        enableSharpening: Boolean,
        deleteAfterEncode: Boolean,
        onProgress: suspend (encodedCount: Int, totalCount: Int) -> Unit
    ): EncodeResult = withContext(Dispatchers.IO) {
        val bitrate = estimateBitrate(encWidth, encHeight, targetFps, mimeType == MediaFormat.MIMETYPE_VIDEO_HEVC, ultraHdrHlg)
        val videoFormat = MediaFormat.createVideoFormat(mimeType, encWidth, encHeight).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, targetFps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)

            if (ultraHdrHlg && mimeType == MediaFormat.MIMETYPE_VIDEO_HEVC) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            } else {
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            }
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

        val encoder = MediaCodec.createEncoderByType(mimeType)
        val muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        muxer.setOrientationHint(rotationDegrees)

        var inputSurface: android.view.Surface? = null
        var eglRenderer: EglVideoSurfaceRenderer? = null
        var muxerVideoTrack = -1
        var muxerAudioTrack = -1
        var muxerStarted = false
        var wroteAnyVideoSample = false
        val bufferInfo = MediaCodec.BufferInfo()

        try {
            encoder.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = encoder.createInputSurface()
            eglRenderer = EglVideoSurfaceRenderer(
                surface = inputSurface,
                outputWidth = encWidth,
                outputHeight = encHeight,
                enableUltraHdrHlg = ultraHdrHlg,
                enableSharpening = enableSharpening
            )
            encoder.start()

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) {
                    encoder.signalEndOfInputStream()
                }
                var tryAgainCount = 0
                while (true) {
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
                if (!frame.file.exists()) continue

                val decoded = BitmapFactory.decodeFile(frame.file.absolutePath) ?: continue
                val safePtsUs = if (frame.ptsUs <= lastPtsUs) {
                    lastPtsUs + (1_000_000L / targetFps.coerceAtLeast(1))
                } else {
                    frame.ptsUs.coerceAtLeast(0L)
                }
                lastPtsUs = safePtsUs

                eglRenderer.renderFrame(decoded, safePtsUs)
                decoded.recycle()

                // Only delete frame files on the final non-retry pass (when we know EGL/encoder succeeded)
                if (deleteAfterEncode && frame.deleteAfterEncode && !ultraHdrHlg) {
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
            runCatching { eglRenderer?.close() }
            runCatching { inputSurface?.release() }
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
            runCatching { if (muxerStarted && wroteAnyVideoSample) muxer.stop() }
            runCatching { muxer.release() }
            runCatching { audioExtractor.release() }
        }

        require(wroteAnyVideoSample && outputFile.exists() && outputFile.length() > 0L) {
            "動画エンコード出力が空になりました"
        }

        EncodeResult(
            outputFile = outputFile,
            actualWidth = encWidth,
            actualHeight = encHeight,
            usedUltraHdrHlg = ultraHdrHlg,
            codecMime = mimeType
        )
    }

    private fun align16(value: Int): Int = ((value + 8) / 16) * 16

    private fun estimateBitrate(
        width: Int,
        height: Int,
        fps: Int,
        isHevc: Boolean,
        isHdr10: Boolean
    ): Int {
        val pixels = width.toLong() * height.toLong()
        var base = when {
            pixels >= 3840L * 2160L -> if (isHevc) 38_000_000 else 50_000_000
            pixels >= 2560L * 1440L -> if (isHevc) 22_000_000 else 30_000_000
            pixels >= 1920L * 1080L -> if (isHevc) 12_000_000 else 16_000_000
            pixels >= 1280L * 720L -> if (isHevc) 7_000_000 else 9_000_000
            else -> 4_000_000
        }
        if (fps >= 90) base = (base * 1.3f).toInt()
        if (isHdr10) base = (base * 1.2f).toInt()
        return base
    }

    companion object {
        private const val TAG = "VideoMuxerEncoder"
        private const val TIMEOUT_US = 10_000L
        private const val MAX_EOS_DRAIN_RETRIES = 150
    }
}
