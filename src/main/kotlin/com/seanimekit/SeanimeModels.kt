package com.seanimekit

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement

/**
 * Supported headless Seanime extension types. (`plugin` UI scripts are intentionally excluded.)
 */
enum class SeanimeExtensionType(val typeName: String) {
    MANGA_PROVIDER("manga-provider"),
    ONLINESTREAM_PROVIDER("onlinestream-provider"),
    ANIME_TORRENT_PROVIDER("anime-torrent-provider"),
    CUSTOM_SOURCE("custom-source"),
    UNKNOWN("unknown");

    companion object {
        fun fromTypeName(raw: String): SeanimeExtensionType =
            entries.firstOrNull { it.typeName.equals(raw.trim(), ignoreCase = true) } ?: UNKNOWN
    }
}

@Serializable
data class SeanimeUserConfigSelectOption(
    val value: String,
    val label: String = ""
)

@Serializable
data class SeanimeUserConfigField(
    val type: String = "text",
    val name: String,
    val label: String = "",
    val options: List<SeanimeUserConfigSelectOption> = emptyList(),
    val default: String? = null
)

@Serializable
data class SeanimeUserConfig(
    val version: Int = 1,
    val requiresConfig: Boolean = false,
    val fields: List<SeanimeUserConfigField> = emptyList()
)

/**
 * Manifest describing an installed Seanime-compatible JS/TS provider.
 */
@Serializable
data class SeanimeManifest(
    val id: String,
    val name: String,
    val version: String = "1.0.0",
    val semverConstraint: String? = null,
    val lang: String = "all",
    val type: String = "manga-provider",
    val icon: String? = null,
    val website: String? = null,
    val readme: String? = null,
    val notes: String? = null,
    val isNsfw: Boolean = false,
    val baseUrl: String = "",
    val scriptLanguage: String = "javascript",
    val manifestUri: String = "",
    val author: String? = null,
    val description: String? = null,
    val tags: List<String> = emptyList(),
    val permissions: List<String> = emptyList(),
    val userConfig: SeanimeUserConfig? = null
) {
    fun extensionType(): SeanimeExtensionType = SeanimeExtensionType.fromTypeName(type)
}

/**
 * Installed Seanime provider bundle on disk.
 */
data class InstalledSeanimeExtension(
    val manifest: SeanimeManifest,
    val scriptContent: String,
    val directoryPath: String
)

/**
 * Mirrors Seanime `SearchResult` from `manga-provider.d.ts`.
 */
@Serializable
data class SeanimeSearchResult(
    val id: String,
    val title: String,
    val synonyms: List<String> = emptyList(),
    val year: Int? = null,
    val image: String? = null,
    val imageHeaders: Map<String, String> = emptyMap()
)

/**
 * Mirrors Seanime `ChapterDetails` from `manga-provider.d.ts`.
 */
@Serializable
data class SeanimeChapterDetails(
    val id: String,
    val url: String = "",
    val title: String = "",
    val chapter: String = "",
    val index: Int = 0,
    val scanlator: String? = null,
    val language: String? = null,
    val rating: Float? = null,
    val updatedAt: String? = null
)

/**
 * Mirrors Seanime `ChapterPage` from `manga-provider.d.ts`.
 */
@Serializable
data class SeanimeChapterPage(
    val url: String,
    val index: Int = 0,
    val headers: Map<String, String> = emptyMap()
)

/**
 * Mirrors Seanime `Settings` from `manga-provider.d.ts`.
 */
@Serializable
data class SeanimeSettings(
    val supportsMultiLanguage: Boolean = false,
    val supportsMultiScanlator: Boolean = false
)

enum class SeanimeMangaStatus {
    UNKNOWN,
    ONGOING,
    COMPLETED,
    HIATUS,
    CANCELLED
}

/**
 * Full manga details returned by [SeanimeSource.getMangaDetails] (from optional JS `getManga`
 * and/or anonymous AniList enrichment).
 */
@Serializable
data class SeanimeMangaDetails(
    val id: String = "",
    val title: String? = null,
    val description: String? = null,
    val author: String? = null,
    val artist: String? = null,
    val genres: List<String> = emptyList(),
    val status: String? = null,
    val image: String? = null,
    val imageHeaders: Map<String, String> = emptyMap(),
    val rating: Float? = null
) {
    fun parsedStatus(): SeanimeMangaStatus = when (status?.trim()?.uppercase()) {
        "ONGOING", "RELEASING" -> SeanimeMangaStatus.ONGOING
        "COMPLETED", "FINISHED" -> SeanimeMangaStatus.COMPLETED
        "HIATUS", "ON_HIATUS" -> SeanimeMangaStatus.HIATUS
        "CANCELLED" -> SeanimeMangaStatus.CANCELLED
        else -> SeanimeMangaStatus.UNKNOWN
    }
}

/**
 * Remote entry parsed from a Seanime Marketplace JSON (e.g. `Bas1874/Seanime-Marketplace`)
 * or a standalone `manifest.json`. Only `type == "manga-provider"` entries are kept.
 */
data class SeanimeRemoteExtension(
    val id: String,
    val name: String,
    val version: String,
    val semverConstraint: String? = null,
    val lang: String,
    val type: String,
    val scriptLanguage: String,
    val manifestUri: String,
    val payloadUri: String?,
    val payloadInline: String?,
    val iconUrl: String?,
    val website: String? = null,
    val readme: String? = null,
    val notes: String? = null,
    val description: String?,
    val author: String?,
    val isNsfw: Boolean,
    val tags: List<String> = emptyList(),
    val permissions: List<String> = emptyList(),
    val userConfig: SeanimeUserConfig? = null
) {
    fun toManifest(): SeanimeManifest = SeanimeManifest(
        id = id,
        name = name,
        version = version,
        semverConstraint = semverConstraint,
        lang = lang,
        type = type,
        icon = iconUrl,
        website = website,
        readme = readme,
        notes = notes,
        isNsfw = isNsfw,
        scriptLanguage = scriptLanguage,
        manifestUri = manifestUri,
        author = author,
        description = description,
        tags = tags,
        permissions = permissions,
        userConfig = userConfig
    )
}

enum class SeanimeUpdateReason {
    NEWER_VERSION,
    CONTENT_CHANGED
}

/**
 * Represents an available update for an installed Seanime extension.
 */
data class SeanimeExtensionUpdate(
    val installed: InstalledSeanimeExtension,
    val remote: SeanimeRemoteExtension,
    val reason: SeanimeUpdateReason = SeanimeUpdateReason.NEWER_VERSION,
    val remoteHash: String? = null,
    val repoUrl: String? = null,
    val isCompatible: Boolean = true,
    val isBreakingChange: Boolean = false,
    internal val prefetchedScript: String? = null
)

/**
 * Per-item outcome when applying batch extension updates.
 */
sealed class SeanimeUpdateResult {
    data class Success(
        val update: SeanimeExtensionUpdate,
        val installed: InstalledSeanimeExtension
    ) : SeanimeUpdateResult()

    data class Failure(
        val update: SeanimeExtensionUpdate,
        val error: Throwable
    ) : SeanimeUpdateResult()
}

enum class SeanimeInvalidReason {
    INVALID_MANIFEST,
    MISSING_PAYLOAD,
    INVALID_PAYLOAD,
    USER_CONFIG_REQUIRED,
    UNSUPPORTED_TYPE
}

/**
 * Diagnostic entry for an extension directory that failed validation or lacks required config.
 */
data class SeanimeInvalidExtension(
    val id: String,
    val directoryPath: String,
    val reason: SeanimeInvalidReason,
    val message: String,
    val manifest: SeanimeManifest? = null
)

// ── Shared Media Context (OnlineStream & Torrent Providers) ──────────────────

@Serializable
data class SeanimeFuzzyDate(
    val year: Int = 0,
    val month: Int? = null,
    val day: Int? = null
)

@Serializable
data class SeanimeMedia(
    val id: Int = 0,
    val idMal: Int? = null,
    val status: String? = null,
    val format: String? = null,
    val englishTitle: String? = null,
    val romajiTitle: String = "",
    val episodeCount: Int = -1,
    val absoluteSeasonOffset: Int = 0,
    val synonyms: List<String> = emptyList(),
    val isAdult: Boolean = false,
    val startDate: SeanimeFuzzyDate? = null
)

// ── OnlineStream Provider (Anime Streaming) ──────────────────────────────────

@Serializable
data class SeanimeAnimeSettings(
    val episodeServers: List<String> = emptyList(),
    val supportsDub: Boolean = false
)

@Serializable
data class SeanimeAnimeSearchResult(
    val id: String,
    val title: String,
    val url: String = "",
    val subOrDub: String = "sub"
)

@Serializable
data class SeanimeEpisodeDetails(
    val id: String,
    val number: Float = 0f,
    val url: String = "",
    val title: String? = null
)

@Serializable
data class SeanimeVideoSubtitle(
    val id: String = "",
    val url: String = "",
    val language: String = "",
    val isDefault: Boolean = false
)

@Serializable
data class SeanimeVideoSource(
    val url: String,
    val type: String = "unknown",
    val quality: String = "",
    val label: String? = null,
    val subtitles: List<SeanimeVideoSubtitle> = emptyList()
)

@Serializable
data class SeanimeEpisodeServer(
    val server: String = "",
    val headers: Map<String, String> = emptyMap(),
    val videoSources: List<SeanimeVideoSource> = emptyList()
)

// ── Anime Torrent Provider ───────────────────────────────────────────────────

@Serializable
data class SeanimeTorrentSettings(
    val canSmartSearch: Boolean = false,
    val smartSearchFilters: List<String> = emptyList(),
    val supportsAdult: Boolean = false,
    val type: String = "main"
)

@Serializable
data class SeanimeTorrent(
    val provider: String? = null,
    val name: String,
    val date: String = "",
    val size: Long = 0L,
    val formattedSize: String = "",
    val seeders: Int = 0,
    val leechers: Int = 0,
    val downloadCount: Int = 0,
    val link: String = "",
    val downloadUrl: String = "",
    val magnetLink: String? = null,
    val infoHash: String? = null,
    val resolution: String? = null,
    val isBatch: Boolean = false,
    val episodeNumber: Int = -1,
    val releaseGroup: String? = null,
    val isBestRelease: Boolean = false,
    val confirmed: Boolean = false
)

@Serializable
data class SeanimeTorrentSearchOptions(
    val media: SeanimeMedia = SeanimeMedia(),
    val query: String
)

@Serializable
data class SeanimeTorrentSmartSearchOptions(
    val media: SeanimeMedia = SeanimeMedia(),
    val query: String = "",
    val batch: Boolean = false,
    val episodeNumber: Int = 0,
    val resolution: String = "",
    val anidbAID: Int = 0,
    val anidbEID: Int = 0,
    val bestReleases: Boolean = false
)

// ── Custom Source Provider ───────────────────────────────────────────────────

@Serializable
data class SeanimeCustomSourceSettings(
    val supportsAnime: Boolean = false,
    val supportsManga: Boolean = false
)

@Serializable
data class SeanimeCustomSourceTitle(
    val romaji: String? = null,
    val english: String? = null,
    val native: String? = null,
    val userPreferred: String? = null
) {
    fun bestTitle(): String =
        english?.takeIf { it.isNotBlank() }
            ?: romaji?.takeIf { it.isNotBlank() }
            ?: userPreferred?.takeIf { it.isNotBlank() }
            ?: native.orEmpty()
}

@Serializable
data class SeanimeCustomSourceCoverImage(
    val extraLarge: String? = null,
    val large: String? = null,
    val medium: String? = null,
    val color: String? = null
) {
    fun bestImage(): String? =
        extraLarge?.takeIf { it.isNotBlank() }
            ?: large?.takeIf { it.isNotBlank() }
            ?: medium?.takeIf { it.isNotBlank() }
}

@Serializable
data class SeanimeCustomSourceMedia(
    val id: Int = 0,
    val title: SeanimeCustomSourceTitle? = null,
    val coverImage: SeanimeCustomSourceCoverImage? = null,
    val bannerImage: String? = null,
    val description: String? = null,
    val format: String? = null,
    val status: String? = null,
    val episodes: Int? = null,
    val chapters: Int? = null,
    val genres: List<String> = emptyList(),
    val meanScore: Int? = null,
    val seasonYear: Int? = null,
    val synonyms: List<String> = emptyList()
)

@Serializable
data class SeanimeCustomSourceMetadata(
    val id: Int = 0,
    val siteUrl: String? = null,
    val description: String? = null,
    val image: String? = null,
    val episodeCount: Int? = null
)

@Serializable
data class SeanimeCustomSourceListResponse(
    val media: JsonArray? = null,
    val mediaItems: List<SeanimeCustomSourceMedia> = emptyList(),
    val page: Int = 1,
    val totalPages: Int = 1,
    val total: Int = 0,
    val pageInfo: JsonElement? = null
)
