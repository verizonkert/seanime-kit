package com.seanimekit

import java.util.concurrent.ConcurrentHashMap

/**
 * High-level manga source wrapper around a Seanime `provider.js` script.
 *
 * Combines [SeanimeJsRuntime] (`search`, `findChapters`, `findChapterPages`, optional `getManga`)
 * with [AniListMetadataEnricher] so host apps receive full manga details without user login.
 */
class SeanimeSource(
    val manifest: SeanimeManifest,
    private val runtime: SeanimeJsRuntime
) {
    private val searchCache = ConcurrentHashMap<String, SeanimeSearchResult>()

    suspend fun getSettings(): SeanimeSettings = runtime.getSettings()

    suspend fun search(query: String, year: Int? = null): List<SeanimeSearchResult> {
        val results = runtime.search(query, year).map { res ->
            val resolvedImg = resolveImageUrl(res.image)
            if (resolvedImg != res.image) res.copy(image = resolvedImg) else res
        }
        results.forEach { searchCache[it.id] = it }
        return results
    }

    private fun resolveImageUrl(raw: String?): String? {
        val url = raw?.trim()?.takeIf { it.isNotBlank() } ?: return null
        if (url.startsWith("http://") || url.startsWith("https://")) return url
        if (url.startsWith("//")) return "https:$url"
        val base = manifest.baseUrl.trim().trimEnd('/')
        if (base.startsWith("http://") || base.startsWith("https://")) {
            return "$base/${url.trimStart('/')}"
        }
        return url
    }

    /**
     * Fetches full manga details for [mangaId]. Uses optional JS `getManga(id)` if defined,
     * then enriches missing fields (synopsis, genres, status, author, artist, rating) via
     * [AniListMetadataEnricher] when [enrichWithAniList] is true.
     */
    suspend fun getMangaDetails(
        mangaId: String,
        enrichWithAniList: Boolean = true
    ): SeanimeMangaDetails {
        val cached = searchCache[mangaId]
        val jsDetails = runCatching { runtime.findMangaDetails(mangaId) }.getOrNull()

        val base = SeanimeMangaDetails(
            id = mangaId,
            title = jsDetails?.title?.takeIf { it.isNotBlank() }
                ?: cached?.title
                ?: mangaId.substringAfterLast('/').replace('-', ' '),
            description = jsDetails?.description,
            author = jsDetails?.author,
            artist = jsDetails?.artist,
            genres = jsDetails?.genres.orEmpty(),
            status = jsDetails?.status,
            image = jsDetails?.image ?: cached?.image,
            rating = jsDetails?.rating
        )

        val needsEnrichment = enrichWithAniList && (
            base.description.isNullOrBlank() ||
                base.genres.isEmpty() ||
                base.parsedStatus() == SeanimeMangaStatus.UNKNOWN
            )

        return if (needsEnrichment) {
            AniListMetadataEnricher.enrich(base, cached?.synonyms.orEmpty())
        } else {
            base
        }
    }

    suspend fun getChapters(mangaId: String): List<SeanimeChapterDetails> =
        runtime.findChapters(mangaId)

    suspend fun getPages(chapterId: String): List<SeanimeChapterPage> =
        runtime.findChapterPages(chapterId)
}
