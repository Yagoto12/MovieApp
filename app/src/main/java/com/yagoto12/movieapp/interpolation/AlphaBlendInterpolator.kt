package com.yagoto12.movieapp.interpolation

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Low-memory, row-by-row linear pixel interpolator.
 * Supports arbitrary t in (0, 1) for both 60FPS (t=0.5) and 90FPS (t=1/3, 2/3).
 * Uses only 3 single-row IntArrays to keep Worker RAM usage minimal.
 */
class AlphaBlendInterpolator : FrameInterpolator {
    override val id: String = InterpolatorEngineType.ALPHA_BLEND.id
    override val displayName: String = InterpolatorEngineType.ALPHA_BLEND.label
    override val description: String = InterpolatorEngineType.ALPHA_BLEND.subtitle

    override suspend fun interpolate(frameA: Bitmap, frameB: Bitmap, t: Float): Bitmap =
        withContext(Dispatchers.Default) {
            val width = minOf(frameA.width, frameB.width)
            val height = minOf(frameA.height, frameB.height)
            val out = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)

            val weightB = (t.coerceIn(0f, 1f) * 256f).toInt()
            val weightA = 256 - weightB

            val rowA = IntArray(width)
            val rowB = IntArray(width)
            val rowOut = IntArray(width)

            for (y in 0 until height) {
                frameA.getPixels(rowA, 0, width, 0, y, width, 1)
                frameB.getPixels(rowB, 0, width, 0, y, width, 1)
                for (x in 0 until width) {
                    val pa = rowA[x]
                    val pb = rowB[x]
                    val r = (((pa ushr 16) and 0xFF) * weightA + ((pb ushr 16) and 0xFF) * weightB) ushr 8
                    val g = (((pa ushr 8) and 0xFF) * weightA + ((pb ushr 8) and 0xFF) * weightB) ushr 8
                    val b = ((pa and 0xFF) * weightA + (pb and 0xFF) * weightB) ushr 8
                    rowOut[x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
                out.setPixels(rowOut, 0, width, 0, y, width, 1)
            }
            out
        }
}
