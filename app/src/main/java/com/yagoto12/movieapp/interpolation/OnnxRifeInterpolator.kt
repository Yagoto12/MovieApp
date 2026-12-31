package com.yagoto12.movieapp.interpolation

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.FloatBuffer

/**
 * Drop-in ONNX Runtime Mobile interpolator for lightweight RIFE models (e.g. RIFE v4.x / lite).
 *
 * How to enable real AI inference:
 * Place a compatible RIFE ONNX model at either:
 *   1) `<app-files-dir>/models/rife.onnx`, or
 *   2) `app/src/main/assets/rife.onnx`
 *
 * Supported model input signatures:
 *   - 1 concatenated tensor `[1, 6, H, W]` (img0 + img1 RGB normalized to 0..1)
 *   - 2 image tensors `[1, 3, H, W]`, `[1, 3, H, W]` (plus optional scalar timestep `t`)
 *
 * If no model file is found, automatically falls back to [MotionCompensatedInterpolator]
 * so the end-to-end distributed pipeline always remains runnable.
 */
class OnnxRifeInterpolator(context: Context) : FrameInterpolator {
    override val id: String = InterpolatorEngineType.ONNX_RIFE.id
    override val displayName: String = InterpolatorEngineType.ONNX_RIFE.label
    override val description: String = InterpolatorEngineType.ONNX_RIFE.subtitle

    private val fallback = MotionCompensatedInterpolator()
    private var ortEnv: OrtEnvironment? = null
    private var ortSession: OrtSession? = null

    override val isNeuralModelLoaded: Boolean
        get() = ortSession != null

    init {
        tryLoadModel(context)
    }

    private fun tryLoadModel(context: Context) {
        try {
            val externalModel = File(context.filesDir, "models/rife.onnx")
            val modelBytes: ByteArray? = when {
                externalModel.exists() && externalModel.length() > 0 -> externalModel.readBytes()
                else -> runCatching {
                    context.assets.open("rife.onnx").use { it.readBytes() }
                }.getOrNull()
            }

            if (modelBytes == null) {
                Log.i(TAG, "No rife.onnx found in files/models/ or assets/; using fallback interpolator.")
                return
            }

            val env = OrtEnvironment.getEnvironment()
            val options = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(4)
                runCatching { addNnapi() }
            }
            ortEnv = env
            ortSession = env.createSession(modelBytes, options)
            Log.i(TAG, "Loaded RIFE ONNX model successfully! Inputs=${ortSession?.inputNames}")
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to initialize ONNX RIFE session, falling back", t)
            close()
        }
    }

    override suspend fun interpolate(frameA: Bitmap, frameB: Bitmap, t: Float): Bitmap {
        val env = ortEnv
        val session = ortSession
        if (env == null || session == null) {
            return fallback.interpolate(frameA, frameB, t)
        }

        return withContext(Dispatchers.Default) {
            try {
                val width = minOf(frameA.width, frameB.width)
                val height = minOf(frameA.height, frameB.height)
                val inputNames = session.inputNames.toList()
                val tensorsToClose = mutableListOf<OnnxTensor>()
                val inputs = LinkedHashMap<String, OnnxTensor>()

                try {
                    if (inputNames.size == 1) {
                        val combined = FloatArray(6 * height * width)
                        fillRgbNchw(frameA, width, height, combined, 0)
                        fillRgbNchw(frameB, width, height, combined, 3 * height * width)
                        val tensor = OnnxTensor.createTensor(
                            env,
                            FloatBuffer.wrap(combined),
                            longArrayOf(1L, 6L, height.toLong(), width.toLong())
                        )
                        tensorsToClose += tensor
                        inputs[inputNames[0]] = tensor
                    } else {
                        val bufA = FloatArray(3 * height * width)
                        val bufB = FloatArray(3 * height * width)
                        fillRgbNchw(frameA, width, height, bufA, 0)
                        fillRgbNchw(frameB, width, height, bufB, 0)
                        val tensorA = OnnxTensor.createTensor(
                            env,
                            FloatBuffer.wrap(bufA),
                            longArrayOf(1L, 3L, height.toLong(), width.toLong())
                        )
                        val tensorB = OnnxTensor.createTensor(
                            env,
                            FloatBuffer.wrap(bufB),
                            longArrayOf(1L, 3L, height.toLong(), width.toLong())
                        )
                        tensorsToClose += tensorA
                        tensorsToClose += tensorB
                        inputs[inputNames[0]] = tensorA
                        inputs[inputNames[1]] = tensorB
                        if (inputNames.size >= 3) {
                            val tensorT = OnnxTensor.createTensor(
                                env,
                                FloatBuffer.wrap(floatArrayOf(t)),
                                longArrayOf(1L)
                            )
                            tensorsToClose += tensorT
                            inputs[inputNames[2]] = tensorT
                        }
                    }

                    session.run(inputs).use { result ->
                        val outTensor = result[0] as OnnxTensor
                        val outBuf = outTensor.floatBuffer
                        val outArr = FloatArray(outBuf.remaining())
                        outBuf.get(outArr)
                        nchwToBitmap(outArr, width, height)
                    }
                } finally {
                    tensorsToClose.forEach { runCatching { it.close() } }
                }
            } catch (e: Throwable) {
                Log.w(TAG, "ONNX inference error, falling back to motion-compensated blend", e)
                fallback.interpolate(frameA, frameB, t)
            }
        }
    }

    private fun fillRgbNchw(bitmap: Bitmap, width: Int, height: Int, dest: FloatArray, offset: Int) {
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        val planeSize = width * height
        for (i in 0 until planeSize) {
            val p = pixels[i]
            dest[offset + i] = ((p ushr 16) and 0xFF) / 255f
            dest[offset + planeSize + i] = ((p ushr 8) and 0xFF) / 255f
            dest[offset + 2 * planeSize + i] = (p and 0xFF) / 255f
        }
    }

    private fun nchwToBitmap(data: FloatArray, width: Int, height: Int): Bitmap {
        val planeSize = width * height
        val pixels = IntArray(planeSize)
        for (i in 0 until planeSize) {
            val r = (data[i].coerceIn(0f, 1f) * 255f).toInt()
            val g = (data[planeSize + i].coerceIn(0f, 1f) * 255f).toInt()
            val b = (data[2 * planeSize + i].coerceIn(0f, 1f) * 255f).toInt()
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
            setPixels(pixels, 0, width, 0, 0, width, height)
        }
    }

    override fun close() {
        runCatching { ortSession?.close() }
        ortSession = null
        ortEnv = null
        fallback.close()
    }

    companion object {
        private const val TAG = "OnnxRifeInterpolator"
    }
}
