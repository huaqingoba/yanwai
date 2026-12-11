package dev.jev.wechatmood.ui

import dev.jev.wechatmood.reply.ReplyRole
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class ReplyRoleManagerUiTest {
    private val personal = ReplyRole("role:" + "a".repeat(36), "Alice", "前同事，喜欢 Coffee", "1")
    private val contact = ReplyRole("contact:" + "b".repeat(64), "小林", "微信里保存的朋友", "2")
    private val records = listOf(personal, contact)

    @Test fun unloadedOrFailedSnapshotsCannotBecomeFirstUseEmptyContent() {
        assertNull(replyRoleListContent(null, ""))
        assertNull(replyRoleListContent(null, "小林"))
    }

    @Test fun confirmedEmptyLibraryHidesSearchAndExplainsWechatSync() {
        val content = requireNotNull(replyRoleListContent(emptyList(), ""))
        assertFalse(content.searchVisible)
        assertEquals("还没有角色，微信里保存的角色也会出现在这里", content.status)
        assertTrue(content.roles.isEmpty())
    }

    @Test fun deletingLastRoleUsesFirstUseContentEvenWithAnOldSearch() {
        assertEquals(replyRoleListContent(emptyList(), ""), replyRoleListContent(emptyList(), "旧关键词"))
    }

    @Test fun populatedLibraryKeepsSearchAndBothRoleOrigins() {
        val content = requireNotNull(replyRoleListContent(records, ""))
        assertTrue(content.searchVisible)
        assertEquals(records, content.roles)
        assertEquals("共 2 个角色", content.status)
    }

    @Test fun noMatchKeepsSearchAndGivesAnActionableClearInstruction() {
        val content = requireNotNull(replyRoleListContent(records, "无匹配内容"))
        assertTrue(content.searchVisible)
        assertTrue(content.roles.isEmpty())
        assertEquals("换个关键词，或清除搜索查看全部", content.status)
        assertEquals(records, requireNotNull(replyRoleListContent(records, "")).roles)
    }

    @Test fun searchesContinueToMatchNamesAndBackgroundsIgnoringCaseAndOuterWhitespace() {
        for (query in listOf(" alice ", " COFFEE ", "同事")) {
            assertEquals(listOf(personal), requireNotNull(replyRoleListContent(records, query)).roles)
        }
        assertEquals(listOf(contact), requireNotNull(replyRoleListContent(records, "微信")).roles)
        assertEquals(records, requireNotNull(replyRoleListContent(records, "   ")).roles)
    }

    @Test fun existingAddButtonImmediatelyFollowsStatusAndSearchRetainsClearIconAndTouchHeight() {
        val nodes = elements()
        val status = nodes.single { it.getAttribute("android:id") == "@+id/roleStatus" }
        val siblings = nodes.filter { it.parentNode === status.parentNode }
        val add = siblings[siblings.indexOf(status) + 1]
        assertEquals("@+id/addRole", add.getAttribute("android:id"))
        assertEquals(1, nodes.count { it.getAttribute("android:id") == "@+id/addRole" })
        val search = nodes.single { it.getAttribute("android:id") == "@+id/searchRoles" }
        val layout = search.parentNode as Element
        assertEquals("@+id/searchRolesLayout", layout.getAttribute("android:id"))
        assertEquals("clear_text", layout.getAttribute("app:endIconMode"))
        assertEquals("48dp", search.getAttribute("android:minHeight"))
        assertFalse(layout.getAttribute("android:visibility") == "gone")
        assertEquals("gone", nodes.single { it.getAttribute("android:id") == "@+id/editorCard" }.getAttribute("android:visibility"))
    }

    @Test fun loadingErrorRetryAndEditorEntryRetainTheirExistingActions() {
        val source = File("src/main/java/dev/jev/wechatmood/ui/ReplyRoleManagerUi.kt").readText()
        assertTrue(source.contains("binding.refreshRoles.setOnClickListener { onShown() }"))
        assertTrue(source.contains("binding.addRole.setOnClickListener { edit(null) }"))
        assertTrue(source.contains("binding.roleProgress.visibility = View.VISIBLE"))
        assertTrue(source.contains("finally { binding.roleProgress.visibility = View.GONE }"))
        assertTrue(source.contains("SettingsStatus.show(binding.roleStatus, \"读取失败，点击刷新重试。\", R.color.status_error)"))
        assertTrue(source.contains("binding.editorCard.visibility = View.VISIBLE"))
        assertTrue(source.contains("reveal(binding.editorCard)"))
        assertTrue(source.contains("binding.roleName.requestFocus()"))
    }

    private fun elements(): List<Element> {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/layout/role_manager.xml")).getElementsByTagName("*")
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }
}
