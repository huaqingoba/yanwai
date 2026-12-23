package dev.jev.wechatmood.glass

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Regression policy for the RenderNode cycle caused by recording an ancestor subtree. */
class GpuGlassDescendantGuardTest {
    private fun source(path: String) = File("src/main/java/dev/jev/wechatmood/$path").readText()

    @Test fun parentChainIdentityPolicyIncludesTheSourceItself() {
        class Node(var parent: Node? = null)
        val source = Node()
        val middle = Node(source)
        val target = Node(middle)

        assertTrue(isInAncestorChain(target, source) { it.parent })
        assertTrue(isInAncestorChain(source, source) { it.parent })
        assertFalse(isInAncestorChain(target, Node()) { it.parent })
    }

    @Test fun gpuBackendGuardWalksParentsBeforeCreatingOrRecordingAndDisablesTheNode() {
        val gpu = source("glass/GpuGlassBackdrop.kt")
        val policy = gpu.substringAfter("internal fun isDescendant(")
            .substringBefore("/** Local RenderNode backdrop")
        assertTrue(policy.contains("isInAncestorChain(target, source) { it.parent as? View }"))
        val chain = gpu.substringAfter("internal fun <T : Any> isInAncestorChain(")
            .substringBefore("internal fun isDescendant(")
        assertTrue(chain.contains("while (ancestor != null)"))
        assertTrue(chain.contains("if (ancestor === source) return true"))
        assertTrue(chain.contains("ancestor = parent(ancestor)"))

        val attach = gpu.substringAfter("fun attach()")
            .substringBefore("override fun close()")
        assertTrue(attach.indexOf("isDescendant(target, source)") < attach.indexOf("backend = Api31Backend"))

        val visibility = gpu.substringAfter("fun updateVisibility()")
            .substringBefore("fun isGpuAvailable()")
        assertTrue(visibility.indexOf("isDescendant(target, source)") < visibility.indexOf("\n        registerObservers()"))

        val disable = gpu.substringAfter("private fun disableForFallback")
            .substringBefore("private fun registerObservers")
        assertTrue(disable.contains("backend?.close()"))
        assertTrue(disable.contains("backend = null"))
        assertTrue(disable.contains("notifyFallback(reason)"))

        val record = gpu.substringAfter("private fun recordSource(")
            .substringBefore("private fun geometry(")
        assertTrue(record.contains("disableForFallback(\"target-in-source\")"))
        assertTrue(record.indexOf("disableForFallback(\"target-in-source\")") < record.indexOf("recording = true"))
    }

    @Test fun excludeTargetCannotBypassAnyTargetInSourceGuard() {
        val gpu = source("glass/GpuGlassBackdrop.kt")
        val guardedSections = listOf(
            "fun attach()" to "override fun close()",
            "fun updateVisibility()" to "fun isGpuAvailable()",
            "fun isGpuAvailable()" to "private fun isVisibleReady()",
            "private fun isVisibleReady()" to "fun draw(canvas:",
            "private fun recordSource(" to "private fun withTargetExcluded(",
        )
        for ((start, end) in guardedSections) {
            assertTrue("missing entry point $start", gpu.contains(start))
            val body = gpu.substringAfter(start).substringBefore(end)
            assertTrue("$start must reject descendants unconditionally",
                body.contains("if (isDescendant(target, source))"))
            assertFalse("$start must ignore the exclusion flag when guarding RenderNode cycles",
                body.contains("excludeTarget"))
        }
        val request = gpu.substringAfter("fun requestRecord(").substringBefore("fun invalidate()")
        assertTrue(request.contains("if (isTargetInSource())"))
        val descendant = gpu.substringAfter("private fun isTargetInSource()").substringBefore("private fun disableForFallback")
        assertTrue(descendant.contains("return isDescendant(target, source)"))
        assertFalse(descendant.contains("excludeTarget"))
    }

    @Test fun analysisCardRejectsSameSourceSubtreeBeforeGpuConstructionAndUsesCpuCadence() {
        val capture = source("hook/AnalysisCardBackdropCapture.kt")
        val create = capture.substringAfter("private fun createGpuBackdrop")
            .substringBefore("private fun startCpuCapture")
        assertTrue(create.contains("isDescendant(target, root)"))
        assertTrue(create.contains("ANALYSIS_CARD_GPU mode=cpu reason=target-in-source"))
        assertTrue(create.indexOf("return null") < create.indexOf("GpuGlassBackdrop("))
        assertFalse(capture.contains("ANALYSIS_CARD_GPU mode=gpu"))
        assertTrue(capture.contains("if (gpuBackdrop == null) startCpuCapture()"))

        val view = source("hook/FrostedAnalysisView.kt")
        val draw = view.substringAfter("override fun draw(canvas: Canvas)")
            .substringBefore("private data class Snapshot")
        assertTrue(draw.contains("val gpuMode = backdropCapture?.isGpuMode() == true"))
        assertTrue(draw.contains("else if (!gpuMode && AnalysisCardBackdrop.drawsBackdrop"))
        assertTrue(draw.contains("lensShader.draw(canvas, bounds, paint, texture"))
    }

    @Test fun independentWindowSitesRetainCpuFallbackWhenTheGenericGuardRejectsThem() {
        val drawer = source("hook/ReplyDrawerView.kt")
        assertTrue(drawer.contains("LiquidGlass.gpuBackdrop("))
        assertTrue(drawer.contains("LiquidGlass.liveBackdrop(body, activity.window.decorView, glass"))
        val moments = source("hook/MomentsActionCard.kt")
        assertTrue(moments.contains("LiquidGlass.gpuBackdrop("))
        assertTrue(moments.contains("LiquidGlass.liveBackdrop(\n            popupDecor, activity.window.decorView, glass"))
        val factory = source("glass/LiquidGlassViews.kt")
        assertTrue(factory.contains("GpuGlassBackdrop("))
        assertTrue(factory.contains("onFallback?.invoke(\"effect-error\")"))
    }
}
