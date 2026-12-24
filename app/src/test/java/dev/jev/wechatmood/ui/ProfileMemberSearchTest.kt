package dev.jev.wechatmood.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileMemberSearchTest {
    private val lin = "群成员 · wxid_lin_123"
    private val zhou = "群成员 · wxid_zhou_456"
    private val names = mapOf(lin to "小林 · wxid_lin_123", zhou to "同事小周 · wxid_zhou_456")

    @Test fun emptyAndWhitespaceOnlyQueriesMatchWithEitherMode() {
        for (fuzzy in listOf(false, true)) for (query in listOf("", " \t\r\n\u00a0\u3000")) {
            assertTrue(profileMemberQueryMatches(query, null, "", fuzzy))
        }
    }

    @Test fun substringSearchIgnoresCaseAndWhitespaceInBothQueryAndName() {
        assertTrue(profileMemberQueryMatches(" a L I c E ", " A li\tce ", lin, false))
        assertTrue(profileMemberQueryMatches("小 \u3000林", " 小\t林 ", lin, false))
        assertTrue(profileMemberQueryMatches(" WX ID _ LI N ", null, lin, false))
    }

    @Test fun nicknameAndRemarkSubstringsMatchIndependentlyOfTheWxid() {
        assertTrue(profileMemberQueryMatches("小林", "同事小林", lin, false))
        assertTrue(profileMemberQueryMatches("同事", "同事小林", lin, false))
        assertFalse(profileMemberQueryMatches("小周", "小林", lin, false))
    }

    @Test fun nicknameAndWxidCanBeSearchedTogetherUsingTheDisplayLabel() {
        assertTrue(profileMemberQueryMatches("小林 · WXID_LIN", "小林", lin, false))
        assertTrue(profileMemberQueryMatches("同事小周 · wxid_zhou", names[zhou], zhou, false))
    }

    @Test fun wxidSubstringsAndTheEntireSpeakerLabelRemainSearchableWithoutANickname() {
        assertTrue(profileMemberQueryMatches("lin_12", null, lin, false))
        assertTrue(profileMemberQueryMatches("群成员 · WXID_LIN", null, lin, false))
        assertTrue(profileMemberQueryMatches("小林", null, "群成员 · 小林", false))
        assertFalse(profileMemberQueryMatches("missing", null, lin, false))
    }

    @Test fun fuzzySearchAcceptsOrderedSubsequencesWithGaps() {
        assertFalse(profileMemberQueryMatches("xid13", null, lin, false))
        assertTrue(profileMemberQueryMatches(" X I D 1 3 ", null, lin, true))
        assertFalse(profileMemberQueryMatches("Ae", "Alice", lin, false))
        assertTrue(profileMemberQueryMatches("Ae", "Alice", lin, true))
    }

    @Test fun chineseSubsequencesMatchOnlyWhenFuzzyIsEnabled() {
        assertFalse(profileMemberQueryMatches("小林", "小树林", lin, false))
        assertTrue(profileMemberQueryMatches("小 林", "小 树 林", lin, true))
        assertFalse(profileMemberQueryMatches("林小", "小树林", lin, true))
    }

    @Test fun fuzzySearchPreservesOrderAndRequiresEveryRepeatedCharacter() {
        assertFalse(profileMemberQueryMatches("31", null, lin, true))
        assertFalse(profileMemberQueryMatches("aa", "ab", lin, true))
        assertTrue(profileMemberQueryMatches("aaa", "ababa", lin, true))
        assertFalse(profileMemberQueryMatches("aaaa", "ababa", lin, true))
        assertFalse(profileMemberQueryMatches("anything", null, "", true))
    }

    @Test fun pendingCandidatesMatchAnyKnownSourceMemberByNicknameOrWxid() {
        val candidate = ProfileCandidateMembers(setOf(lin, zhou), incomplete = false)
        assertTrue(candidate.matches(null, "小林", memberNames = names))
        assertTrue(candidate.matches(null, "同事小周", memberNames = names))
        assertTrue(candidate.matches(null, "ZHOU_45", memberNames = names))
        assertFalse(candidate.matches(null, "不存在", memberNames = names))
    }

    @Test fun pendingCandidateMemberSelectionAndQueryAreCombinedWithAnd() {
        val candidate = ProfileCandidateMembers(setOf(lin), incomplete = false)
        assertTrue(candidate.matches(lin, "小林", memberNames = names))
        assertFalse(candidate.matches(zhou, "小林", memberNames = names))
        assertFalse(candidate.matches(lin, "小周", memberNames = names))
    }

    @Test fun pendingCandidatesUseTheSameFuzzyRule() {
        val candidate = ProfileCandidateMembers(setOf(zhou), incomplete = false)
        assertFalse(candidate.matches(null, "同周", memberNames = names))
        assertTrue(candidate.matches(null, "同周", fuzzy = true, memberNames = names))
        assertFalse(candidate.matches(null, "周同", fuzzy = true, memberNames = names))
    }

    @Test fun uncertainCandidatesStayReviewableButDoNotBypassANonemptySearch() {
        val unknown = ProfileCandidateMembers(emptySet(), incomplete = true)
        assertTrue(unknown.matches(lin))
        assertTrue(unknown.matches(lin, " \t ", memberNames = names))
        assertFalse(unknown.matches(lin, "小林", memberNames = names))
        val partial = ProfileCandidateMembers(setOf(lin), incomplete = true)
        assertTrue(partial.matches(zhou, "小林", memberNames = names))
        assertFalse(partial.matches(zhou, "小周", memberNames = names))
    }
}
