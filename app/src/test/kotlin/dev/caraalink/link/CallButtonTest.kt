package dev.caraalink.link

import dev.caraalink.link.CallButton.Action
import org.junit.Assert.assertEquals
import org.junit.Test

class CallButtonTest {
    @Test fun ringingAnswersEvenThoughTelecomAlsoReportsInCall() =
        assertEquals(Action.ANSWER, CallButton.decide(ringing = true, inCall = true))

    @Test fun activeCallHangsUp() =
        assertEquals(Action.HANG_UP, CallButton.decide(ringing = false, inCall = true))

    @Test fun noCallLeavesTheVoiceButtonToTheAssistant() =
        assertEquals(Action.NONE, CallButton.decide(ringing = false, inCall = false))
}
