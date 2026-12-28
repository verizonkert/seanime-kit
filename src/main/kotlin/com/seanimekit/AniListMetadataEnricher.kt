package com.seanimekit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Anonymous, no-login metadata enricher backed by AniList's public GraphQL API.
 *
 * Seanime `provider.js` files only return `title` + `image` + `chapters` + `pages` because
 * Seanime gets synopsis, genres, status, and staff from AniList. This helper fills those
 * missing fields on demand and caches them in memory.
 */
object AniListMetadataEnricher {

    private const val ANILIST_GRAPHQL_URL = "https://graphql.anilist.co"
    private const val MISS_TTL_MS = 300_000L

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build()
    }

    private val cache = ConcurrentHashMap<String, SeanimeMangaDetails>()
    private val missCache = ConcurrentHashMap<String, Long>()

    /**
     * Enriches [base] using AniList's public GraphQL API, trying [SeanimeMangaDetails.title]
     * first and then any [synonyms]. Returns [base] unchanged if AniList has no match or fails.
     */
    suspend fun enrich(
        base: SeanimeMangaDetails,
        synonyms: List<String> = emptyList()
    ): SeanimeMangaDetails = withContext(Dispatchers.IO) {
        val primaryTitle = base.title?.trim().orEmpty()
        val candidates = (listOf(primaryTitle) + synonyms)
            .map { it.trim() }
            .filter { it.isNotBlank() }
            .distinct()

        for (query in candidates) {
            val key = query.lowercase()
            cache[key]?.let { return@withContext merge(base, it) }

            val missedAt = missCache[key]
            if (missedAt != null && System.currentTimeMillis() - missedAt < MISS_TTL_MS) {
                continue
            }

            val fetched = queryAniList(query)
            if (fetched != null) {
                cache[key] = fetched
                return@withContext merge(base, fetched)
            } else {
                missCache[key] = System.currentTimeMillis()
            }
        }
        base
    }

    /**
     * Fills missing `image` URLs on [results] via AniList's public API (up to [maxLookups]
     * uncached network lookups to respect AniList rate limits).
     */
    suspend fun enrichSearchResults(
        results: List<SeanimeSearchResult>,
        maxLookups: Int = 6
    ): List<SeanimeSearchResult> {
        var lookups = 0
        return results.map { res ->
            if (!res.image.isNullOrBlank()) return@map res
            val key = res.title.trim().lowercase()
            val cached = cache[key]
            if (cached != null) {
                return@map if (!cached.image.isNullOrBlank()) res.copy(image = cached.image) else res
            }
            if (lookups >= maxLookups) return@map res
            lookups++
            val enriched = enrich(SeanimeMangaDetails(id = res.id, title = res.title), res.synonyms)
            if (!enriched.image.isNullOrBlank()) res.copy(image = enriched.image) else res
        }
    }

    private fun merge(base: SeanimeMangaDetails, meta: SeanimeMangaDetails): SeanimeMangaDetails {
        return base.copy(
            title = base.title?.takeIf { it.isNotBlank() } ?: meta.title,
            description = base.description?.takeIf { it.isNotBlank() } ?: meta.description,
            genres = base.genres.ifEmpty { meta.genres },
            status = base.status?.takeIf { it.isNotBlank() } ?: meta.status,
            author = base.author?.takeIf { it.isNotBlank() } ?: meta.author,
            artist = base.artist?.takeIf { it.isNotBlank() } ?: meta.artist,
            rating = base.rating ?: meta.rating,
            image = base.image?.takeIf { it.isNotBlank() } ?: meta.image
        )
    }

    private fun queryAniList(title: String): SeanimeMangaDetails? {
        val gql = """
            query (${'$'}q: String) {
              Media(search: ${'$'}q, type: MANGA) {
                title { romaji english }
                description(asHtml: false)
                genres
                status
                averageScore
                coverImage {
                  extraLarge
                  large
                }
                staff(perPage: 6) {
                  edges {
                    role
                    node {
                      name { full }
                    }
                  }
                }
              }
            }
        """.trimIndent()

        val payload = JSONObject()
            .put("query", gql)
            .put("variables", JSONObject().put("q", title))

        val request = Request.Builder()
            .url(ANILIST_GRAPHQL_URL)
            .post(payload.toString().toRequestBody("application/json; charset=utf-8".toMediaTypeOrNull()))
            .header("Accept", "application/json")
            .header("User-Agent", "seanime-kit/0.1")
            .build()

        return runCatching {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return@use null
                val body = response.body?.string() ?: return@use null
                val data = JSONObject(body).optJSONObject("data") ?: return@use null
                val media = data.optJSONObject("Media") ?: return@use null

                val titleObj = media.optJSONObject("title")
                val resolvedTitle = titleObj?.optString("english")?.takeIf { it.isNotBlank() }
                    ?: titleObj?.optString("romaji")?.takeIf { it.isNotBlank() }

                val rawDesc = media.optString("description", "").takeIf { it.isNotBlank() && it != "null" }
                val cleanDesc = rawDesc
                    ?.replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
                    ?.replace(Regex("<[^>]+>"), "")
                    ?.trim()

                val genresArr = media.optJSONArray("genres") ?: JSONArray()
                val genres = (0 until genresArr.length())
                    .mapNotNull { genresArr.optString(it).takeIf { g -> g.isNotBlank() } }

                val status = media.optString("status", "").takeIf { it.isNotBlank() && it != "null" }
                val score = if (media.has("averageScore") && !media.isNull("averageScore")) {
                    media.optInt("averageScore", 0).takeIf { it > 0 }?.div(10f)
                } else null

                val coverObj = media.optJSONObject("coverImage")
                val coverUrl = coverObj?.optString("extraLarge")?.takeIf { it.isNotBlank() }
                    ?: coverObj?.optString("large")?.takeIf { it.isNotBlank() }

                var author: String? = null
                var artist: String? = null
                val staffEdges = media.optJSONObject("staff")?.optJSONArray("edges")
                if (staffEdges != null) {
                    for (i in 0 until staffEdges.length()) {
                        val edge = staffEdges.optJSONObject(i) ?: continue
                        val role = edge.optString("role", "").lowercase()
                        val name = edge.optJSONObject("node")
                            ?.optJSONObject("name")
                            ?.optString("full")
                            ?.takeIf { it.isNotBlank() } ?: continue

                        if (author == null && (role.contains("story") || role.contains("original"))) {
                            author = name
                        }
                        if (artist == null && role.contains("art")) {
                            artist = name
                        }
                    }
                    if (author == null && artist != null) {
                        author = artist
                    }
                }

                SeanimeMangaDetails(
                    title = resolvedTitle,
                    description = cleanDesc,
                    author = author,
                    artist = artist,
                    genres = genres,
                    status = status,
                    image = coverUrl,
                    rating = score
                )
            }
        }.getOrNull()
    }
}
