package dev.jev.wechatmood.hook

import com.tencent.mm.plugin.sns.ui.vp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MomentsUserAlbumRefreshTest {
    @Test fun knownAdapterTypeTakesPriorityOverUnrelatedDFieldAndLoadsOnce() {
        val adapter = vp()
        val wrong = ReloadAdapter()
        assertTrue(MomentsUserAlbumRefresh.refresh(TypedAlbum(adapter, wrong)))
        assertEquals(1, adapter.loads)
        assertEquals("", adapter.lastCursor)
        assertTrue(wrong.calls.isEmpty())
    }

    @Test fun inheritedDFieldUsesSingleStringReloadWithoutAlsoResettingOrNotifying() {
        val adapter = ReloadAdapter()
        assertTrue(MomentsUserAlbumRefresh.refresh(Album(adapter)))
        assertEquals(listOf("O:"), adapter.calls)
    }

    @Test fun absentStringReloadFallsBackToInheritedBooleanResetThenNotify() {
        val adapter = FallbackAdapter()
        assertTrue(MomentsUserAlbumRefresh.refresh(Album(adapter)))
        assertEquals(listOf("P:true", "notify"), adapter.calls)
    }

    @Test fun missingAdapterOrRefreshMethodsReturnFalseWithoutMutatingThePage() {
        val failures = mutableListOf<Throwable>()
        assertFalse(MomentsUserAlbumRefresh.refresh(Any(), failures::add))
        assertFalse(MomentsUserAlbumRefresh.refresh(Album(null), failures::add))
        assertFalse(MomentsUserAlbumRefresh.refresh(Album(Any()), failures::add))
        val adapter = ResetOnlyAdapter()
        assertFalse(MomentsUserAlbumRefresh.refresh(Album(adapter), failures::add))
        assertEquals(0, adapter.resets)
        assertEquals(4, failures.size)
    }

    @Test fun failedReloadReturnsFalseAndReportsFailureWithoutIssuingAnotherLoad() {
        val adapter = ThrowingAdapter()
        val failures = mutableListOf<Throwable>()
        assertFalse(MomentsUserAlbumRefresh.refresh(Album(adapter), failures::add))
        assertEquals(1, failures.size)
        assertEquals(listOf("O:"), adapter.calls)
    }

    private class TypedAlbum(private val renamed: vp, private val d: Any)
    private open class AlbumBase(private val d: Any?)
    private class Album(adapter: Any?) : AlbumBase(adapter)

    private open class ResetAdapter {
        val calls = mutableListOf<String>()
        fun P(reset: Boolean) { calls += "P:$reset" }
        fun notifyDataSetChanged() { calls += "notify" }
    }

    private class ReloadAdapter : ResetAdapter() {
        fun O(cursor: String) { calls += "O:$cursor" }
    }

    private class FallbackAdapter : ResetAdapter() {
        fun O(wrongType: Int) { error("wrong reload overload: $wrongType") }
        fun P(wrongType: String) { error("wrong reset overload: $wrongType") }
    }

    private class ResetOnlyAdapter {
        var resets = 0
        fun P(reset: Boolean) { if (reset) resets++ }
    }

    private class ThrowingAdapter : ResetAdapter() {
        fun O(cursor: String) {
            calls += "O:$cursor"
            error("cursor reload failed")
        }
    }
}
