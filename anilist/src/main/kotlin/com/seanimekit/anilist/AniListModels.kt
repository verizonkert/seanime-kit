package com.seanimekit.anilist

import com.seanimekit.SeanimeChapterDetails
import com.seanimekit.SeanimeMangaDetails
import com.seanimekit.SeanimeSearchResult

/**
 * A ranking badge from AniList (e.g. `#4 Highest Rated`, `#1 1997`).
 */
data class AniListRanking(
    val rank: Int,
    val type: String,
    val context: String,
    val year: Int? = null,
    val allTime: Boolean = false
) {
    /** Formatted badge label such as `"#4 Highest Rated"` or `"#1 1997"`. */
    fun toDisplayLabel(): String = when {
        allTime && type.equals("RATED", ignoreCase = true) -> "#$rank Highest Rated"
        allTime && type.equals("POPULAR", ignoreCase = true) -> "#$rank Most Popular"
        year != null && type.equals("RATED", ignoreCase = true) -> "#$rank $year"
        else -> "#$rank ${context.replaceFirstChar { it.uppercase() }}"
    }
}

/**
 * Manga/media metadata returned by AniList.
 *
 * Designed as a headless data model so host apps can render any custom UI.
 */
data class AniListMedia(
    val id: Int,
    val idMal: Int? = null,
    val title: String,
    val romajiTitle: String? = null,
    val englishTitle: String? = null,
    val nativeTitle: String? = null,
    val synonyms: List<String> = emptyList(),
    val description: String? = null,
    val status: String? = null,
    val format: String? = null,
    val chapters: Int? = null,
    val volumes: Int? = null,
    val coverImage: String? = null,
    val coverImageExtraLarge: String? = null,
    val bannerImage: String? = null,
    val genres: List<String> = emptyList(),
    val averageScore: Int? = null,
    val meanScore: Int? = null,
    val popularity: Int? = null,
    val favourites: Int? = null,
    val year: Int? = null,
    val startMonth: Int? = null,
    val startDay: Int? = null,
    val startDateLabel: String? = null,
    val countryOfOrigin: String? = null,
    val siteUrl: String? = null,
    val rankings: List<AniListRanking> = emptyList(),
    val author: String? = null,
    val artist: String? = null
) {
    /**
     * Converts this AniList entry into a [SeanimeMangaDetails] seed object
     * suitable for display or passing into extension-backed detail views.
     */
    fun toSeanimeMangaDetails(): SeanimeMangaDetails = SeanimeMangaDetails(
        id = "anilist:$id",
        title = title,
        description = description,
        author = author,
        artist = artist,
        genres = genres,
        status = status,
        image = coverImage,
        rating = averageScore?.let { it / 10f }
    )
}

/**
 * A character entry associated with an AniList media item.
 */
data class AniListCharacter(
    val name: String,
    val image: String? = null,
    val role: String? = null,
    val age: String? = null
)

/**
 * A related media entry (e.g. Adaptation, Sequel, Side Story) for an AniList item.
 */
data class AniListRelation(
    val relationType: String,
    val seasonLabel: String? = null,
    val media: AniListMedia,
    val isManga: Boolean
)

/**
 * Supplementary AniList details (characters, relations, recommendations) for a media entry.
 */
data class AniListMediaExtras(
    val characters: List<AniListCharacter> = emptyList(),
    val relations: List<AniListRelation> = emptyList(),
    val recommendations: List<AniListMedia> = emptyList()
)

/**
 * A titled horizontal/grid section for a custom Discover screen.
 */
data class AniListDiscoverSection(
    val title: String,
    val items: List<AniListMedia>
)

/**
 * Result of matching an [AniListMedia] against a [com.seanimekit.SeanimeSource].
 */
data class AniListSourceMatch(
    val media: AniListMedia,
    val candidates: List<SeanimeSearchResult>,
    val bestMatch: SeanimeSearchResult?,
    val chapters: List<SeanimeChapterDetails>
)
