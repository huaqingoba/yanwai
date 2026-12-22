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

    @Test fun decodesProtobufBodyWhenContentDescriptionAccessorIsMissing() {
        val item = MomentsSnsReflectionFixtures.contentOnlySnsInfo(birthdayContent())
        val post = MomentsSnsReflection.extract(item)

        assertEquals("+1岁", post?.body)
        assertEquals("sns_table_-123", post?.snsId)
        assertEquals("wxid_a", post?.author?.id)
    }

    @Test fun decodesProtobufBodyFromContentFieldWhenContentAccessorIsMissing() {
        val item = MomentsSnsReflectionFixtures.contentFieldOnlySnsInfo(birthdayContent())

        assertEquals("+1岁", MomentsSnsReflection.extract(item)?.body)
    }

    @Test fun blankContentDescriptionFallsBackToProtobufBody() {
        val item = MomentsSnsReflectionFixtures.snsInfoWithDescription("  \n ", birthdayContent())

        assertEquals("+1岁", MomentsSnsReflection.extract(item)?.body)
    }

    @Test fun nonblankContentDescriptionKeepsItsExistingPrecedence() {
        val item = MomentsSnsReflectionFixtures.snsInfoWithDescription(" wxid_a ", birthdayContent())

        assertEquals("wxid_a", MomentsSnsReflection.extract(item)?.body)
    }

    @Test fun undecodableContentKeepsAnEmptyBodyInsteadOfSearchablePlaceholderText() {
        val item = MomentsSnsReflectionFixtures.contentOnlySnsInfo(byteArrayOf(0xff.toByte()))

        assertEquals("", MomentsSnsReflection.extract(item)?.body)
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

    @Test fun segmentedAdapterKeepsHeadersAndFootersOutsideDataSnapshots() {
        val alice = MomentsAuthor("wxid-alice", "Alice")
        val adapter = SegmentedAdapterFixture(
            data = listOf(
                MomentsSnsReflectionFixtures.nested(SnsInfo("sns-bob", "wxid-bob")),
                MomentsSnsReflectionFixtures.nested(SnsInfo("sns-alice", alice.id)),
            ),
        )
        val binding = FilterBinding(adapter, { MomentsFilterCriteria(authors = setOf(alice.id)) }, {})

        assertEquals(3, binding.filteredCount(adapter.getItemCount()))
        val snapshot = binding.snapshot()

        assertEquals(4, snapshot.sourceCount)
        assertEquals(listOf("wxid-bob", "wxid-alice"), snapshot.authors.map(MomentsAuthor::id))
        assertEquals(0, snapshot.unresolvedCount)
        assertEquals(listOf("sns-bob", "sns-alice"), snapshot.loadedPosts.map(MomentsFeedItem::snsId))
        assertEquals(listOf("sns-alice"), snapshot.filteredPosts.map(MomentsFeedItem::snsId))
        assertEquals(0, binding.sourcePosition(0))
        assertEquals(2, binding.sourcePosition(1))
        assertEquals(3, binding.sourcePosition(2))
    }

    @Test fun segmentedAdapterCountsFallBackToHeaderFooterFieldsAndGetData() {
        val adapter = SegmentedFieldFallbackAdapterFixture(
            data = listOf(SnsInfo("sns-one", "wxid-one"), SnsInfo("sns-two", "wxid-two")),
        )
        val binding = FilterBinding(adapter, { MomentsFilterCriteria() }, {})

        assertEquals(4, binding.filteredCount(adapter.getItemCount()))
        assertEquals(2, binding.snapshot().loadedPosts.size)
        assertEquals(0, binding.sourcePosition(0))
        assertEquals(1, binding.sourcePosition(1))
        assertEquals(2, binding.sourcePosition(2))
        assertEquals(3, binding.sourcePosition(3))
    }

    private class ImproveAdapterFixture(private val data: List<Any>) {
        fun getItemCount(): Int = data.size
    }

    private fun birthdayContent(): ByteArray {
        val body = "+1岁".toByteArray(Charsets.UTF_8)
        return byteArrayOf(0, 0, 0, 0, 0x2a, body.size.toByte()) + body
    }

    private class SegmentedAdapterFixture(private val data: List<Any>) {
        private val f493601i = arrayListOf(Any())
        private val f493602m = arrayListOf(Any())

        fun m0(): Int = f493601i.size
        fun j0(): Int = f493602m.size
        fun F(): Int = data.size
        fun getData(): List<Any> = data
        fun getItemCount(): Int = m0() + F() + j0()
    }

    private class SegmentedFieldFallbackAdapterFixture(private val data: List<Any>) {
        private val f493601i = arrayListOf(Any())
        private val f493602m = arrayListOf(Any())

        fun getData(): List<Any> = data
        fun getItemCount(): Int = f493601i.size + data.size + f493602m.size
    }
}
