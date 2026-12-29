package io.github.haseebicious.kinconsole.protocol

import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure aspect-ratio-preserving display scaler aligned to multiples of 16
 * so hardware H.265/H.264 MediaCodec encoders and WebRTC SurfaceTextureHelper
 * always match VirtualDisplay dimensions pixel-for-pixel in both portrait and landscape.
 */
data class ScaledSize(val width: Int, val height: Int)

object DisplayScaleMath {
    fun computeAlignedSize(
        displayWidth: Int,
        displayHeight: Int,
        maxShortEdge: Int,
    ): ScaledSize {
        val rawW = displayWidth.coerceAtLeast(320)
        val rawH = displayHeight.coerceAtLeast(320)
        val shortEdge = min(rawW, rawH)
        val targetShort = maxShortEdge.coerceIn(360, 1080)
        val scale = if (shortEdge > targetShort) targetShort.toFloat() / shortEdge.toFloat() else 1f
        val alignedW = ((rawW * scale).roundToInt() / 16).coerceAtLeast(20) * 16
        val alignedH = ((rawH * scale).roundToInt() / 16).coerceAtLeast(20) * 16
        return ScaledSize(alignedW, alignedH)
    }
}
