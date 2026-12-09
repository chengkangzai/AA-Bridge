package dev.caraalink.link

import android.content.Context
import dev.caraalink.diagnostics.DiagnosticLogger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`

/**
 * The car's PXC requests must each get a cmd+1 reply. An unanswered car key
 * (0x10350) makes the head unit reset USB ~10 s later, which looked like an
 * Android Auto crash after every voice-button press.
 */
class PxcChannelTest {

    private lateinit var channel: PxcChannel
    private lateinit var stream: FakeStream
    private val keys = mutableListOf<Pair<Int, Int>>()
    private val modes = mutableListOf<Int>()

    @Before
    fun setUp() {
        val context = mock(Context::class.java)
        `when`(context.getExternalFilesDir(null)).thenReturn(createTempDir())
        channel = PxcChannel(DiagnosticLogger(context, "test"), onClientInfo = {}, onCarKey = { c, t -> keys += c to t }, onDrivingMode = { modes += it })
        stream = FakeStream()
        channel.onOpen(stream)
        channel.onData(stream, head(0x10000, ByteArray(0))) // C2P channel open
        stream.written.clear()
    }

    @Test
    fun `car key is acknowledged and forwarded`() {
        channel.onData(stream, head(PxcChannel.CAR_KEY, """{ "code" : 4144, "type" : 2 }""".toByteArray()))

        assertEquals(listOf(PxcChannel.CAR_KEY_VOICE to 2), keys)
        assertEquals(1, stream.written.size)
        assertEquals(PxcChannel.CAR_KEY + 1, cmdOf(stream.written[0]))
    }

    @Test
    fun `malformed car key is still acknowledged`() {
        channel.onData(stream, head(PxcChannel.CAR_KEY, "not json".toByteArray()))

        assertEquals(emptyList<Pair<Int, Int>>(), keys)
        assertEquals(PxcChannel.CAR_KEY + 1, cmdOf(stream.written.single()))
    }

    @Test
    fun `driving mode is reported and acknowledged`() {
        channel.onData(stream, head(PxcChannel.CAR_STATUS, """{ "drivingMode" : 4113 }""".toByteArray()))

        assertEquals(listOf(ParkGate.DRIVING_MODE_PARKED), modes)
        assertEquals(PxcChannel.CAR_STATUS + 1, cmdOf(stream.written.single()))
    }

    @Test
    fun `other car status is acknowledged without a driving mode`() {
        channel.onData(stream, head(PxcChannel.CAR_STATUS, """{ "bluetooth" : 4130 }""".toByteArray()))

        assertEquals(emptyList<Int>(), modes)
        assertEquals(PxcChannel.CAR_STATUS + 1, cmdOf(stream.written.single()))
    }

    private fun cmdOf(b: ByteArray) = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).getInt(0)

    private fun head(cmd: Int, body: ByteArray): ByteArray {
        val total = 16 + body.size
        return ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cmd).putInt(total).putInt(cmd xor total).putInt(0).put(body).array()
    }
}
