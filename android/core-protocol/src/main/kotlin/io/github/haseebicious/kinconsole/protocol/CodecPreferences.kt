package io.github.haseebicious.kinconsole.protocol

/**
 * Pure codec preference ordering for Option 1 Dual-Codec WebRTC:
 * H.265 (HEVC) preferred first, H.264 (High then Baseline) fallback second,
 * followed by remaining video/auxiliary codecs.
 */
data class VideoCodecDescriptor(
    val name: String,
    val params: Map<String, String> = emptyMap(),
) {
    val normalizedName: String get() = name.trim().uppercase()
}

object CodecPreferences {

    fun prioritize(
        available: List<VideoCodecDescriptor>,
        preferredCodec: String = "H265",
    ): List<VideoCodecDescriptor> {
        val preferH265 = preferredCodec.equals("H265", ignoreCase = true) ||
            preferredCodec.equals("HEVC", ignoreCase = true)

        val h265 = available.filter { it.normalizedName == "H265" || it.normalizedName == "HEVC" }
        val h264 = available.filter { it.normalizedName == "H264" }
            .sortedByDescending { isHighProfileH264(it.params) }
        val others = available.filter {
            it.normalizedName != "H265" && it.normalizedName != "HEVC" && it.normalizedName != "H264"
        }

        return if (preferH265) {
            h265 + h264 + others
        } else {
            h264 + h265 + others
        }
    }

    fun selectPrimaryCodec(
        available: List<VideoCodecDescriptor>,
        preferredCodec: String = "H265",
    ): VideoCodecDescriptor? = prioritize(available, preferredCodec).firstOrNull()

    private fun isHighProfileH264(params: Map<String, String>): Boolean {
        val levelId = params["profile-level-id"]?.lowercase() ?: return false
        return levelId.startsWith("640c") || levelId.startsWith("6400")
    }
}
