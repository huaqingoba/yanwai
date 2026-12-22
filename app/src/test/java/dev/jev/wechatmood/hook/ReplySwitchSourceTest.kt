package dev.jev.wechatmood.hook

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReplySwitchSourceTest {
    private val root = File("src/main/java/dev/jev/wechatmood/hook")

    @Test fun hostControlsUseTheSharedSwitchInsteadOfHostThemeDependentConstructors() {
        val platformSwitch = Regex("""(?<![\w.])(?:android\.widget\.)?Switch\s*\(""")
        listOf("ReplyDrawerView", "HostUi", "MomentsScopeDialog").forEach { name ->
            val source = File(root, "$name.kt").readText()
            assertTrue("$name uses ReplySwitch", source.contains("ReplySwitch("))
            assertFalse("$name imports the old widget", source.contains("import android.widget.Switch"))
        }
        root.walkTopDown().filter { it.extension == "kt" && it.name != "ReplySwitch.kt" }.forEach { file ->
            assertFalse("${file.name} constructs a platform Switch", platformSwitch.containsMatchIn(file.readText()))
        }
    }

    @Test fun sharedSwitchOwnsMeasurementAndDrawingWithoutAllocatingInsideDraw() {
        val file = File(root, "ReplySwitch.kt")
        assertTrue(file.exists())
        val source = file.readText()
        assertTrue(source.contains("class ReplySwitch"))
        assertTrue(source.contains(": Switch(context)"))
        assertTrue(source.contains("override fun onMeasure"))
        assertTrue(source.contains("override fun onDraw"))
        assertTrue(source.contains("thumbDrawable = null"))
        assertTrue(source.contains("trackDrawable = null"))
        val draw = source.substringAfter("override fun onDraw").substringBefore("override fun setChecked")
        listOf("super.onDraw", "Paint(", "Path(", "Matrix(", "TextUtils.ellipsize", ".toString()").forEach {
            assertFalse("onDraw must not allocate or restore the old widget: $it", draw.contains(it))
        }
    }

    @Test fun compactCellsKeepTheirTagsDescriptionsAndMatchingFortyDpRowHeights() {
        val source = File(root, "ReplyDrawerView.kt").readText()
        val usage = source.substringAfter("private fun usageSwitches(").substringBefore("private val moreVisibleScopes")
        assertTrue(usage.contains("ReplySwitch(activity, theme, scope.label, compact = true)"))
        listOf("reply_${'$'}{trackKey}_usage", "reply_${'$'}{trackKey}_scope_${'$'}{scope.wire}",
            "more_${'$'}{trackKey}_usage_${'$'}{scope.wire}").forEach { tag ->
            assertTrue("tag $tag survives", usage.contains("tag = \"$tag\""))
        }
        assertTrue(usage.contains("contentDescription = \"${'$'}{trackLabel}用于${'$'}{scope.label}\""))
        assertTrue(usage.contains("row.addView(toggle, LinearLayout.LayoutParams(0, dp(40), 1f)"))
        assertTrue(usage.contains("container.addView(row, LinearLayout.LayoutParams(-1, dp(40))"))
        assertFalse(usage.contains("dp(38)") || usage.contains("thumbTintList") || usage.contains("trackTintList"))
    }
}
