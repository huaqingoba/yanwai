package dev.jev.wechatmood.glass

import org.junit.Assert.assertEquals
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class GlassMaterialTest {
    @Test fun apiCapabilityFallbackMatchesAndroidRenderEffectAndRuntimeShaderTiers() {
        for (api in 28..30) {
            assertFalse(GlassMaterial.supportsBlur(api))
            assertFalse(GlassMaterial.supportsRefraction(api))
        }
        for (api in 31..32) {
            assertTrue(GlassMaterial.supportsBlur(api))
            assertFalse(GlassMaterial.supportsRefraction(api))
        }
        assertTrue(GlassMaterial.supportsBlur(33))
        assertTrue(GlassMaterial.supportsRefraction(33))
    }

    @Test fun captureResolutionHasSeparateWidthAndHeightLimitsWithoutUpscaling() {
        assertEquals(384, GlassMaterial.SCENE_EDGE)
        assertEquals(480, GlassMaterial.CAPTURE_WIDTH)
        assertEquals(960, GlassMaterial.CAPTURE_HEIGHT)
        assertEquals(480 to 240, GlassMaterial.captureSize(960f, 480f)?.let { it.width to it.height })
        assertEquals(480 to 480, GlassMaterial.captureSize(1440f, 1440f)?.let { it.width to it.height })
        assertEquals(480 to 934, GlassMaterial.captureSize(1440f, 2800f)?.let { it.width to it.height })
        assertEquals(437 to 960, GlassMaterial.captureSize(1440f, 3168f)?.let { it.width to it.height })
        assertEquals(247 to 960, GlassMaterial.captureSize(720f, 2800f)?.let { it.width to it.height })
        assertEquals(320 to 180, GlassMaterial.captureSize(320f, 180f)?.let { it.width to it.height })
        assertEquals(2 to 1, GlassMaterial.captureSize(2f, 1f)?.let { it.width to it.height })
        assertEquals(null, GlassMaterial.captureSize(0f, 200f))
        assertEquals(null, GlassMaterial.captureSize(Float.NaN, 200f))
        assertEquals(null, GlassMaterial.captureSize(200f, Float.POSITIVE_INFINITY))
    }

    @Test fun boxRadiusConvertsThreeDpSigmaFromScreenPixelsToEachTextureScale() {
        assertEquals(3f, GlassMaterial.BLUR_SIGMA_DP, 0f)
        val sigmaScreenPx = GlassMaterial.BLUR_SIGMA_DP * 3.5f
        assertEquals(10.5f, sigmaScreenPx, 0f)
        assertEquals(5, GlassBlur.radius(sigmaScreenPx, .5f))
        assertEquals(3, GlassBlur.radius(sigmaScreenPx, .25f))
        assertEquals(1, GlassBlur.radius(sigmaScreenPx, .125f))
        assertEquals(11, GlassBlur.radius(sigmaScreenPx, 1f))
        assertEquals(0, GlassBlur.radius(0f, .5f))
        assertEquals(48, GlassBlur.radius(1000f, 1f))
        for (density in listOf(1f, 2f, 3.5f)) for (scale in listOf(.125f, .25f, .5f, 1f)) {
            val sigma = GlassMaterial.BLUR_SIGMA_DP * density * scale
            val radius = GlassBlur.radius(GlassMaterial.BLUR_SIGMA_DP * density, scale)
            assertTrue("three box rounds reach the requested variance", radius * (radius + 1) >= sigma * sigma)
            assertTrue("the previous integer radius is insufficient", radius * (radius - 1) < sigma * sigma)
        }
    }

    @Test fun threeRunningSumBoxRoundsRemoveTextureScaleGrainWhileKeepingWideColorFields() {
        val width = 96; val height = 72
        val checker = IntArray(width * height) { index ->
            val x = index % width; val y = index / width
            if ((x + y) % 2 == 0) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        }
        val blurred = GlassBlur.pyramid(checker, width, height, radius = 8).first().pixels
        val center = blurred[36 * width + 48]
        assertTrue("checkerboard noise becomes a smooth neutral field", center in 0xFF7C7C7C.toInt()..0xFF838383.toInt())
        assertTrue(blurred.all { it ushr 24 == 255 })
        val split = IntArray(width * height) { if (it % width < width / 2) 0xFFC06040.toInt() else 0xFF4060C0.toInt() }
        val fields = GlassBlur.pyramid(split, width, height, radius = 8).first().pixels
        assertEquals(0xFFC06040.toInt(), fields[36 * width + 10])
        assertEquals(0xFF4060C0.toInt(), fields[36 * width + 85])
        assertTrue((fields[36 * width + 47] and 255) in 65..191)
    }

    @Test fun cornerRadiusIsClampedToTheMeasuredShapeAndColorMixKeepsAlpha() {
        assertEquals(12f, GlassMaterial.radius(80f, 24f, 18f))
        assertEquals(0f, GlassMaterial.radius(0f, 24f, 18f))
        assertEquals(0xFFBFBFBF.toInt(), GlassMaterial.mix(0xFF000000.toInt(), -1, .75f))
        assertEquals(0x40FFFFFF, GlassMaterial.alpha(0xFFFFFFFF.toInt(), .25f))
    }

    @Test fun auraColorMatrixUsesTheFixedPreBlurTransformAndPreservesPixelAlpha() {
        val source = intArrayOf(0x40334D80, 0xFFFFFFFF.toInt())
        AuraColorMatrix.applyInPlace(source)
        assertEquals(0x40000000, source[0] and -0x1000000)
        assertEquals(0xFFFFFFFF.toInt(), source[1])
        assertTrue(AuraColorMatrix.values.contentEquals(floatArrayOf(
            1.3935f, -.3575f, -.0360f, 0f, 0f,
            -.1065f, 1.1425f, -.0360f, 0f, 0f,
            -.1065f, -.3575f, 1.4640f, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        )))
    }

    @Test fun cornerProfileHasMatchingTangentAndCurvatureAtItsTwoBezierSegments() {
        val p1 = floatArrayOf(GlassMaterial.SHOULDER, 0f)
        val p2 = floatArrayOf(GlassMaterial.MID_CONTROL_X, GlassMaterial.MID_CONTROL_Y)
        val join = floatArrayOf(GlassMaterial.MID_X, GlassMaterial.MID_Y)
        val q1 = floatArrayOf(GlassMaterial.SECOND_CONTROL_X, GlassMaterial.SECOND_CONTROL_Y)
        val q2 = floatArrayOf(1f, GlassMaterial.SIDE_CONTROL)
        val incoming = floatArrayOf(join[0] - p2[0], join[1] - p2[1])
        val outgoing = floatArrayOf(q1[0] - join[0], q1[1] - join[1])
        assertEquals(incoming[0], outgoing[0], .00001f)
        assertEquals(incoming[1], outgoing[1], .00001f)
        fun curvature(v: FloatArray, a: FloatArray) = (v[0] * a[1] - v[1] * a[0]) /
            Math.pow((v[0] * v[0] + v[1] * v[1]).toDouble(), 1.5).toFloat()
        val incomingAcceleration = floatArrayOf(join[0] - 2 * p2[0] + p1[0], join[1] - 2 * p2[1] + p1[1])
        val outgoingAcceleration = floatArrayOf(q2[0] - 2 * q1[0] + join[0], q2[1] - 2 * q1[1] + join[1])
        assertEquals(curvature(incoming, incomingAcceleration), curvature(outgoing, outgoingAcceleration), .001f)
    }

    @Test fun pyramidIncludesOddEdgesAndBuildsBoundedBlurLevels() {
        val width = 5; val height = 3
        val source = IntArray(width * height) { index -> if (index == sourceLastIndex(width, height))
            0xFFFF0000.toInt() else 0xFF204060.toInt() }
        val levels = GlassBlur.pyramid(source, width, height, radius = 1)
        assertEquals(listOf(5 to 3, 3 to 2, 2 to 1), levels.map { it.width to it.height })
        assertNotEquals("the odd final pixel must contribute to the pyramid",
            levels[1].pixels[levels[1].pixels.lastIndex], 0xFF204060.toInt())
        assertTrue("blur retains fully opaque pixels", levels.all { level -> level.pixels.all { it ushr 24 == 255 } })
    }

    @Test fun pyramidBlursEachRawLevelAtItsOwnScreenScaleWithoutAccumulatingEarlierBlur() {
        fun step(width: Int, height: Int) = IntArray(width * height) {
            if (it % width < width / 2) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        }
        val source = step(720, 4)
        val original = source.copyOf()
        val widths = mutableListOf<Int>()
        val radii = mutableListOf<Int>()
        val levels = GlassBlur.pyramid(source, 720, 4) { width ->
            widths += width
            GlassBlur.radius(3f * 3.5f, width / 1440f).also { radii += it }
        }
        assertEquals(listOf(720, 360, 180), widths)
        assertEquals(listOf(5, 3, 1), radii)
        assertArrayEquals("published blur must not mutate capture pixels", original, source)
        levels.forEachIndexed { index, level ->
            val independentlyBlurred = GlassBlur.pyramid(step(level.width, level.height),
                level.width, level.height, radius = radii[index]).first()
            assertArrayEquals("level $index must have only its own three box rounds",
                independentlyBlurred.pixels, level.pixels)
        }
    }

    @Test fun drawableReusesGeometryAndShaderWorkOutsideItsPerFrameDrawPath() {
        val drawable = File("src/main/java/dev/jev/wechatmood/glass/LiquidGlassDrawable.kt").readText()
        val draw = drawable.substringAfter("override fun draw(canvas: Canvas)").substringBefore("override fun getOutline")
        assertFalse(draw.contains("Path()"))
        val backdropFrostCache = draw.substringAfter("if (backdropFrost == null)")
            .substringBefore("paint.shader = backdropFrost")
        assertTrue(backdropFrostCache.contains("LinearGradient("))
        val gradientCache = draw.substringAfter("if (gradient == null || changedGradientKey)")
            .substringBefore("paint.shader = gradient")
        assertTrue(gradientCache.contains("LinearGradient("))
        assertFalse(draw.contains("RuntimeShader("))
        assertFalse(draw.contains("Bitmap.createBitmap") || draw.contains("GlassBlur"))
        assertTrue(draw.contains("materialCache.needsGradient(gradientKey)"))
        assertTrue(draw.contains("if (gradient == null || changedGradientKey)"))

        val bounds = drawable.substringAfter("override fun onBoundsChange(bounds: Rect)").substringBefore("override fun isStateful")
        assertTrue(bounds.contains("GlassShape.build(path, box, radius)"))
        assertTrue(draw.contains("lens?.draw(canvas, box, paint, sampled, requireNotNull(frame).image"))
        assertTrue(draw.contains("val hasGlassBackdrop = hasBackdrop || gpuBackdrop != null || backdropExpected"))
        assertTrue(draw.contains("if (hasGlassBackdrop && liquidLens) drawInnerShadow(canvas)"))
        assertTrue(draw.contains("if (hasGlassBackdrop) visibleWashAlpha else maxOf(washAlpha, .94f)"))
        assertTrue(draw.contains("if (!decorationOnly && washAlpha == 0f && !liquidLens) return"))
        assertTrue(draw.contains("if (dark) .08f else .18f"))
        assertTrue(draw.contains("if (dark) .03f else .06f"))
        val sample = drawable.substringAfter("private fun sample()").substringBefore("override fun draw(canvas: Canvas)")
        assertTrue(sample.contains("if (gpuBackdrop != null) return null"))
        assertFalse(drawable.contains("class GlassRefraction"))
        assertTrue(sample.contains("return texture"))
        val edges = File("src/main/java/dev/jev/wechatmood/glass/GlassShape.kt").readText()
            .substringAfter("class GlassEdges")
        assertTrue(edges.contains("if (width != lastWidth || height != lastHeight || radius != lastRadius"))
        assertTrue(draw.contains("edgeAlpha * opacity / 255f"))
        assertTrue(draw.contains("if (dark) .22f else .55f"))
        assertTrue(draw.contains("if (dark) .08f else .30f"))
        assertTrue(draw.contains("edgeAlpha"))
    }

    @Test fun gpuBackdropKeepsLiquidGlassTintRimAndInnerShadowBeforeTheFirstGpuFrame() {
        val drawable = File("src/main/java/dev/jev/wechatmood/glass/LiquidGlassDrawable.kt").readText()
        val sample = drawable.substringAfter("private fun sample()").substringBefore("override fun draw(canvas: Canvas)")
        val draw = drawable.substringAfter("override fun draw(canvas: Canvas)").substringBefore("private fun drawInnerShadow")
        assertTrue(draw.contains("val hasGlassBackdrop = hasBackdrop || gpuBackdrop != null || backdropExpected"))
        assertTrue(draw.contains("if (hasGlassBackdrop && liquidLens) drawInnerShadow(canvas)"))
        assertTrue(draw.contains("liquid = liquidLens"))
        assertTrue(sample.indexOf("if (gpuBackdrop != null) return null") < sample.indexOf("val view = owner"))
        assertTrue(draw.indexOf("val washAlpha = GlassTintPolicy.washAlpha") < draw.indexOf("val sampled = if (gpuDrawn)"))
        val binding = File("src/main/java/dev/jev/wechatmood/glass/LiveGlassBackdropBinding.kt").readText()
        assertTrue(binding.contains("fun setSuspended(suspended: Boolean)"))
        val drawer = File("src/main/java/dev/jev/wechatmood/hook/ReplyDrawerView.kt").readText()
        assertTrue(drawer.contains("fun refreshBackdropVisibility()"))
        assertTrue(drawer.contains("cpuBackdrop = LiquidGlass.liveBackdrop(body, activity.window.decorView, glass, intervalMs = 600L)"))
    }

    @Test fun materialCacheKeyTracksOpacityAndRefreshClearsEveryDependentShader() {
        val cache = GlassMaterialCacheState()
        val key = GlassMaterialCacheState.GradientKey(0xFFF8FFFC.toInt(), true, .68f)
        assertTrue(cache.needsGradient(key))
        assertFalse(cache.needsGradient(key))
        assertTrue(cache.needsGradient(key.copy(tintAlpha = .24f)))
        cache.invalidate()
        assertTrue(cache.needsGradient(key))
        val drawable = File("src/main/java/dev/jev/wechatmood/glass/LiquidGlassDrawable.kt").readText()
        val invalidate = drawable.substringAfter("private fun invalidateMaterialCaches()").substringBefore("fun setBackdrop(")
        assertTrue(invalidate.contains("gradient = null"))
        assertTrue(invalidate.contains("backdropFrost = null"))
        assertTrue(invalidate.contains("innerShadow = null"))
        assertTrue(drawable.contains("gpuBackdrop?.refreshMaterial()"))
    }

    @Test fun liquidRimAndFifteenPercentShadowStayIndependentOfTintButRespectDrawableAlpha() {
        val drawable = File("src/main/java/dev/jev/wechatmood/glass/LiquidGlassDrawable.kt").readText()
        val draw = drawable.substringAfter("override fun draw(canvas: Canvas)").substringBefore("private fun drawInnerShadow")
        assertTrue(draw.indexOf("val washAlpha = GlassTintPolicy.washAlpha") < draw.indexOf("val sampled = if (gpuDrawn)"))
        assertTrue(draw.contains("GlassTintPolicy.highlightAlpha(material.highlightAmount(), minimumHighlightAlpha)"))
        assertTrue(draw.contains("edgeAlpha * opacity / 255f"))
        assertTrue(draw.contains("liquid = liquidLens"))
        val shadow = drawable.substringAfter("private fun drawInnerShadow").substringBefore("override fun getOutline")
        assertTrue(shadow.contains("minOf(24f * density, box.height() / 4f)"))
        assertTrue(shadow.contains("0x1C000000, Color.TRANSPARENT"))
        assertFalse(shadow.contains("highlight"))
        assertTrue(shadow.contains("paint.alpha = opacity"))
        assertFalse(shadow.contains("tintAlpha"))
        val edges = File("src/main/java/dev/jev/wechatmood/glass/GlassShape.kt").readText().substringAfter("class GlassEdges")
        assertTrue(edges.contains("liquid: Boolean = false"))
        assertTrue(edges.contains("liquid != lastLiquid"))
        assertTrue(edges.contains("lastLiquid = liquid"))
        assertTrue(edges.contains("intArrayOf(0x78FFFFFF, 0x20FFFFFF, 0x42FFFFFF)"))
        assertTrue(edges.contains("paint.strokeWidth = density * 2.4f"))
        assertTrue(edges.contains("paint.color = 0x1AFFFFFF"))
        assertTrue(edges.contains("((paint.color ushr 24) * alpha + .5f).toInt()"))
        assertTrue(edges.contains("if (!liquid)"))
    }

    @Test fun captureRasterIsFilteredBeforeTheWorkerBlurAndLiveBindingIsBounded() {
        val backdrop = File("src/main/java/dev/jev/wechatmood/glass/GlassBackdrop.kt").readText()
        assertTrue(backdrop.contains("fun snapshotAnalysisRoot(source: View, width: Int, height: Int,"))
        assertTrue(backdrop.contains("canvas.scale(width / area.width(), height / area.height())"))
        assertTrue(backdrop.contains("val rasterWidth = size.width"))
        assertTrue(backdrop.contains("val rasterHeight = size.height"))
        assertFalse(backdrop.contains("size.width * 2"))
        assertFalse(backdrop.contains("size.height * 2"))
        assertTrue(backdrop.contains("Bitmap.createScaledBitmap(bitmap, width, height, true)"))
        assertTrue(backdrop.contains("Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)"))
        assertTrue(backdrop.contains("fun prepare(): GlassBackdrop"))
        assertTrue(backdrop.contains("target.alpha = 0f"))
        assertTrue(backdrop.contains("val sigmaScreenPx = density * ModulePrefs.glassMaterial.blurSigmaDp()"))
        assertTrue(backdrop.contains("Capture(bitmap, area, size.width, size.height, sigmaScreenPx)"))
        assertTrue(backdrop.contains("GlassBackdrop.prepare(input, area, sigmaScreenPx)"))
        assertTrue(backdrop.contains("GlassBlur.radius(sigmaScreenPx, width / areaWidth)"))
        assertTrue(backdrop.contains("owner.resources.displayMetrics.density * ModulePrefs.glassMaterial.blurSigmaDp()"))
        val binding = File("src/main/java/dev/jev/wechatmood/glass/LiveGlassBackdropBinding.kt").readText()
        assertTrue(binding.contains("ArrayBlockingQueue<Runnable>(1)"))
        assertTrue(binding.contains("ThreadPoolExecutor(0, 1"))
        assertTrue(binding.contains("val sameWindow = target.windowToken != null && target.windowToken === source.windowToken"))
        assertTrue(binding.contains("GlassBackdrop.snapshotForLiveFallback(source, target, excludeTarget = sameWindow)"))
        assertTrue(binding.contains("handler.removeCallbacks(capture)"))
        assertTrue(binding.contains("removeOnGlobalLayoutListener(layoutListener)"))
        assertTrue(binding.contains("image.use { it.prepare() }"))
        assertTrue(binding.contains("CPU_SCROLL_IDLE_MS = 250L"))
        assertFalse(binding.contains("private val target: View"))
        assertFalse(binding.contains("private val source: View"))
        val views = File("src/main/java/dev/jev/wechatmood/glass/LiquidGlassViews.kt").readText()
        assertTrue(views.contains("fun liveBackdrop(target: View, source: View, drawable: LiquidGlassDrawable"))
        assertFalse(views.contains("private val liveBinding"))
        assertFalse(views.contains("private val liveTarget"))
        val drawer = File("src/main/java/dev/jev/wechatmood/hook/ReplyDrawerView.kt").readText()
        assertTrue(drawer.contains("LiquidGlass.liveBackdrop(body, activity.window.decorView, glass, intervalMs = 600L)"))
        assertTrue(drawer.contains("override fun onWindowVisibilityChanged(visibility: Int)"))
    }

    @Test fun snapshotAndRenderFailuresLogRateLimitedReasons() {
        val backdrop = File("src/main/java/dev/jev/wechatmood/glass/GlassBackdrop.kt").readText()
        assertTrue(backdrop.contains("FAILURE_LOG_INTERVAL_MS = 10_000L"))
        assertTrue(backdrop.contains("@Synchronized private fun logSnapshotFailure("))
        assertTrue(backdrop.contains("if (now - lastFailureLogAt < FAILURE_LOG_INTERVAL_MS) return"))
        assertTrue(backdrop.contains("MoodLog.w(\"GLASS_SNAPSHOT_FAILED stage="))
        assertTrue(backdrop.contains("error.javaClass.simpleName"))
        assertTrue(backdrop.contains("error.message"))
        assertTrue(backdrop.contains("logSnapshotFailure(\"snapshot\", error)"))
        assertTrue(backdrop.contains("logSnapshotFailure(\"render\", error)"))
        assertTrue(File("src/main/java/dev/jev/wechatmood/core/MoodLog.kt").readText()
            .contains("private const val TAG = \"WeChatMood\""))
    }

    @Test fun dialogWashOverrideLeavesTheSharedTransparencyPolicyUnchanged() {
        assertEquals(.144f, GlassTintPolicy.washAlpha(.8f, .82f), .0001f)
        assertEquals(.6f, GlassTintPolicy.washAlpha(.8f, .82f, .6f), 0f)
        assertEquals(0f, GlassTintPolicy.visibleWashAlpha(.6f, true, false), 0f)
        assertEquals(.6f, GlassTintPolicy.visibleWashAlpha(.6f, true, true), 0f)
    }

    @Test fun dialogHighlightMinimumOnlyRaisesTheLocalConfiguredHighlight() {
        assertEquals(.4f, GlassTintPolicy.highlightAlpha(.4f), 0f)
        assertEquals(.8f, GlassTintPolicy.highlightAlpha(0f, .8f), 0f)
        assertEquals(1f, GlassTintPolicy.highlightAlpha(1f, .8f), 0f)
    }

    @Test fun previewTintRespondsClearlyToTransparencyAndBackgroundOpacity() {
        val transparent = GlassMaterialPreviewPolicy.tintAlpha(
            dev.jev.wechatmood.core.GlassMaterialSettings(transparency = 0))
        val translucent = GlassMaterialPreviewPolicy.tintAlpha(
            dev.jev.wechatmood.core.GlassMaterialSettings(transparency = 100))
        assertTrue(transparent - translucent >= .3f)
        val noBackground = GlassMaterialPreviewPolicy.tintAlpha(
            dev.jev.wechatmood.core.GlassMaterialSettings(transparency = 0, backgroundOpacity = 0))
        val fullBackground = GlassMaterialPreviewPolicy.tintAlpha(
            dev.jev.wechatmood.core.GlassMaterialSettings(transparency = 0, backgroundOpacity = 100))
        assertTrue(fullBackground - noBackground >= .3f)
    }

    private fun sourceLastIndex(width: Int, height: Int) = width * height - 1
}
