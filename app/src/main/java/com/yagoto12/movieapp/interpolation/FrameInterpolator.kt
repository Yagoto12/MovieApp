package com.yagoto12.movieapp.interpolation

import android.content.Context
import android.graphics.Bitmap

/**
 * Abstraction for frame interpolation engines.
 * Designed so mock/blend/motion-compensated implementations work out-of-the-box,
 * while real neural models (ONNX Runtime Mobile RIFE / LiteRT / NCNN) can be swapped in seamlessly.
 */
interface FrameInterpolator : AutoCloseable {
    val id: String
    val displayName: String
    val description: String
    val isNeuralModelLoaded: Boolean get() = false

    /**
     * Generates an intermediate frame between [frameA] (t=0) and [frameB] (t=1).
     * @param t Normalized interpolation timestamp in (0f, 1f). E.g. 0.5f for 60fps, 0.333f & 0.667f for 90fps.
     */
    suspend fun interpolate(frameA: Bitmap, frameB: Bitmap, t: Float): Bitmap

    override fun close() {}
}

enum class InterpolatorEngineType(
    val id: String,
    val label: String,
    val subtitle: String
) {
    ALPHA_BLEND(
        id = "alpha",
        label = "高速ブレンド (MVP)",
        subtitle = "超軽量・動作確認向け（4GB端末でも極低負荷）"
    ),
    MOTION_COMPENSATED(
        id = "motion",
        label = "動き補償補間 (軽量ブロック探索)",
        subtitle = "オプティカルフロー風・外部モデル不要で滑らか"
    ),
    ONNX_RIFE(
        id = "onnx_rife",
        label = "ONNX Runtime RIFE (AIスロット)",
        subtitle = "rife.onnx 配置でAI推論／未配置時は動き補償へフォールバック"
    );

    companion object {
        fun fromId(id: String): InterpolatorEngineType =
            entries.firstOrNull { it.id == id } ?: ALPHA_BLEND
    }
}

object InterpolatorFactory {
    fun create(context: Context, type: InterpolatorEngineType): FrameInterpolator = when (type) {
        InterpolatorEngineType.ALPHA_BLEND -> AlphaBlendInterpolator()
        InterpolatorEngineType.MOTION_COMPENSATED -> MotionCompensatedInterpolator()
        InterpolatorEngineType.ONNX_RIFE -> OnnxRifeInterpolator(context)
    }

    fun createById(context: Context, id: String): FrameInterpolator =
        create(context, InterpolatorEngineType.fromId(id))
}
