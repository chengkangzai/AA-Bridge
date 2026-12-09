package dev.caraalink.link

/**
 * Whether phone mirroring (video) may be on the car screen. Only while the car itself says it is
 * parked: the Myvi head unit sends PXC 0x10460 {"drivingMode": 4113} when parked and 4112 when
 * driving (matched against drives on 2026-12-09). Unknown means driving. The phone's GPS speed
 * is a second check, in case a "driving" message is ever missed.
 */
object ParkGate {
    const val DRIVING_MODE_DRIVING = 4112
    const val DRIVING_MODE_PARKED = 4113

    /** About 7 km/h: above GPS jitter while standing still, below any real driving. */
    const val MAX_PARKED_SPEED_MPS = 2f

    fun parked(drivingMode: Int?, speedMps: Float?): Boolean =
        drivingMode == DRIVING_MODE_PARKED && (speedMps == null || speedMps < MAX_PARKED_SPEED_MPS)
}
