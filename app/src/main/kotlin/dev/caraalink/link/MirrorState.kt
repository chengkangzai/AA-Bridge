package dev.caraalink.link

/** What the phone-side UI needs to know about the car screen mirror, published by [CarSession]. */
object MirrorState {
    /** The car reports parked and the phone isn't moving. */
    @Volatile var parked = false
    @Volatile var mirroring = false
}
