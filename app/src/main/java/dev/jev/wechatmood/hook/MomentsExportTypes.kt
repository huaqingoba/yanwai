package dev.jev.wechatmood.hook

internal enum class MomentsExportStatus { SUCCESS, SKIPPED, FAILED, CANCELLED }

internal data class MomentsExportResult(
    val moment: SavedMoment,
    val status: MomentsExportStatus,
    val mediaCount: Int = 0,
    val directory: String = "",
    val message: String = "",
    val failureReason: String = "",
) {
    val ok: Boolean get() = status == MomentsExportStatus.SUCCESS || status == MomentsExportStatus.SKIPPED
}

internal data class MomentsExportResource(
    val url: String,
    val kind: MediaKind,
    val fileStem: String,
    val commentIndex: Int? = null,
    val commentNumber: Int? = null,
    val urlVariants: List<String> = emptyList(),
    val mediaId: String? = null,
) {
    fun allUrls(): List<String> = (listOf(url) + urlVariants).distinct()
}

internal data class MomentsExportMediaFile(val resource: MomentsExportResource, val fileName: String)
internal data class MomentsExportFailure(val resource: MomentsExportResource, val reason: String)
internal data class MomentsExportDocuments(val text: String, val markdown: String)

internal class MomentsExportRetryGate(private val now: () -> Long = System::currentTimeMillis) {
    private val failedAt = HashMap<String, Long>()

    @Synchronized fun shouldAttempt(url: String): Boolean = failedAt[url]?.let { now() - it >= COOLDOWN_MS } ?: true
    @Synchronized fun recordFailure(url: String) { failedAt[url] = now() }
    @Synchronized fun recordSuccess(url: String) { failedAt.remove(url) }

    private companion object {
        const val COOLDOWN_MS = 3_000L
    }
}
