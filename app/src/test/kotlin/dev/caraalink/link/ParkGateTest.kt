package dev.caraalink.link

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ParkGateTest {

    @Test
    fun `parked car with no GPS fix allows mirroring`() {
        assertTrue(ParkGate.parked(ParkGate.DRIVING_MODE_PARKED, null))
    }

    @Test
    fun `parked car standing still allows mirroring`() {
        assertTrue(ParkGate.parked(ParkGate.DRIVING_MODE_PARKED, 0.4f))
    }

    @Test
    fun `driving car never allows mirroring`() {
        assertFalse(ParkGate.parked(ParkGate.DRIVING_MODE_DRIVING, 0f))
        assertFalse(ParkGate.parked(ParkGate.DRIVING_MODE_DRIVING, null))
    }

    @Test
    fun `no driving mode from the car yet counts as driving`() {
        assertFalse(ParkGate.parked(null, 0f))
    }

    @Test
    fun `unknown driving mode counts as driving`() {
        assertFalse(ParkGate.parked(0, 0f))
    }

    @Test
    fun `moving phone overrides a parked report`() {
        assertFalse(ParkGate.parked(ParkGate.DRIVING_MODE_PARKED, 5f))
        assertFalse(ParkGate.parked(ParkGate.DRIVING_MODE_PARKED, ParkGate.MAX_PARKED_SPEED_MPS))
    }
}
