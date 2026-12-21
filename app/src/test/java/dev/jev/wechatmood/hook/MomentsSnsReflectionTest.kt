package dev.jev.wechatmood.hook

import com.tencent.mm.plugin.sns.storage.SnsInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class MomentsSnsReflectionTest {
    @Test fun extractsSnsInfoThroughObfuscatedNestedWrappers() {
        val item = MomentsSnsReflectionFixtures.nested(SnsInfo("sns-11", "wxid-alice"))
        val post = MomentsSnsReflection.extract(item)

        assertEquals("sns-11", post?.snsId)
        assertEquals("wxid-alice", post?.author?.id)
    }

    @Test fun unwrapsAnExplicitGetSnsInfoAccessor() {
        val item = MomentsSnsReflectionFixtures.viaGetter(SnsInfo("sns-12", "wxid-bob"))
        val post = MomentsSnsReflection.extract(item)

        assertEquals("sns-12", post?.snsId)
        assertEquals("wxid-bob", post?.author?.id)
    }

    @Test fun resolvesImproveAdapterPrivateDataThroughInfoMethodAndLazySnsInfo() {
        val snsInfo = SnsInfo("sns-13", "wxid-carol")
        val adapter = ImproveAdapterFixture(
            listOf(lk4.b(jk4.p(lazyOf(snsInfo))))
        )
        val binding = FilterBinding(adapter, { MomentsFilterCriteria() }, {})

        binding.filteredCount(adapter.getItemCount())
        val snapshot = binding.snapshot()

        assertEquals(1, snapshot.authors.size)
        assertEquals("wxid-carol", snapshot.authors.single().id)
        assertEquals("sns-13", snapshot.loadedPosts.single().snsId)
        assertEquals(0, snapshot.unresolvedCount)
    }

    private class ImproveAdapterFixture(private val data: List<Any>) {
        fun getItemCount(): Int = data.size
    }
}
