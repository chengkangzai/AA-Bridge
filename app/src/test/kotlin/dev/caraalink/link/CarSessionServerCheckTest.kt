package dev.caraalink.link

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException

class CarSessionServerCheckTest {

    // Bind the stand-in server to loopback, like the check does: on macOS (BSD sockets) a
    // 127.0.0.1 bind is allowed next to a wildcard listener, so a wildcard server would
    // only be detected on Linux/Android and the test would fail on a Mac.
    @Test
    fun `detects a listening server without connecting to it`() {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            assertTrue(CarSession.isListening(server.localPort))

            server.soTimeout = 300
            val connected = try { server.accept().close(); true } catch (e: SocketTimeoutException) { false }
            assertFalse("the check must not use up AA's one connection slot", connected)
        }
    }

    @Test
    fun `free port is not listening`() {
        val port = ServerSocket(0).use { it.localPort }
        assertFalse(CarSession.isListening(port))
    }
}
