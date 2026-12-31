package com.yagoto12.movieapp.interpolation

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Lightweight block-matching motion-compensated frame interpolator.
 * Estimates coarse 16x16 motion vectors on luma and performs bidirectional warping
 * with temporal blending at arbitrary t in (0, 1).
 * Keeps memory bounded for 4GB RAM Worker devices (batch size = 1).
 */
class MotionCompensatedInterpolator : FrameInterpolator {
    override val id: String = InterpolatorEngineType.MOTION_COMPENSATED.id
    override val displayName: String = InterpolatorEngineType.MOTION_COMPENSATED.label
    override val description: String = InterpolatorEngineType.MOTION_COMPENSATED.subtitle

    override suspend fun interpolate(frameA: Bitmap, frameB: Bitmap, t: Float): Bitmap =
        withContext(Dispatchers.Default) {
            val width = minOf(frameA.width, frameB.width)
            val height = minOf(frameA.height, frameB.height)
            val totalPixels = width * height

            val pixA = IntArray(totalPixels)
            val pixB = IntArray(totalPixels)
            frameA.getPixels(pixA, 0, width, 0, 0, width, height)
            frameB.getPixels(pixB, 0, width, 0, 0, width, height)

            // Precompute lightweight grayscale luma (1 byte per pixel)
            val lumaA = ByteArray(totalPixels)
            val lumaB = ByteArray(totalPixels)
            for (i in 0 until totalPixels) {
                val pa = pixA[i]
                lumaA[i] = (((pa ushr 16 and 0xFF) * 77 + (pa ushr 8 and 0xFF) * 150 + (pa and 0xFF) * 29) ushr 8).toByte()
                val pb = pixB[i]
                lumaB[i] = (((pb ushr 16 and 0xFF) * 77 + (pb ushr 8 and 0xFF) * 150 + (pb and 0xFF) * 29) ushr 8).toByte()
            }

            val outPix = IntArray(totalPixels)
            val blockSize = 16
            val searchRadius = 6
            val weightB = (t.coerceIn(0f, 1f) * 256f).toInt()
            val weightA = 256 - weightB

            var by = 0
            while (by < height) {
                val bh = minOf(blockSize, height - by)
                var bx = 0
                while (bx < width) {
                    val bw = minOf(blockSize, width - bx)

                    // Coarse diamond/step-2 search for best motion vector (dx, dy) from A -> B
                    var bestDx = 0
                    var bestDy = 0
                    var bestSad = Int.MAX_VALUE

                    var dy = -searchRadius
                    while (dy <= searchRadius) {
                        var dx = -searchRadius
                        while (dx <= searchRadius) {
                            var sad = 0
                            var y = 0
                            while (y < bh) {
                                val syA = by + y
                                val syB = (syA + dy).coerceIn(0, height - 1)
                                val rowOffA = syA * width
                                val rowOffB = syB * width
                                var x = 0
                                while (x < bw) {
                                    val sxA = bx + x
                                    val sxB = (sxA + dx).coerceIn(0, width - 1)
                                    val la = lumaA[rowOffA + sxA].toInt() and 0xFF
                                    val lb = lumaB[rowOffB + sxB].toInt() and 0xFF
                                    sad += abs(la - lb)
                                    x += 2
                                }
                                if (sad >= bestSad) break
                                y += 2
                            }
                            if (sad < bestSad) {
                                bestSad = sad
                                bestDx = dx
                                bestDy = dy
                            }
                            dx += 2
                        }
                        dy += 2
                    }

                    // Shift offsets for bidirectional warping at time t
                    val shiftAx = (-bestDx * t).roundToInt()
                    val shiftAy = (-bestDy * t).roundToInt()
                    val shiftBx = (bestDx * (1f - t)).roundToInt()
                    val shiftBy = (bestDy * (1f - t)).roundToInt()

                    for (y in 0 until bh) {
                        val dstY = by + y
                        val srcYa = (dstY + shiftAy).coerceIn(0, height - 1) * width
                        val srcYb = (dstY + shiftBy).coerceIn(0, height - 1) * width
                        val dstRow = dstY * width
                        for (x in 0 until bw) {
                            val dstX = bx + x
                            val pa = pixA[srcYa + (dstX + shiftAx).coerceIn(0, width - 1)]
                            val pb = pixB[srcYb + (dstX + shiftBx).coerceIn(0, width - 1)]
                            val r = (((pa ushr 16) and 0xFF) * weightA + ((pb ushr 16) and 0xFF) * weightB) ushr 8
                            val g = (((pa ushr 8) and 0xFF) * weightA + ((pb ushr 8) and 0xFF) * weightB) ushr 8
                            val b = ((pa and 0xFF) * weightA + (pb and 0xFF) * weightB) ushr 8
                            outPix[dstRow + dstX] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                        }
                    }

                    bx += blockSize
                }
                by += blockSize
            }

            Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).apply {
                setPixels(outPix, 0, width, 0, 0, width, height)
            }
        }
}
