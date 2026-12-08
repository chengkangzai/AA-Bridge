package dev.caraalink.link

/** Annex-B H.264 helpers for passing Android Auto's stream through to the car. */
internal object H264 {
    enum class Kind { CONFIG, IDR, OTHER }

    /** SPS/PPS only (7/8) is CONFIG; anything with an IDR slice (5) is IDR; the rest OTHER. */
    fun kind(nal: ByteArray): Kind {
        var config = false
        var i = 0
        while (i < nal.size - 3) {
            if (nal[i] == 0.toByte() && nal[i + 1] == 0.toByte() &&
                (nal[i + 2] == 1.toByte() || (nal[i + 2] == 0.toByte() && nal[i + 3] == 1.toByte()))
            ) {
                val headerAt = if (nal[i + 2] == 1.toByte()) i + 3 else i + 4
                if (headerAt >= nal.size) break
                when (nal[headerAt].toInt() and 0x1F) {
                    5 -> return Kind.IDR
                    7, 8 -> config = true
                }
                i = headerAt
            } else {
                i++
            }
        }
        return if (config) Kind.CONFIG else Kind.OTHER
    }
}
