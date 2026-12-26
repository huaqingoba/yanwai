package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test

class ContactIdentityTest {
    @Test fun trimsEveryColumnAndPrefersWechatNicknameOverLocalRemark() {
        val identity = ContactIdentity.fromColumns("  合成微信昵称  ", " 合成备注 ", " demo_alias ")!!
        assertEquals(ContactIdentity("合成微信昵称", "合成备注", "demo_alias"), identity)
        assertEquals("合成微信昵称", identity.speakerName)
    }

    @Test fun fallsBackToRemarkOnlyWhenNicknameIsMissing() {
        assertEquals("合成备注", ContactIdentity.fromColumns(" ", " 合成备注 ", null)!!.speakerName)
        assertEquals("合成微信昵称", ContactIdentity.fromColumns("合成微信昵称", null, null)!!.speakerName)
    }

    @Test fun nullAndWhitespaceOnlyContactRowsAreUnavailable() {
        assertNull(ContactIdentity.fromColumns(null, null, null))
        assertNull(ContactIdentity.fromColumns(" ", "\n", "\t"))
    }

    @Test fun aliasOnlyRowsDoNotInventASpeakerName() {
        val identity = ContactIdentity.fromColumns(null, null, " demo_alias ")!!
        assertEquals("", identity.speakerName)
        assertEquals("demo_alias", identity.alias)
    }
}
