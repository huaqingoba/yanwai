package dev.jev.wechatmood.hook

import org.junit.Assert.*
import org.junit.Test

class SystemNoticeTextTest {
    @Test fun `revoke sysmsg and stored revoke keep the replacement wording and original type`() {
        val wire = """<sysmsg type="revokemsg"><revokemsg><newmsgid>123</newmsgid>
            <replacemsg><![CDATA["张三" 撤回了一条消息]]></replacemsg></revokemsg></sysmsg>"""
        assertEquals("[撤回] \"张三\" 撤回了一条消息", SystemNoticeText.descriptiveText(10002, wire))
        val stored = """<sysmsg type="revokemsgcontent"><revokemsgcontent>
            <link><reEditType>3</reEditType></link><text><![CDATA[你撤回了一条消息]]></text>
        </revokemsgcontent></sysmsg>"""
        assertEquals("[撤回] 你撤回了一条消息（原为图片）", SystemNoticeText.descriptiveText(285222674, stored))
        assertEquals("[撤回] 你撤回了一条消息", SystemNoticeText.descriptiveText(268445456, "你撤回了一条消息"))
    }

    @Test fun `pat sysmsg and stored pat records retain both users and suffix`() {
        val wire = """<sysmsg type="pat"><pat><fromusername>A</fromusername>
            <pattedusername>B</pattedusername><template>${'$'}{fromusername}拍了拍${'$'}{pattedusername}的肩膀</template></pat></sysmsg>"""
        assertEquals("[拍一拍] A 拍了拍 B 的肩膀", SystemNoticeText.descriptiveText(10000, wire))
        val stored = """<msg><appmsg><type>62</type><patMsg><chatUser>room@chatroom</chatUser>
            <records><record><fromUser>wxid_a</fromUser><pattedUser>wxid_b</pattedUser>
            <template>${'$'}{fromusername}拍了拍${'$'}{pattedusername}</template></record></records>
            </patMsg></appmsg></msg>"""
        assertEquals("[拍一拍] wxid_a 拍了拍 wxid_b", SystemNoticeText.descriptiveText(922746929, stored))
    }

    @Test fun `group prefix is removed and malformed or unrelated system text stays omitted`() {
        val grouped = MessageMetadata(10000, 0,
            "alice:\n<sysmsg type=\"pat\"><pat><fromusername>A</fromusername><pattedusername>B</pattedusername></pat></sysmsg>",
            "room@chatroom", 42)
        assertEquals("[拍一拍] A 拍了拍 B", grouped.incomingText())
        assertEquals("[拍一拍]", SystemNoticeText.descriptiveText(10000, "<sysmsg type='pat'>"))
        assertNull(SystemNoticeText.descriptiveText(10000, "12:30"))
        assertNull(SystemNoticeText.descriptiveText(10000, "<sysmsg type='other'><text>提示</text></sysmsg>"))
    }

    @Test fun `fallbacks are bounded and never expose xml`() {
        val long = "[撤回] " + "甲".repeat(300)
        val output = SystemNoticeText.descriptiveText(268445456, long)!!
        assertTrue(output.codePointCount(0, output.length) <= 120)
        assertFalse(output.contains("<"))
        assertEquals("[撤回了一条消息]", SystemNoticeText.descriptiveText(285222674, "bad xml"))
        assertEquals("[拍一拍]", SystemNoticeText.descriptiveText(922746929, "bad xml"))
    }
}
