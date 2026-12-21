package dev.jev.wechatmood.hook

internal data class MomentsContactLabel(
    val name: String,
    val contactCount: Int,
    val id: String = name,
)

internal data class MomentsContactLabelSnapshot(
    val labels: List<MomentsContactLabel>,
    val labelsByAuthor: Map<String, Set<String>>,
    val labelIdsByAuthor: Map<String, Set<String>>,
    val loaded: Boolean,
    val usedIdFallback: Boolean,
) {
    companion object {
        val EMPTY = MomentsContactLabelSnapshot(emptyList(), emptyMap(), emptyMap(), loaded = false, usedIdFallback = false)
    }
}

internal object MomentsContactLabelCache {
    @Volatile private var current = MomentsContactLabelSnapshot.EMPTY

    fun snapshot(): MomentsContactLabelSnapshot = current

    fun update(snapshot: MomentsContactLabelSnapshot) {
        current = snapshot
    }
}

internal object MomentsContactLabelResolver {
    fun parseLabel(idValue: Any?, nameValue: Any?): Pair<String, String>? {
        val id = when (idValue) {
            is Number -> idValue.toLong().toString()
            null -> ""
            else -> idValue.toString().trim()
        }
        val name = nameValue?.toString()?.trim().orEmpty()
        return (id to name).takeIf { id.isNotBlank() && name.isNotBlank() }
    }

    fun parseIds(value: String?): Set<String> = value.orEmpty()
        .split(',')
        .map(String::trim)
        .filter(String::isNotBlank)
        .toCollection(LinkedHashSet())

    fun resolve(
        contactLabelIdsByAuthor: Map<String, String?>,
        namesById: Map<String, String>,
        loaded: Boolean = true,
    ): MomentsContactLabelSnapshot {
        val normalizedNames = namesById.mapNotNull { (id, name) ->
            id.trim().takeIf(String::isNotBlank)?.let { normalizedId ->
                name.trim().takeIf(String::isNotBlank)?.let { normalizedId to it }
            }
        }.toMap()
        val labelsByAuthor = LinkedHashMap<String, Set<String>>()
        val labelIdsByAuthor = LinkedHashMap<String, Set<String>>()
        val authorsByLabelId = LinkedHashMap<String, MutableSet<String>>()
        var usedIdFallback = false
        contactLabelIdsByAuthor.forEach { (rawAuthor, rawIds) ->
            val author = rawAuthor.trim().takeIf(String::isNotBlank) ?: return@forEach
            val ids = parseIds(rawIds)
            val names = ids.mapTo(LinkedHashSet()) { id ->
                normalizedNames[id] ?: id.also { usedIdFallback = true }
            }
            if (names.isEmpty()) return@forEach
            labelsByAuthor[author] = names
            labelIdsByAuthor[author] = ids
            ids.forEach { id -> authorsByLabelId.getOrPut(id) { LinkedHashSet() } += author }
        }
        val allLabelIds = (normalizedNames.keys + authorsByLabelId.keys).toSortedSet()
        val labels = allLabelIds.map { id ->
            MomentsContactLabel(normalizedNames[id] ?: id, authorsByLabelId[id]?.size ?: 0, id)
        }.sortedWith(compareBy<MomentsContactLabel, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id })
        return MomentsContactLabelSnapshot(labels, labelsByAuthor, labelIdsByAuthor, loaded, usedIdFallback)
    }

    fun wxidsForLabels(snapshot: MomentsContactLabelSnapshot, selectedLabels: Set<String>): Set<String> {
        if (selectedLabels.isEmpty()) return emptySet()
        return snapshot.labelIdsByAuthor.asSequence()
            .filter { (author, ids) -> ids.any(selectedLabels::contains) ||
                snapshot.labelsByAuthor[author].orEmpty().any(selectedLabels::contains) }
            .mapTo(LinkedHashSet()) { it.key }
    }

    fun allLabelIds(snapshot: MomentsContactLabelSnapshot): Set<String> =
        snapshot.labels.mapTo(LinkedHashSet()) { it.id }

    fun idAndNameColumns(columns: Collection<String>): Pair<String, String>? {
        val normalized = columns.associateBy { it.filter(Char::isLetterOrDigit).lowercase() }
        val id = listOf("labelid", "fieldlabelid", "tagid", "id")
            .firstNotNullOfOrNull(normalized::get) ?: return null
        val name = listOf("labelname", "fieldlabelname", "tagname", "name")
            .firstNotNullOfOrNull(normalized::get) ?: return null
        return (id to name).takeUnless { it.first == it.second }
    }
}
