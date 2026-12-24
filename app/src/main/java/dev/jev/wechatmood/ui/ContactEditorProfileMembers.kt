package dev.jev.wechatmood.ui

import dev.jev.wechatmood.memory.MemoryFact
import dev.jev.wechatmood.memory.ProfileSource
import dev.jev.wechatmood.memory.UnconfirmedProfileFact

private const val PROFILE_MEMBER_PREFIX = "群成员 · "

internal data class ProfileFactMember(val speaker: String, val name: String, val count: Int)

/** Exact captured speaker key, shared by profile facts and the local group role map. */
internal fun profileMemberMatches(speaker: String, selectedMember: String?): Boolean =
    selectedMember == null || speaker == selectedMember

internal fun profileMemberName(speaker: String): String? =
    if (speaker.startsWith(PROFILE_MEMBER_PREFIX)) {
        speaker.removePrefix(PROFILE_MEMBER_PREFIX).trim().ifBlank { "未知成员" }
    } else null

private fun profileMemberDisplay(fact: MemoryFact): String = profileMemberName(fact.speaker)?.let { id ->
    fact.memberName.takeIf(String::isNotBlank)?.let { "$it · $id" } ?: id
}.orEmpty()

internal fun profileFactMembers(facts: List<MemoryFact>): List<ProfileFactMember> =
    sortProfileFacts(facts).filter { profileMemberName(it.speaker) != null }
        .groupBy { it.speaker }
        .map { (speaker, memberFacts) -> ProfileFactMember(speaker,
            memberFacts.firstNotNullOfOrNull { profileMemberDisplay(it).takeIf(String::isNotBlank) }
                ?: requireNotNull(profileMemberName(speaker)), memberFacts.size) }

internal fun profileFactDisplayTopic(fact: MemoryFact, member: String? = null): String =
    if (profileMemberName(fact.speaker) != null && member != fact.speaker) {
        "${profileFactTopic(fact)}（群成员 · ${profileMemberDisplay(fact)}）"
    } else profileFactTopic(fact)

/** Candidates save source IDs, not a subject. Missing/ambiguous attribution must remain reviewable. */
internal data class ProfileCandidateMembers(val speakers: Set<String>, val incomplete: Boolean) {
    fun matches(member: String?): Boolean =
        member == null || incomplete || speakers.isEmpty() || member in speakers

    val label: String get() = if (speakers.isEmpty()) "成员待核对（依据中未找到明确成员）" else {
        val names = speakers.mapNotNull(::profileMemberName).joinToString("、")
        "依据成员：$names" + if (incomplete || speakers.size > 1) " · 归属待核对" else ""
    }
}

internal fun profileCandidateMembers(
    candidate: UnconfirmedProfileFact,
    sources: List<ProfileSource>,
): ProfileCandidateMembers {
    val byId = sources.associateBy { it.id }
    val speakers = linkedSetOf<String>()
    var incomplete = candidate.sourceIds.isEmpty()
    var otherSubjectSource = false
    for (id in candidate.sourceIds.sorted()) {
        val speaker = byId[id]?.speaker.orEmpty()
        val member = profileMemberName(speaker)
        when {
            id <= 0 -> incomplete = true
            speaker == "我" || speaker == "对方" -> otherSubjectSource = true
            member != null && member !in setOf("未知", "未知成员", "对方（群成员未知）") -> speakers.add(speaker)
            else -> incomplete = true
        }
    }
    if (speakers.isNotEmpty() && otherSubjectSource) incomplete = true
    return ProfileCandidateMembers(speakers, incomplete)
}
