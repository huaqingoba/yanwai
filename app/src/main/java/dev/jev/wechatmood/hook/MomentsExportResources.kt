package dev.jev.wechatmood.hook

import java.util.Locale

/** Pure resource planning shared with JVM tests; database/cache access stays in the exporter. */
internal object MomentsExportResources {
    fun fromMedia(media: List<MomentsSnsMedia>, selectedImageIds: Set<String>?): List<MomentsExportResource> =
        media.mapIndexedNotNull { index, item ->
            val kind = item.kind
            if (kind == MediaKind.UNKNOWN ||
                kind == MediaKind.IMAGE && selectedImageIds != null && item.id !in selectedImageIds) return@mapIndexedNotNull null
            MomentsExportResource(
                url = item.urls.firstOrNull().orEmpty(),
                kind = kind,
                fileStem = "%02d".format(Locale.ROOT, index + 1),
                urlVariants = item.urls.drop(1),
                mediaId = item.id.takeIf(String::isNotBlank),
            )
        }

    fun forMoment(
        moment: SavedMoment,
        media: List<MomentsSnsMedia>,
        selectedImageIds: Set<String>? = null,
    ): List<MomentsExportResource> {
        val primary = if (media.isNotEmpty()) fromMedia(media, selectedImageIds) else legacyPrimary(moment)
        var commentNumber = 0
        val comments = moment.comments.flatMapIndexed { commentIndex, comment ->
            val urls = MomentsExportNaming.extractUrls(comment)
                .filter { MomentsExportNaming.mediaKind(it) == MediaKind.IMAGE }
            MomentsMediaUrlCandidates.groupVariants(urls).map { variants ->
                commentNumber++
                MomentsExportResource(variants.first(), MediaKind.IMAGE, "comment_%02d".format(Locale.ROOT, commentNumber),
                    commentIndex, commentNumber, variants.drop(1))
            }
        }
        return primary + comments
    }

    /** Unopened/loading rows and a complete selection retain the exporter's default of all images. */
    fun selectedIdsForExport(images: List<MomentsSnsMedia>?, selected: Set<String>?): Set<String>? {
        if (images == null || selected == null || images.all { it.id in selected }) return null
        return images.mapNotNullTo(LinkedHashSet()) { it.id.takeIf(selected::contains) }
    }

    private fun legacyPrimary(moment: SavedMoment): List<MomentsExportResource> {
        val commentUrls = moment.comments.flatMap(MomentsExportNaming::extractUrls)
            .filter { MomentsExportNaming.mediaKind(it) == MediaKind.IMAGE }.toSet()
        return MomentsMediaUrlCandidates.groupVariants((moment.mediaUrls + MomentsExportNaming.extractUrls(moment.body))
            .distinct().filterNot(commentUrls::contains))
            .mapNotNull { variants ->
                MomentsExportNaming.mediaKind(variants.first())?.let { variants to it }
            }
            .mapIndexed { index, (variants, kind) ->
                MomentsExportResource(variants.first(), kind, "%02d".format(Locale.ROOT, index + 1),
                    urlVariants = variants.drop(1))
            }
    }
}
