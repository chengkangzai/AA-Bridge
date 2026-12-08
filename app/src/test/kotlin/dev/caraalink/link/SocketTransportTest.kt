package dev.caraalink.link

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SocketTransportTest {
    @Test
    fun acceptsOnlyTheWifiDirectInterface() {
        assertTrue(SocketTransport.acceptsInterface("p2p-wlan0-0", loopback = false))
        assertFalse(SocketTransport.acceptsInterface("wlan0", loopback = false))
        assertFalse(SocketTransport.acceptsInterface("lo", loopback = false))
        assertFalse(SocketTransport.acceptsInterface(null, loopback = false))
    }

    @Test
    fun deskTestAddsLoopbackOnly() {
        assertTrue(SocketTransport.acceptsInterface("lo", loopback = true))
        assertTrue(SocketTransport.acceptsInterface("p2p-wlan0-0", loopback = true))
        assertFalse(SocketTransport.acceptsInterface("wlan0", loopback = true))
        assertFalse(SocketTransport.acceptsInterface("lo", loopback = false))
    }
}
