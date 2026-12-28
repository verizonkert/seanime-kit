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

    suspend fun getSettings(strict: Boolean = false): SeanimeSettings = runtime.getSettings(strict)

    suspend fun search(
        query: String,
        year: Int? = null,
        enrichMissingImages: Boolean = false
    ): List<SeanimeSearchResult> {
        var results = runtime.search(query, year).map { res ->
            val resolvedImg = resolveImageUrl(res.image)
            if (resolvedImg != res.image) res.copy(image = resolvedImg) else res
        }
        if (enrichMissingImages && results.any { it.image.isNullOrBlank() }) {
            results = AniListMetadataEnricher.enrichSearchResults(results)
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
        val jsDetails = try {
            runtime.findMangaDetails(mangaId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }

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
            image = resolveImageUrl(jsDetails?.image ?: cached?.image),
            imageHeaders = jsDetails?.imageHeaders?.ifEmpty { null } ?: cached?.imageHeaders.orEmpty(),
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

    suspend fun getChapters(
        mangaId: String,
        language: String? = null,
        scanlator: String? = null,
        sortBy: SeanimeChapterSort = SeanimeChapterSort.INDEX,
        ascending: Boolean = true
    ): List<SeanimeChapterDetails> {
        val chapters = runtime.findChapters(mangaId)
        if (language.isNullOrBlank() && scanlator.isNullOrBlank() && sortBy == SeanimeChapterSort.INDEX && ascending) {
            return chapters
        }
        return chapters.filterAndSort(
            language = language,
            scanlator = scanlator,
            sortBy = sortBy,
            ascending = ascending
        )
    }

    suspend fun getPages(chapterId: String): List<SeanimeChapterPage> =
        runtime.findChapterPages(chapterId)
}
