package com.seanimekit.anilist

import com.seanimekit.SeanimeChapterSort
import com.seanimekit.SeanimeSearchResult
import com.seanimekit.SeanimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Headless AniList GraphQL client for manga discovery, metadata enrichment,
 * and matching AniList titles to [SeanimeSource] providers.
 *
 * Host apps can use this directly with any custom UI framework.
 */
class AniListMangaClient(
    private val httpClient: OkHttpClient = defaultHttpClient,
    private val endpoint: String = DEFAULT_ENDPOINT,
    private val userAgent: String = "seanime-kit-anilist/0.2"
) {
    /**
     * Fetches the default Seanime-style discovery sections:
     * `Trending Manga` (JP), `Trending Manhwa` (KR), and `Trending Manhua` (CN).
     *
     * Pass `genre = null` or `"All"` to fetch unfiltered trending lists.
     */
    suspend fun fetchDiscoverSections(
        genre: String? = null,
        perPage: Int = 20
    ): List<AniListDiscoverSection> = withContext(Dispatchers.IO) {
        val sections = listOf(
            "Trending Manga" to "JP",
            "Trending Manhwa" to "KR",
            "Trending Manhua" to "CN"
        )
        sections.mapNotNull { (title, country) ->
            val items = fetchTrending(
                countryOfOrigin = country,
                genre = genre,
                page = 1,
                perPage = perPage
            )
            if (items.isEmpty()) null else AniListDiscoverSection(title, items)
        }
    }

    /**
     * Fetches trending manga from AniList, optionally filtered by [countryOfOrigin]
     * (`"JP"`, `"KR"`, `"CN"`) and/or [genre].
     */
    suspend fun fetchTrending(
        countryOfOrigin: String? = null,
        genre: String? = null,
        page: Int = 1,
        perPage: Int = 20
    ): List<AniListMedia> = withContext(Dispatchers.IO) {
        val variables = JSONObject().apply {
            put("page", page)
            put("perPage", perPage)
            if (!countryOfOrigin.isNullOrBlank()) put("country", countryOfOrigin)
            val normalizedGenre = genre?.takeIf { it.isNotBlank() && !it.equals("All", ignoreCase = true) }
            if (normalizedGenre != null) {
                put("genres", JSONArray().put(normalizedGenre))
            }
        }
        val query = """
            query (${'$'}page: Int, ${'$'}perPage: Int, ${'$'}country: CountryCode, ${'$'}genres: [String]) {
              Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                media(type: MANGA, countryOfOrigin: ${'$'}country, genre_in: ${'$'}genres, sort: TRENDING_DESC, isAdult: false) {
                  $MEDIA_FIELDS
                }
              }
            }
        """.trimIndent()
        val data = executeGraphQl(query, variables) ?: return@withContext emptyList()
        val arr = data.optJSONObject("Page")?.optJSONArray("media") ?: return@withContext emptyList()
        (0 until arr.length()).mapNotNull { idx ->
            arr.optJSONObject(idx)?.let(::parseMedia)
        }
    }

    /**
     * Searches AniList manga by [query] and optional [genre].
     */
    suspend fun searchManga(
        query: String,
        genre: String? = null,
        page: Int = 1,
        perPage: Int = 20
    ): List<AniListMedia> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return@withContext emptyList()
        val variables = JSONObject().apply {
            put("page", page)
            put("perPage", perPage)
            put("search", trimmed)
            val normalizedGenre = genre?.takeIf { it.isNotBlank() && !it.equals("All", ignoreCase = true) }
            if (normalizedGenre != null) {
                put("genres", JSONArray().put(normalizedGenre))
            }
        }
        val gql = """
            query (${'$'}page: Int, ${'$'}perPage: Int, ${'$'}search: String, ${'$'}genres: [String]) {
              Page(page: ${'$'}page, perPage: ${'$'}perPage) {
                media(type: MANGA, search: ${'$'}search, genre_in: ${'$'}genres, sort: SEARCH_MATCH, isAdult: false) {
                  $MEDIA_FIELDS
                }
              }
            }
        """.trimIndent()
        val data = executeGraphQl(gql, variables) ?: return@withContext emptyList()
        val arr = data.optJSONObject("Page")?.optJSONArray("media") ?: return@withContext emptyList()
        (0 until arr.length()).mapNotNull { idx ->
            arr.optJSONObject(idx)?.let(::parseMedia)
        }
    }

    /**
     * Fetches full [AniListMedia] details for a single AniList manga ID.
     */
    suspend fun fetchMediaDetails(anilistId: Int): AniListMedia? = withContext(Dispatchers.IO) {
        val variables = JSONObject().put("id", anilistId)
        val gql = """
            query (${'$'}id: Int) {
              Media(id: ${'$'}id, type: MANGA) {
                $MEDIA_FIELDS
              }
            }
        """.trimIndent()
        val data = executeGraphQl(gql, variables) ?: return@withContext null
        data.optJSONObject("Media")?.let(::parseMedia)
    }

    /**
     * Fetches characters, relations, and recommendations for an AniList manga ID.
     */
    suspend fun fetchMediaExtras(anilistId: Int): AniListMediaExtras = withContext(Dispatchers.IO) {
        val variables = JSONObject().put("id", anilistId)
        val gql = """
            query (${'$'}id: Int) {
              Media(id: ${'$'}id, type: MANGA) {
                characters(sort: [ROLE, RELEVANCE], perPage: 10) {
                  edges {
                    role
                    node {
                      name { full }
                      age
                      image { medium }
                    }
                  }
                }
                relations {
                  edges {
                    relationType(version: 2)
                    node {
                      $MEDIA_FIELDS
                      season
                      seasonYear
                      type
                    }
                  }
                }
                recommendations(sort: RATING_DESC, perPage: 10) {
                  nodes {
                    mediaRecommendation {
                      $MEDIA_FIELDS
                    }
                  }
                }
              }
            }
        """.trimIndent()
        val data = executeGraphQl(gql, variables) ?: return@withContext AniListMediaExtras()
        val media = data.optJSONObject("Media") ?: return@withContext AniListMediaExtras()
        parseExtras(media)
    }

    /**
     * Searches [source] using [media]'s English/display title and falls back to its Romaji title
     * if no candidates are returned.
     */
    suspend fun findSourceCandidates(
        media: AniListMedia,
        source: SeanimeSource
    ): List<SeanimeSearchResult> {
        val primary = media.title.trim()
        var hits = if (primary.isNotEmpty()) source.search(primary) else emptyList()
        val romaji = media.romajiTitle?.trim()
        if (hits.isEmpty() && !romaji.isNullOrBlank() && !romaji.equals(primary, ignoreCase = true)) {
            hits = source.search(romaji)
        }
        return hits
    }

    /**
     * Matches [media] against [source] and loads chapters for the best-matching candidate.
     */
    suspend fun loadChaptersForMedia(
        media: AniListMedia,
        source: SeanimeSource,
        language: String? = null,
        scanlator: String? = null,
        sortBy: SeanimeChapterSort = SeanimeChapterSort.INDEX,
        ascending: Boolean = true
    ): AniListSourceMatch {
        val candidates = findSourceCandidates(media, source)
        val best = pickBestMatch(media, candidates)
        val chapters = if (best != null) {
            source.getChapters(
                mangaId = best.id,
                language = language,
                scanlator = scanlator,
                sortBy = sortBy,
                ascending = ascending
            )
        } else {
            emptyList()
        }
        return AniListSourceMatch(
            media = media,
            candidates = candidates,
            bestMatch = best,
            chapters = chapters
        )
    }

    /**
     * Picks the best [SeanimeSearchResult] for [media] by comparing normalized titles
     * and synonyms, falling back to the first candidate if no exact match is found.
     */
    fun pickBestMatch(
        media: AniListMedia,
        candidates: List<SeanimeSearchResult>
    ): SeanimeSearchResult? {
        if (candidates.isEmpty()) return null
        val targets = listOfNotNull(media.title, media.englishTitle, media.romajiTitle)
            .map(::normalizeTitle)
            .filter { it.isNotEmpty() }
            .toSet()

        candidates.firstOrNull { candidate ->
            normalizeTitle(candidate.title) in targets ||
                candidate.synonyms.orEmpty().any { normalizeTitle(it) in targets }
        }?.let { return it }

        return candidates.first()
    }

    private suspend fun executeGraphQl(query: String, variables: JSONObject): JSONObject? {
        val bodyJson = JSONObject()
            .put("query", query)
            .put("variables", variables)
            .toString()
        val req = Request.Builder()
            .url(endpoint)
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .header("User-Agent", userAgent)
            .build()

        val raw = try {
            awaitCall(httpClient.newCall(req))
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Exception) {
            return null
        } ?: return null

        return try {
            JSONObject(raw).optJSONObject("data")
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun awaitCall(call: Call): String? = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    if (!resp.isSuccessful) {
                        if (cont.isActive) cont.resume(null)
                        return
                    }
                    val text = resp.body?.string()
                    if (cont.isActive) cont.resume(text)
                }
            }
        })
    }

    internal fun parseMedia(m: JSONObject): AniListMedia? {
        val tObj = m.optJSONObject("title")
        val english = tObj?.optCleanString("english")
        val romaji = tObj?.optCleanString("romaji")
        val nativeTitle = tObj?.optCleanString("native")
        val name = english ?: romaji ?: nativeTitle.orEmpty()
        if (name.isBlank()) return null

        val synArr = m.optJSONArray("synonyms")
        val synonyms = if (synArr != null) {
            (0 until synArr.length()).mapNotNull { synArr.optString(it).takeIf { s -> s.isNotBlank() && s != "null" } }
        } else {
            emptyList()
        }

        val gArr = m.optJSONArray("genres")
        val genres = if (gArr != null) {
            (0 until gArr.length()).mapNotNull { gArr.optString(it).takeIf { g -> g.isNotBlank() && g != "null" } }
        } else {
            emptyList()
        }

        val rawDesc = m.optCleanString("description")
            ?.replace(Regex("<[^>]+>"), " ")
            ?.replace(Regex("\\s+"), " ")
            ?.trim()
            ?.takeIf { it.isNotBlank() }

        val startObj = m.optJSONObject("startDate")
        val startYear = startObj?.let { if (it.has("year") && !it.isNull("year")) it.optInt("year").takeIf { y -> y > 0 } else null }
        val startMonth = startObj?.let { if (it.has("month") && !it.isNull("month")) it.optInt("month").takeIf { mo -> mo in 1..12 } else null }
        val startDay = startObj?.let { if (it.has("day") && !it.isNull("day")) it.optInt("day").takeIf { d -> d > 0 } else null }
        val startDateLabel = when {
            startMonth != null && startYear != null -> "${MONTH_ABBR[startMonth - 1]} $startYear"
            startYear != null -> startYear.toString()
            else -> null
        }

        val coverObj = m.optJSONObject("coverImage")
        val coverLarge = coverObj?.optCleanString("large")
        val coverExtraLarge = coverObj?.optCleanString("extraLarge")

        val rankArr = m.optJSONArray("rankings")
        val rankings = if (rankArr != null) {
            (0 until rankArr.length()).mapNotNull { i ->
                val r = rankArr.optJSONObject(i) ?: return@mapNotNull null
                val rank = r.optInt("rank", -1).takeIf { it > 0 } ?: return@mapNotNull null
                val type = r.optCleanString("type") ?: return@mapNotNull null
                val context = r.optCleanString("context") ?: return@mapNotNull null
                val rYear = if (r.has("year") && !r.isNull("year")) r.optInt("year").takeIf { it > 0 } else null
                AniListRanking(
                    rank = rank,
                    type = type,
                    context = context,
                    year = rYear,
                    allTime = r.optBoolean("allTime", false)
                )
            }
        } else {
            emptyList()
        }

        var author: String? = null
        var artist: String? = null
        val staffEdges = m.optJSONObject("staff")?.optJSONArray("edges")
        if (staffEdges != null) {
            for (i in 0 until staffEdges.length()) {
                val edge = staffEdges.optJSONObject(i) ?: continue
                val role = edge.optCleanString("role")?.lowercase() ?: continue
                val staffName = edge.optJSONObject("node")
                    ?.optJSONObject("name")
                    ?.optCleanString("full") ?: continue
                if (author == null && (role.contains("story") || role.contains("original"))) {
                    author = staffName
                }
                if (artist == null && role.contains("art")) {
                    artist = staffName
                }
            }
            if (author == null && artist != null) {
                author = artist
            }
        }

        return AniListMedia(
            id = m.optInt("id"),
            idMal = if (m.has("idMal") && !m.isNull("idMal")) m.optInt("idMal").takeIf { it > 0 } else null,
            title = name,
            romajiTitle = romaji,
            englishTitle = english,
            nativeTitle = nativeTitle,
            synonyms = synonyms,
            description = rawDesc,
            status = m.optCleanString("status"),
            format = m.optCleanString("format"),
            chapters = if (m.has("chapters") && !m.isNull("chapters")) m.optInt("chapters").takeIf { it > 0 } else null,
            volumes = if (m.has("volumes") && !m.isNull("volumes")) m.optInt("volumes").takeIf { it > 0 } else null,
            coverImage = coverLarge ?: coverExtraLarge,
            coverImageExtraLarge = coverExtraLarge,
            bannerImage = m.optCleanString("bannerImage"),
            genres = genres,
            averageScore = if (m.has("averageScore") && !m.isNull("averageScore")) m.optInt("averageScore") else null,
            meanScore = if (m.has("meanScore") && !m.isNull("meanScore")) m.optInt("meanScore") else null,
            popularity = if (m.has("popularity") && !m.isNull("popularity")) m.optInt("popularity") else null,
            favourites = if (m.has("favourites") && !m.isNull("favourites")) m.optInt("favourites") else null,
            year = startYear,
            startMonth = startMonth,
            startDay = startDay,
            startDateLabel = startDateLabel,
            countryOfOrigin = m.optCleanString("countryOfOrigin"),
            siteUrl = m.optCleanString("siteUrl"),
            rankings = rankings,
            author = author,
            artist = artist
        )
    }

    internal fun parseExtras(media: JSONObject): AniListMediaExtras {
        val charsArr = media.optJSONObject("characters")?.optJSONArray("edges")
        val chars = if (charsArr != null) {
            (0 until charsArr.length()).mapNotNull { i ->
                val edge = charsArr.optJSONObject(i) ?: return@mapNotNull null
                val node = edge.optJSONObject("node") ?: return@mapNotNull null
                val cName = node.optJSONObject("name")?.optCleanString("full") ?: return@mapNotNull null
                AniListCharacter(
                    name = cName,
                    image = node.optJSONObject("image")?.optCleanString("medium"),
                    role = edge.optCleanString("role"),
                    age = node.optCleanString("age")
                )
            }
        } else {
            emptyList()
        }

        val relsArr = media.optJSONObject("relations")?.optJSONArray("edges")
        val relations = if (relsArr != null) {
            (0 until relsArr.length()).mapNotNull { i ->
                val edge = relsArr.optJSONObject(i) ?: return@mapNotNull null
                val node = edge.optJSONObject("node") ?: return@mapNotNull null
                val relItem = parseMedia(node) ?: return@mapNotNull null
                val rawRel = edge.optCleanString("relationType") ?: return@mapNotNull null
                val season = node.optCleanString("season")?.lowercase()?.replaceFirstChar { it.uppercase() }
                val seasonYear = if (node.has("seasonYear") && !node.isNull("seasonYear")) {
                    node.optInt("seasonYear").takeIf { it > 0 }
                } else null
                val seasonLabel = when {
                    season != null && seasonYear != null -> "$season $seasonYear"
                    relItem.year != null -> relItem.year.toString()
                    else -> null
                }
                val mediaType = node.optCleanString("type")
                AniListRelation(
                    relationType = formatRelationType(rawRel),
                    seasonLabel = seasonLabel,
                    media = relItem,
                    isManga = mediaType == "MANGA"
                )
            }
        } else {
            emptyList()
        }

        val recsArr = media.optJSONObject("recommendations")?.optJSONArray("nodes")
        val recs = if (recsArr != null) {
            (0 until recsArr.length()).mapNotNull { i ->
                val recMedia = recsArr.optJSONObject(i)?.optJSONObject("mediaRecommendation")
                    ?: return@mapNotNull null
                parseMedia(recMedia)
            }
        } else {
            emptyList()
        }

        return AniListMediaExtras(
            characters = chars,
            relations = relations,
            recommendations = recs
        )
    }

    internal fun formatRelationType(raw: String): String {
        return raw.lowercase()
            .split('_')
            .filter { it.isNotBlank() }
            .joinToString(" ") { part -> part.replaceFirstChar { it.uppercase() } }
    }

    private fun normalizeTitle(value: String): String {
        return value.lowercase()
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun JSONObject.optCleanString(key: String): String? {
        if (!has(key) || isNull(key)) return null
        return optString(key).trim().takeIf { it.isNotBlank() && it != "null" }
    }

    companion object {
        const val DEFAULT_ENDPOINT = "https://graphql.anilist.co"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private const val MEDIA_FIELDS =
            "id idMal title { romaji english native } synonyms description(asHtml: false) status format chapters volumes coverImage { extraLarge large } bannerImage genres averageScore meanScore popularity favourites startDate { year month day } countryOfOrigin siteUrl rankings { rank type context year allTime } staff(perPage: 6) { edges { role node { name { full } } } }"
        private val MONTH_ABBR = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

        private val defaultHttpClient by lazy { OkHttpClient() }

        val DEFAULT_GENRES: List<String> = listOf(
            "All",
            "Action",
            "Adventure",
            "Comedy",
            "Drama",
            "Ecchi",
            "Fantasy",
            "Horror",
            "Mahou Shoujo",
            "Mecha",
            "Music",
            "Mystery",
            "Psychological",
            "Romance",
            "Sci-Fi",
            "Slice of Life",
            "Sports",
            "Supernatural",
            "Thriller"
        )
    }
}
