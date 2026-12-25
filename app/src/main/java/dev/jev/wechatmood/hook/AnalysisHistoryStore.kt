package dev.jev.wechatmood.hook

/** Both histories retain the v1 Moments record/JSON contract, in separate preference files. */
internal interface AnalysisHistoryStore {
    fun load(key: String): List<MomentsAnalysisHistoryStore.Record>
    fun deleteEntry(key: String, id: String): Boolean
    fun deletePost(key: String): Boolean
    fun clearAll(): Boolean
    fun postCount(): Int
}
