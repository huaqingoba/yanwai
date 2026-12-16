package dev.jev.wechatmood.ui

import dev.jev.wechatmood.memory.FactFreshness
import dev.jev.wechatmood.memory.MemoryFact
import dev.jev.wechatmood.memory.MemoryFreshness

internal data class ProfileFactGroup(val topic: String, val facts: List<MemoryFact>)

internal fun profileFactTopic(fact: MemoryFact): String = fact.topic.trim()

internal fun sortProfileFacts(facts: List<MemoryFact>): List<MemoryFact> =
    facts.sortedWith(compareByDescending<MemoryFact> { it.time }.thenByDescending { it.messageId })

internal fun profileFactGroups(facts: List<MemoryFact>): List<ProfileFactGroup> =
    sortProfileFacts(facts)
        .groupBy(::profileFactTopic)
        .map { (topic, groupedFacts) -> ProfileFactGroup(topic, groupedFacts) }

internal fun filterProfileFacts(
    facts: List<MemoryFact>,
    topic: String? = null,
    freshness: FactFreshness? = null,
    now: Long = System.currentTimeMillis(),
    member: String? = null,
): List<MemoryFact> = sortProfileFacts(facts.filter { fact ->
    (member == null || fact.speaker == member) &&
        (topic == null || profileFactTopic(fact) == topic) &&
        (freshness == null || MemoryFreshness.info(fact, now).state == freshness)
})
