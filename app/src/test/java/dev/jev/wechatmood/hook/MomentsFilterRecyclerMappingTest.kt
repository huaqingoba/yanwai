package dev.jev.wechatmood.hook

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MomentsFilterRecyclerMappingTest {
    private val alice = MomentsAuthor("wx_alice", "Alice")
    private val bob = MomentsAuthor("wx_bob", "Bob")

    @Test
    fun noHeaderMapsOnlyMatchingDataAndKeepsFooterAtItsSourcePosition() {
        val data = listOf(
            MomentsFeedItem("one", bob, "Bob post", 100L),
            MomentsFeedItem("two", alice, "Alice post", 200L),
            MomentsFeedItem("three", bob, "Another Bob post", 300L),
        )
        val mapping = MomentsFilterRecyclerMapping.create(
            headerCount = 0,
            dataCount = data.size,
            footerCount = 1,
            dataItems = data,
            criteria = MomentsFilterCriteria(authors = setOf(alice.id)),
        )

        assertArrayEquals(intArrayOf(1), mapping.filteredDataIndices)
        assertEquals(2, mapping.filteredTotal)
        assertEquals(1, mapping.sourcePosition(0))
        assertEquals(3, mapping.sourcePosition(1))
        assertEquals(2, mapping.sourcePosition(2))
        assertNull(mapping.dataIndex(3))
    }

    @Test
    fun headerAndFooterStayInPlaceAroundTheFilteredDataSegment() {
        val data = listOf(
            MomentsFeedItem("one", bob, "Bob post", 100L),
            MomentsFeedItem("two", alice, "Alice post", 200L),
            MomentsFeedItem("three", bob, "Another Bob post", 300L),
        )
        val mapping = MomentsFilterRecyclerMapping.create(
            headerCount = 2,
            dataCount = data.size,
            footerCount = 2,
            dataItems = data,
            criteria = MomentsFilterCriteria(authors = setOf(alice.id)),
        )

        assertEquals(5, mapping.filteredTotal)
        assertEquals(0, mapping.sourcePosition(0))
        assertEquals(1, mapping.sourcePosition(1))
        assertEquals(3, mapping.sourcePosition(2))
        assertEquals(5, mapping.sourcePosition(3))
        assertEquals(6, mapping.sourcePosition(4))
        assertEquals(5, mapping.sourcePosition(5))
        assertNull(mapping.dataIndex(0))
        assertEquals(0, mapping.dataIndex(2))
        assertEquals(2, mapping.dataIndex(4))
        assertNull(mapping.dataIndex(5))
    }

    @Test
    fun inactiveMappingIsIdentityAndInvalidPositionsFallBackToIdentity() {
        val data = listOf(
            MomentsFeedItem("one", bob, "Bob post", 100L),
            MomentsFeedItem("two", alice, "Alice post", 200L),
        )
        val mapping = MomentsFilterRecyclerMapping.create(
            headerCount = 1,
            dataCount = data.size,
            footerCount = 1,
            dataItems = data,
            criteria = MomentsFilterCriteria(),
        )

        assertArrayEquals(intArrayOf(0, 1), mapping.filteredDataIndices)
        assertEquals(4, mapping.filteredTotal)
        assertEquals(listOf(0, 1, 2, 3), (0 until mapping.filteredTotal).map(mapping::sourcePosition))
        assertEquals(-1, mapping.sourcePosition(-1))
        assertEquals(4, mapping.sourcePosition(4))
        assertNull(mapping.dataIndex(3))
    }
}
