package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test

class ChatAntiRecallPolicyTest {
    private val xml = "<sysmsg type=\"revokemsg\"><revokemsg/></sysmsg>"

    @Test fun decideRequiresCurrentParserType() {
        assertEquals(ChatAntiRecallPolicy.Decision.RECORD,
            ChatAntiRecallPolicy.decide("sysmsg", xml, "revokemsg", false, true, false))
        assertEquals(ChatAntiRecallPolicy.Decision.IGNORE,
            ChatAntiRecallPolicy.decide("sysmsg", xml, null, false, true, false))
        assertEquals(ChatAntiRecallPolicy.Decision.IGNORE,
            ChatAntiRecallPolicy.decide("message", xml, "revokemsg", false, true, false))
        assertEquals(ChatAntiRecallPolicy.Decision.IGNORE,
            ChatAntiRecallPolicy.decide("sysmsg", "<sysmsg/>", "revokemsg", false, true, false))
        assertEquals(ChatAntiRecallPolicy.Decision.IGNORE,
            ChatAntiRecallPolicy.decide("sysmsg", xml, "revokemsg", false, false, false))
    }

    @Test fun outgoingAndIncomingDecisionsRespectTheirSwitch() {
        assertEquals(ChatAntiRecallPolicy.Decision.SKIP_SELF,
            ChatAntiRecallPolicy.decide("sysmsg", xml, "revokemsg", true, true, false))
        assertEquals(ChatAntiRecallPolicy.Decision.RECORD,
            ChatAntiRecallPolicy.decide("sysmsg", xml, "revokemsg", true, true, true))
        assertEquals(ChatAntiRecallPolicy.Decision.RECORD,
            ChatAntiRecallPolicy.decide("sysmsg", xml, "revokemsg", false, true, false))
    }

    @Test fun keysRoundTripAndRecordsHaveSetSemantics() {
        val key = ChatAntiRecallPolicy.encodeKey("room@chatroom", 42L)
        assertEquals("room@chatroom" to 42L, ChatAntiRecallPolicy.parseKey(key))
        val records = ChatAntiRecallRecords()
        assertTrue(records.add("room@chatroom", 42L))
        assertFalse(records.add("room@chatroom", 42L))
        assertTrue(records.contains("room@chatroom", 42L))
        assertFalse(records.contains("room@chatroom", 43L))
    }

    @Test fun badgePositionMirrorsAroundBubbleAndClampsToRow() {
        assertEquals(154f to 72f, ChatAntiRecallPolicy.badgePosition(400, 120, 100, 150, 100, 28, 28, 4, false))
        assertEquals(68f to 72f, ChatAntiRecallPolicy.badgePosition(400, 120, 100, 150, 100, 28, 28, 4, true))
        assertEquals(72f to 0f, ChatAntiRecallPolicy.badgePosition(100, 50, -30, 140, -5, 28, 28, 4, false))
        assertEquals(0f to 0f, ChatAntiRecallPolicy.badgePosition(0, 0, 0, 0, 0, 28, 28, 4, true))
    }
}
