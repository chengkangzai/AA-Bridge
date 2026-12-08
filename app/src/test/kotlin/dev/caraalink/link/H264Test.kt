package dev.caraalink.link

import org.junit.Assert.assertEquals
import org.junit.Test

class H264Test {
    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test
    fun `AA codec config is CONFIG`() {
        // Real MEDIA_CODEC_CONFIG from AA 18.1 at 1280x720: SPS + PPS.
        assertEquals(H264.Kind.CONFIG, H264.kind(bytes("000000016742801FDA014016E9B8283028368509A80000000168CE06F2")))
    }

    @Test
    fun `IDR slice is IDR, even after SPS and PPS`() {
        assertEquals(H264.Kind.IDR, H264.kind(bytes("0000000165888400")))
        assertEquals(H264.Kind.IDR, H264.kind(bytes("00000001674280000000000168CE0000000165888400")))
    }

    @Test
    fun `P slice is OTHER, with 3 or 4 byte start codes`() {
        assertEquals(H264.Kind.OTHER, H264.kind(bytes("0000000141E2")))
        assertEquals(H264.Kind.OTHER, H264.kind(bytes("00000141E2")))
    }
}
