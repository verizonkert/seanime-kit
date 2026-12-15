package com.seanimekit

import kotlinx.serialization.Serializable

/**
 * Manifest describing an installed Seanime-compatible JS manga provider.
 */
@Serializable
data class SeanimeManifest(
    val id: String,
    val name: String,
    val version: String = "1.0.0",
    val lang: String = "all",
    val icon: String? = null,
    val isNsfw: Boolean = false,
    val baseUrl: String = "",
    val scriptLanguage: String = "javascript"
)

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
    val lang: String,
    val type: String,
    val scriptLanguage: String,
    val manifestUri: String,
    val payloadUri: String?,
    val payloadInline: String?,
    val iconUrl: String?,
    val description: String?,
    val author: String?,
    val isNsfw: Boolean
) {
    fun toManifest(): SeanimeManifest = SeanimeManifest(
        id = id,
        name = name,
        version = version,
        lang = lang,
        icon = iconUrl,
        isNsfw = isNsfw,
        scriptLanguage = scriptLanguage
    )
}
