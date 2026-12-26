package dev.caraalink.link

import dev.caraalink.link.CallButton.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AppCallListenerTest {
    private fun pick(vararg titles: String) = AppCallListener.pickCallAction(titles.toList())

    @Test fun ringingCallPressesAnswerEvenWhenDeclineComesFirst() =
        assertEquals(Action.ANSWER to 1, pick("Decline", "Answer"))

    @Test fun activeTelegramCallPressesHangUp() =
        assertEquals(Action.HANG_UP to 0, pick("Hang up"))

    @Test fun activeWhatsAppCallPressesEndCall() =
        assertEquals(Action.HANG_UP to 1, pick("Mute", "End call"))

    @Test fun chineseButtonsWork() =
        assertEquals(Action.ANSWER to 0, pick("接听", "拒绝"))

    @Test fun endIsAWholeWordNotPartOfSend() =
        assertNull(pick("Send message", "Speaker"))

    @Test fun nothingCallLikeMeansNoPress() =
        assertNull(pick("Mute", "Speaker"))
}
