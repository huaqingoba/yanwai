package dev.jev.wechatmood.hook

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WeChatDataToolsLayoutTest {
    @Test fun scrollRootHasExactlyOneDirectChildContainingNavigationAndContent() {
        val source = File("src/main/java/dev/jev/wechatmood/hook/WeChatDataToolsView.kt").readText()
        val initialization = source.substringAfter("    init {").substringBefore("    private fun input(")

        assertEquals(1, Regex("\\broot\\.addView\\(").findAll(source).count())
        assertTrue(initialization.contains("val outer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }"))
        assertTrue(initialization.contains("outer.addView(navigation)"))
        assertTrue(initialization.contains("outer.addView(container)"))
        assertTrue(initialization.contains("root.addView(outer)"))
    }
}
