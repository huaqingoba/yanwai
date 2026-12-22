package dev.jev.wechatmood.hook

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MessageCardTextTest {
    private fun app(type: String, title: String) =
        "<msg><appmsg><title>$title</title><type>$type</type></appmsg></msg>"

    @Test fun videosCallsAndStickersHaveShortSafePlaceholders() {
        assertEquals("[\u89c6\u9891] 12\u79d2", MessageCardText.descriptiveText(43,
            "<msg><videomsg length=\"12345\" playlength=\"12\" /></msg>"))
        assertEquals("[\u89c6\u9891]", MessageCardText.descriptiveText(43, "<msg><videomsg /></msg>"))
        assertEquals("[\u89c6\u9891]", MessageCardText.descriptiveText(43, "<msg><videomsg></msg"))
        assertEquals("[\u77ed\u89c6\u9891] 8\u79d2", MessageCardText.descriptiveText(62,
            "<msg><videomsg playlength=\"8\" /></msg>"))
        assertEquals("[\u77ed\u89c6\u9891]", MessageCardText.descriptiveText(62, "bad xml"))
        assertEquals("[\u97f3\u89c6\u9891\u901a\u8bdd]", MessageCardText.descriptiveText(50, ""))
        assertEquals("[\u8868\u60c5]", MessageCardText.descriptiveText(47, "<emoji token='private'/>"))
    }

    @Test fun contactsUseOnlyTheNicknameAndHandleMissingOrMalformedXml() {
        val name = "\u5c0f\u738b"
        assertEquals("[\u540d\u7247] $name", MessageCardText.descriptiveText(42,
            "<msg username=\"wxid_private\" nickname=\"$name\" />"))
        assertEquals("[\u540d\u7247]", MessageCardText.descriptiveText(42, "<msg username='wxid_x' />"))
        assertEquals("[\u540d\u7247]", MessageCardText.descriptiveText(42, "<msg nickname='bad'></msg"))
    }

    @Test fun linksDecodeEntitiesKeepOnlySafeFieldsAndReduceUrlsToHosts() {
        val link = """<msg><appmsg><title>Tom &amp; Jerry</title><type>5</type>
            <des>meet &lt; Friday</des><url>https://www.example.com/path?token=private</url>
        </appmsg></msg>""".trimIndent()
        assertEquals("[\u94fe\u63a5] Tom & Jerry \u00b7 meet Friday \u00b7 www.example.com",
            MessageCardText.descriptiveText(49, link))
        assertEquals("[\u94fe\u63a5]", MessageCardText.descriptiveText(49, app("5", "")))
        assertFalse(MessageCardText.descriptiveText(49, link).orEmpty().contains("token"))
        assertFalse(MessageCardText.descriptiveText(49, link).orEmpty().contains("<msg>"))
        assertNull(MessageCardText.descriptiveText(49, app("57", "quoted reply")))
    }

    @Test fun filesMiniAppsAndUnknownCardsNeverExposeXmlOrOpaquePayloads() {
        val file = """<msg><appmsg><title>route.xlsx</title><type>6</type>
            <appattach><totallen>1536</totallen></appattach></appmsg></msg>"""
        assertEquals("[\u6587\u4ef6] route.xlsx \u00b7 1.5 KB", MessageCardText.descriptiveText(49, file))
        assertEquals("[\u6587\u4ef6]", MessageCardText.descriptiveText(49, app("6", "")))
        assertEquals("[\u5c0f\u7a0b\u5e8f] title", MessageCardText.descriptiveText(49, app("33", "title")))
        assertEquals("[\u5c0f\u7a0b\u5e8f] title", MessageCardText.descriptiveText(49, app("36", "title")))
        assertEquals("[\u5361\u7247\u6d88\u606f] title", MessageCardText.descriptiveText(49, app("62", "title")))
        assertEquals("[\u5361\u7247\u6d88\u606f]", MessageCardText.descriptiveText(49,
            "<msg><appmsg><type>5</type><type>33</type><title>title</title></appmsg></msg>"))
        assertEquals("[\u5361\u7247\u6d88\u606f]", MessageCardText.descriptiveText(49, "bad xml"))
        assertEquals("[\u5361\u7247\u6d88\u606f]", MessageCardText.descriptiveText(49, app("unknown", "")))
        assertNull(MessageCardText.descriptiveText(10000, "system event"))
        assertNull(MessageCardText.descriptiveText(10002, "revoke event"))
    }

    @Test fun externalEntitiesAndLongContentAreRejectedOrBounded() {
        val external = "<!DOCTYPE msg [<!ENTITY secret SYSTEM 'file:///private/path'>]>" + app("5", "&secret;")
        assertEquals("[\u5361\u7247\u6d88\u606f]", MessageCardText.descriptiveText(49, external))

        val longTitle = MessageCardText.descriptiveText(49, app("33", "x".repeat(500)))!!
        assertEquals(MessageCardText.MAX_LENGTH, longTitle.codePointCount(0, longTitle.length))
        assertFalse(longTitle.contains("<msg>"))
        assertFalse(longTitle.contains("<appmsg>"))
        assertTrue(MessageCardText.descriptiveText(49, app("33", "A&#32;B"))!!.contains("A B"))
        assertTrue(MessageCardText.descriptiveText(49, app("33", "Hello&#10;World"))!!.contains("Hello World"))
    }
}
