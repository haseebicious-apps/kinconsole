package io.github.haseebicious.kinconsole.protocol

import org.junit.Assert.assertEquals
import org.junit.Test

class CodecPreferenceTest {

    @Test
    fun prioritizesH265AheadOfH264AndFallsBackCleanly() {
        val fullCodecs = listOf(
            VideoCodecDescriptor("VP8"),
            VideoCodecDescriptor("H264", mapOf("profile-level-id" to "42e01f")),
            VideoCodecDescriptor("H265"),
            VideoCodecDescriptor("H264", mapOf("profile-level-id" to "640c1f")),
            VideoCodecDescriptor("VP9"),
        )

        val prioritized = CodecPreferences.prioritize(fullCodecs, preferredCodec = "H265")
        assertEquals("H265", prioritized[0].normalizedName)
        assertEquals("H264", prioritized[1].normalizedName)
        assertEquals("640c1f", prioritized[1].params["profile-level-id"]) // High profile before Baseline
        assertEquals("H264", prioritized[2].normalizedName)
        assertEquals("42e01f", prioritized[2].params["profile-level-id"])

        // Graceful fallback when H.265 is absent (e.g. Firefox desktop)
        val firefoxCodecs = listOf(
            VideoCodecDescriptor("VP8"),
            VideoCodecDescriptor("H264", mapOf("profile-level-id" to "42e01f")),
            VideoCodecDescriptor("VP9"),
        )
        val fallback = CodecPreferences.prioritize(firefoxCodecs, preferredCodec = "H265")
        assertEquals("H264", fallback.first().normalizedName)
    }
}
