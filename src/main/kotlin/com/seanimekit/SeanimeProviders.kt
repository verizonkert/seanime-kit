package com.seanimekit

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement

/**
 * High-level wrapper for Seanime `onlinestream-provider` (Anime Streaming) extensions.
 */
class SeanimeAnimeSource(
    val manifest: SeanimeManifest,
    private val runtime: SeanimeJsRuntime
) {
    suspend fun getSettings(strict: Boolean = false): SeanimeAnimeSettings = runtime.getAnimeSettings(strict)

    suspend fun search(
        query: String,
        media: SeanimeMedia = SeanimeMedia(romajiTitle = query),
        dub: Boolean = false,
        year: Int? = null
    ): List<SeanimeAnimeSearchResult> = runtime.searchAnime(query, media, dub, year)

    suspend fun getEpisodes(animeId: String): List<SeanimeEpisodeDetails> =
        runtime.findEpisodes(animeId)

    suspend fun getEpisodeServer(
        episode: SeanimeEpisodeDetails,
        server: String = ""
    ): SeanimeEpisodeServer? {
        val resolvedServer = server.ifBlank {
            getSettings().episodeServers.firstOrNull().orEmpty()
        }
        return runtime.findEpisodeServer(episode, resolvedServer)
    }

    /**
     * Queries every server listed in `getSettings().episodeServers` (or default server if empty)
     * and returns all successfully resolved [SeanimeEpisodeServer] entries.
     */
    suspend fun getAllEpisodeServers(episode: SeanimeEpisodeDetails): List<SeanimeEpisodeServer> {
        val servers = getSettings().episodeServers
        if (servers.isEmpty()) {
            val single = try {
                runtime.findEpisodeServer(episode, "")
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
            return listOfNotNull(single)
        }
        return servers.mapNotNull { srv ->
            try {
                runtime.findEpisodeServer(episode, srv)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }
}

/**
 * High-level wrapper for Seanime `anime-torrent-provider` extensions.
 */
class SeanimeTorrentSource(
    val manifest: SeanimeManifest,
    private val runtime: SeanimeJsRuntime
) {
    suspend fun getSettings(strict: Boolean = false): SeanimeTorrentSettings = runtime.getTorrentSettings(strict)

    suspend fun search(
        query: String,
        media: SeanimeMedia = SeanimeMedia(romajiTitle = query)
    ): List<SeanimeTorrent> =
        runtime.searchTorrents(SeanimeTorrentSearchOptions(media = media, query = query))
            .map { if (it.provider.isNullOrBlank()) it.copy(provider = manifest.id) else it }

    suspend fun smartSearch(opts: SeanimeTorrentSmartSearchOptions): List<SeanimeTorrent> =
        runtime.smartSearchTorrents(opts)
            .map { if (it.provider.isNullOrBlank()) it.copy(provider = manifest.id) else it }

    suspend fun getLatest(): List<SeanimeTorrent> =
        runtime.getLatestTorrents()
            .map { if (it.provider.isNullOrBlank()) it.copy(provider = manifest.id) else it }

    suspend fun getTorrentInfoHash(torrent: SeanimeTorrent): String =
        runtime.getTorrentInfoHash(torrent)

    suspend fun getTorrentMagnetLink(torrent: SeanimeTorrent): String =
        runtime.getTorrentMagnetLink(torrent)
}

/**
 * High-level wrapper for Seanime `custom-source` extensions.
 */
class SeanimeCustomSource(
    val manifest: SeanimeManifest,
    private val runtime: SeanimeJsRuntime
) {
    private val customJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    suspend fun getSettings(strict: Boolean = false): SeanimeCustomSourceSettings = runtime.getCustomSourceSettings(strict)

    suspend fun listAnime(search: String, page: Int = 1, perPage: Int = 20): JsonElement? =
        runtime.listCustomAnime(search, page, perPage)

    suspend fun listManga(search: String, page: Int = 1, perPage: Int = 20): JsonElement? =
        runtime.listCustomManga(search, page, perPage)

    suspend fun listAnimePaged(search: String, page: Int = 1, perPage: Int = 20): SeanimeCustomSourceListResponse =
        parseListResponse(listAnime(search, page, perPage))

    suspend fun listMangaPaged(search: String, page: Int = 1, perPage: Int = 20): SeanimeCustomSourceListResponse =
        parseListResponse(listManga(search, page, perPage))

    private fun parseListResponse(el: JsonElement?): SeanimeCustomSourceListResponse {
        val obj = el as? kotlinx.serialization.json.JsonObject ?: return SeanimeCustomSourceListResponse()
        val mediaArr = obj["media"] as? JsonArray
        val items = mediaArr?.mapNotNull { item ->
            runCatching { customJson.decodeFromJsonElement<SeanimeCustomSourceMedia>(item) }.getOrNull()
        }.orEmpty()
        return SeanimeCustomSourceListResponse(
            media = mediaArr,
            mediaItems = items,
            page = (obj["page"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 1,
            totalPages = (obj["totalPages"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 1,
            total = (obj["total"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 0,
            pageInfo = obj["pageInfo"]
        )
    }

    suspend fun getAnimeDetailsTyped(id: Int): SeanimeCustomSourceMedia? =
        getAnimeDetails(id)?.let { runCatching { customJson.decodeFromJsonElement<SeanimeCustomSourceMedia>(it) }.getOrNull() }

    suspend fun getMangaDetailsTyped(id: Int): SeanimeCustomSourceMedia? =
        getMangaDetails(id)?.let { runCatching { customJson.decodeFromJsonElement<SeanimeCustomSourceMedia>(it) }.getOrNull() }

    suspend fun getAnimeMetadataTyped(id: Int): SeanimeCustomSourceMetadata? =
        getAnimeMetadata(id)?.let { runCatching { customJson.decodeFromJsonElement<SeanimeCustomSourceMetadata>(it) }.getOrNull() }

    suspend fun getAnime(ids: List<Int>): JsonArray? =
        runtime.getCustomAnime(ids)

    suspend fun getManga(ids: List<Int>): JsonArray? =
        runtime.getCustomManga(ids)

    suspend fun getAnimeDetails(id: Int): JsonElement? =
        runtime.getCustomAnimeDetails(id)

    suspend fun getMangaDetails(id: Int): JsonElement? =
        runtime.getCustomMangaDetails(id)

    suspend fun getAnimeMetadata(id: Int): JsonElement? =
        runtime.getCustomAnimeMetadata(id)

    suspend fun getAnimeWithRelations(id: Int): JsonElement? =
        runtime.getCustomAnimeWithRelations(id)
}
