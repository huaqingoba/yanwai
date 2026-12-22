package dev.jev.wechatmood.hook

/** Captured only for the analysis/reply target; the timeline filter and export models stay independent. */
internal object MomentsInteractionEvidence {
    fun capture(snsInfo: Any, timeline: Any?): MomentsInteractions {
        fun value(vararg names: String): Any? = names.firstNotNullOfOrNull { name ->
            runCatching { MomentsSnsReflection.fields(snsInfo.javaClass).firstOrNull { it.name == name }?.get(snsInfo) }
                .getOrNull()
        }
        val attrBuf = value("field_attrBuf", "attrBuf") ?: MomentsSnsReflection.invokeNoArg(snsInfo, "getAttrBuf")
        val content = value("field_content", "content") ?: MomentsSnsReflection.invokeNoArg(snsInfo, "getContent")
        val privated = (MomentsSnsReflection.invokeNoArg(snsInfo, "getPravited") as? Number)?.toInt()
            ?: (value("field_pravited") as? Number)?.toInt()
            ?: timeline?.let { target -> runCatching {
                (MomentsSnsReflection.fields(target.javaClass).firstOrNull { it.name == "Privated" }?.get(target) as? Number)?.toInt()
            }.getOrNull() }
        return MomentsInteractions(
            likes = MomentsInteractionDecoder.decodeLikes(attrBuf),
            visibility = MomentsInteractionDecoder.decodeVisibility(attrBuf, content, privated),
            likeCount = MomentsInteractionDecoder.decodeLikeCount(attrBuf),
        )
    }

    /** Called on the action's IO worker, once per request, using the existing remark/nickname lookup. */
    fun resolveContactNames(post: MomentsContext): MomentsContext {
        val names = ReplyDatabaseHistory.contactNames(post.interactions.likes.mapTo(LinkedHashSet()) { it.userName })
        return post.copy(interactions = post.interactions.withContactNames(names))
    }
}
