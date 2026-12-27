package com.seanimekit

/**
 * Sort order for Seanime extension lists (marketplace or installed).
 */
enum class SeanimeExtensionSort {
    NAME,
    LANGUAGE,
    TYPE,
    AUTHOR,
    VERSION
}

/**
 * Filter criteria for Seanime extension lists (marketplace or installed).
 */
data class SeanimeExtensionFilter(
    val types: Set<SeanimeExtensionType> = emptySet(),
    val languages: Set<String> = emptySet(),
    val includeMultiLanguage: Boolean = false,
    val tags: Set<String> = emptySet(),
    val scriptLanguages: Set<String> = emptySet(),
    val excludeNsfw: Boolean = false,
    val nsfwOnly: Boolean = false,
    val author: String? = null,
    val query: String? = null,
    val requiresConfig: Boolean? = null
)

/**
 * Unified capability summary combining manifest metadata and provider `getSettings()` flags.
 */
data class SeanimeExtensionCapabilities(
    val id: String,
    val name: String,
    val type: SeanimeExtensionType,
    val lang: String,
    val isNsfw: Boolean,
    val requiresConfig: Boolean,
    val tags: List<String> = emptyList(),
    val permissions: List<String> = emptyList(),
    val supportsMultiLanguage: Boolean = false,
    val supportsMultiScanlator: Boolean = false,
    val episodeServers: List<String> = emptyList(),
    val supportsDub: Boolean = false,
    val canSmartSearch: Boolean = false,
    val smartSearchFilters: List<String> = emptyList(),
    val supportsAdult: Boolean = false,
    val torrentProviderType: String? = null,
    val supportsAnime: Boolean = false,
    val supportsManga: Boolean = false,
    val settingsError: String? = null
)

private fun matchesExtensionFilter(
    id: String,
    name: String,
    type: SeanimeExtensionType,
    lang: String,
    scriptLanguage: String,
    isNsfw: Boolean,
    author: String?,
    description: String?,
    tags: List<String>,
    requiresConfig: Boolean,
    filter: SeanimeExtensionFilter
): Boolean {
    if (filter.types.isNotEmpty() && type !in filter.types) return false
    if (filter.languages.isNotEmpty()) {
        val allowed = filter.languages.map { it.lowercase() }.toSet()
        val lowerLang = lang.lowercase()
        val isMulti = filter.includeMultiLanguage && (lowerLang == "multi" || lowerLang == "all")
        if (lowerLang !in allowed && !isMulti) return false
    }
    if (filter.tags.isNotEmpty()) {
        val requiredTags = filter.tags.map { it.lowercase() }.toSet()
        val extTags = tags.map { it.lowercase() }.toSet()
        if (extTags.intersect(requiredTags).isEmpty()) return false
    }
    if (filter.scriptLanguages.isNotEmpty()) {
        val allowed = filter.scriptLanguages.map { it.lowercase() }.toSet()
        if (scriptLanguage.lowercase() !in allowed) return false
    }
    if (filter.excludeNsfw && isNsfw) return false
    if (filter.nsfwOnly && !isNsfw) return false
    if (!filter.author.isNullOrBlank() && !author.orEmpty().contains(filter.author, ignoreCase = true)) {
        return false
    }
    if (filter.requiresConfig != null && requiresConfig != filter.requiresConfig) return false
    if (!filter.query.isNullOrBlank()) {
        val q = filter.query.trim()
        val matchesText = name.contains(q, ignoreCase = true) ||
            id.contains(q, ignoreCase = true) ||
            description.orEmpty().contains(q, ignoreCase = true) ||
            author.orEmpty().contains(q, ignoreCase = true) ||
            tags.any { it.contains(q, ignoreCase = true) }
        if (!matchesText) return false
    }
    return true
}

internal fun compareSemVer(a: String, b: String): Int {
    fun splitCoreAndPre(ver: String): Pair<List<Int>, List<String>> {
        val clean = ver.trim().removePrefix("v").removePrefix("V").substringBefore('+')
        val dashIdx = clean.indexOf('-')
        val coreStr = if (dashIdx >= 0) clean.substring(0, dashIdx) else clean
        val preStr = if (dashIdx >= 0) clean.substring(dashIdx + 1) else ""
        val core = coreStr.split('.').map { it.toIntOrNull() ?: 0 }
        val pre = if (preStr.isBlank()) emptyList() else preStr.split('.').filter { it.isNotEmpty() }
        return core to pre
    }

    val (ca, pa) = splitCoreAndPre(a)
    val (cb, pb) = splitCoreAndPre(b)
    val maxCore = maxOf(ca.size, cb.size)
    for (i in 0 until maxCore) {
        val va = ca.getOrElse(i) { 0 }
        val vb = cb.getOrElse(i) { 0 }
        if (va != vb) return va.compareTo(vb)
    }
    if (pa.isEmpty() && pb.isEmpty()) return 0
    if (pa.isEmpty()) return 1   // release > prerelease
    if (pb.isEmpty()) return -1  // prerelease < release

    val maxPre = maxOf(pa.size, pb.size)
    for (i in 0 until maxPre) {
        val ia = pa.getOrNull(i) ?: return -1
        val ib = pb.getOrNull(i) ?: return 1
        val na = ia.toIntOrNull()
        val nb = ib.toIntOrNull()
        val cmp = when {
            na != null && nb != null -> na.compareTo(nb)
            na != null -> -1 // numeric identifiers < non-numeric
            nb != null -> 1
            else -> ia.compareTo(ib)
        }
        if (cmp != 0) return cmp
    }
    return 0
}

private fun compareVersions(a: String, b: String): Int = compareSemVer(a, b)

fun List<SeanimeRemoteExtension>.filterAndSort(
    filter: SeanimeExtensionFilter = SeanimeExtensionFilter(),
    sortBy: SeanimeExtensionSort = SeanimeExtensionSort.NAME,
    ascending: Boolean = true
): List<SeanimeRemoteExtension> {
    val filtered = filter { ext ->
        matchesExtensionFilter(
            id = ext.id,
            name = ext.name,
            type = SeanimeExtensionType.fromTypeName(ext.type),
            lang = ext.lang,
            scriptLanguage = ext.scriptLanguage,
            isNsfw = ext.isNsfw,
            author = ext.author,
            description = ext.description,
            tags = ext.tags,
            requiresConfig = ext.userConfig?.requiresConfig == true,
            filter = filter
        )
    }
    val comparator = when (sortBy) {
        SeanimeExtensionSort.NAME -> compareBy<SeanimeRemoteExtension> { it.name.lowercase() }
        SeanimeExtensionSort.LANGUAGE -> compareBy<SeanimeRemoteExtension> { it.lang.lowercase() }.thenBy { it.name.lowercase() }
        SeanimeExtensionSort.TYPE -> compareBy<SeanimeRemoteExtension> { it.type.lowercase() }.thenBy { it.name.lowercase() }
        SeanimeExtensionSort.AUTHOR -> compareBy<SeanimeRemoteExtension> { it.author.orEmpty().lowercase() }.thenBy { it.name.lowercase() }
        SeanimeExtensionSort.VERSION -> Comparator<SeanimeRemoteExtension> { a, b -> compareVersions(a.version, b.version) }
            .thenBy { it.name.lowercase() }
    }
    return filtered.sortedWith(if (ascending) comparator else comparator.reversed())
}

@JvmName("filterAndSortInstalled")
fun List<InstalledSeanimeExtension>.filterAndSort(
    filter: SeanimeExtensionFilter = SeanimeExtensionFilter(),
    sortBy: SeanimeExtensionSort = SeanimeExtensionSort.NAME,
    ascending: Boolean = true
): List<InstalledSeanimeExtension> {
    val filtered = filter { ext ->
        val m = ext.manifest
        matchesExtensionFilter(
            id = m.id,
            name = m.name,
            type = m.extensionType(),
            lang = m.lang,
            scriptLanguage = m.scriptLanguage,
            isNsfw = m.isNsfw,
            author = m.author,
            description = m.description,
            tags = m.tags,
            requiresConfig = m.userConfig?.requiresConfig == true,
            filter = filter
        )
    }
    val comparator = when (sortBy) {
        SeanimeExtensionSort.NAME -> compareBy<InstalledSeanimeExtension> { it.manifest.name.lowercase() }
        SeanimeExtensionSort.LANGUAGE -> compareBy<InstalledSeanimeExtension> { it.manifest.lang.lowercase() }.thenBy { it.manifest.name.lowercase() }
        SeanimeExtensionSort.TYPE -> compareBy<InstalledSeanimeExtension> { it.manifest.type.lowercase() }.thenBy { it.manifest.name.lowercase() }
        SeanimeExtensionSort.AUTHOR -> compareBy<InstalledSeanimeExtension> { it.manifest.author.orEmpty().lowercase() }.thenBy { it.manifest.name.lowercase() }
        SeanimeExtensionSort.VERSION -> Comparator<InstalledSeanimeExtension> { a, b -> compareVersions(a.manifest.version, b.manifest.version) }
            .thenBy { it.manifest.name.lowercase() }
    }
    return filtered.sortedWith(if (ascending) comparator else comparator.reversed())
}

fun List<SeanimeRemoteExtension>.availableLanguages(): List<String> =
    map { it.lang.trim() }.filter { it.isNotBlank() }.distinctBy { it.lowercase() }.sortedBy { it.lowercase() }

fun List<SeanimeRemoteExtension>.availableTags(): List<String> =
    flatMap { it.tags }.map { it.trim() }.filter { it.isNotBlank() }.distinctBy { it.lowercase() }.sortedBy { it.lowercase() }

fun List<SeanimeRemoteExtension>.availableTypes(): List<SeanimeExtensionType> =
    map { SeanimeExtensionType.fromTypeName(it.type) }.distinct().sortedBy { it.typeName }

@JvmName("availableInstalledLanguages")
fun List<InstalledSeanimeExtension>.availableLanguages(): List<String> =
    map { it.manifest.lang.trim() }.filter { it.isNotBlank() }.distinctBy { it.lowercase() }.sortedBy { it.lowercase() }

@JvmName("availableInstalledTags")
fun List<InstalledSeanimeExtension>.availableTags(): List<String> =
    flatMap { it.manifest.tags }.map { it.trim() }.filter { it.isNotBlank() }.distinctBy { it.lowercase() }.sortedBy { it.lowercase() }

@JvmName("availableInstalledTypes")
fun List<InstalledSeanimeExtension>.availableTypes(): List<SeanimeExtensionType> =
    map { it.manifest.extensionType() }.distinct().sortedBy { it.typeName }

/**
 * Queries unified capabilities for an installed extension by combining manifest metadata
 * with provider `getSettings()`.
 */
suspend fun SeanimeKitManager.getCapabilities(ext: InstalledSeanimeExtension): SeanimeExtensionCapabilities {
    val m = ext.manifest
    val type = m.extensionType()
    return when (type) {
        SeanimeExtensionType.MANGA_PROVIDER -> {
            val res = runCatching { getOrLoadSource(ext).getSettings(strict = true) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            val s = res.getOrDefault(SeanimeSettings())
            SeanimeExtensionCapabilities(
                id = m.id,
                name = m.name,
                type = type,
                lang = m.lang,
                isNsfw = m.isNsfw,
                requiresConfig = m.userConfig?.requiresConfig == true,
                tags = m.tags,
                permissions = m.permissions,
                supportsMultiLanguage = s.supportsMultiLanguage,
                supportsMultiScanlator = s.supportsMultiScanlator,
                settingsError = res.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            )
        }
        SeanimeExtensionType.ONLINESTREAM_PROVIDER -> {
            val res = runCatching { getOrLoadAnimeSource(ext).getSettings(strict = true) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            val s = res.getOrDefault(SeanimeAnimeSettings())
            SeanimeExtensionCapabilities(
                id = m.id,
                name = m.name,
                type = type,
                lang = m.lang,
                isNsfw = m.isNsfw,
                requiresConfig = m.userConfig?.requiresConfig == true,
                tags = m.tags,
                permissions = m.permissions,
                episodeServers = s.episodeServers,
                supportsDub = s.supportsDub,
                settingsError = res.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            )
        }
        SeanimeExtensionType.ANIME_TORRENT_PROVIDER -> {
            val res = runCatching { getOrLoadTorrentSource(ext).getSettings(strict = true) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            val s = res.getOrDefault(SeanimeTorrentSettings())
            SeanimeExtensionCapabilities(
                id = m.id,
                name = m.name,
                type = type,
                lang = m.lang,
                isNsfw = m.isNsfw,
                requiresConfig = m.userConfig?.requiresConfig == true,
                tags = m.tags,
                permissions = m.permissions,
                canSmartSearch = s.canSmartSearch,
                smartSearchFilters = s.smartSearchFilters,
                supportsAdult = s.supportsAdult,
                torrentProviderType = s.type,
                settingsError = res.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            )
        }
        SeanimeExtensionType.CUSTOM_SOURCE -> {
            val res = runCatching { getOrLoadCustomSource(ext).getSettings(strict = true) }
                .onFailure { if (it is kotlinx.coroutines.CancellationException) throw it }
            val s = res.getOrDefault(SeanimeCustomSourceSettings())
            SeanimeExtensionCapabilities(
                id = m.id,
                name = m.name,
                type = type,
                lang = m.lang,
                isNsfw = m.isNsfw,
                requiresConfig = m.userConfig?.requiresConfig == true,
                tags = m.tags,
                permissions = m.permissions,
                supportsAnime = s.supportsAnime,
                supportsManga = s.supportsManga,
                settingsError = res.exceptionOrNull()?.let { it.message ?: it::class.simpleName }
            )
        }
        SeanimeExtensionType.UNKNOWN -> {
            SeanimeExtensionCapabilities(
                id = m.id,
                name = m.name,
                type = type,
                lang = m.lang,
                isNsfw = m.isNsfw,
                requiresConfig = m.userConfig?.requiresConfig == true,
                tags = m.tags,
                permissions = m.permissions
            )
        }
    }
}

// ── Chapter Filter & Sort Helpers ────────────────────────────────────────────

enum class SeanimeChapterSort {
    INDEX,
    CHAPTER,
    UPDATED_AT,
    RATING
}

fun List<SeanimeChapterDetails>.availableChapterLanguages(): List<String> =
    mapNotNull { it.language?.trim()?.takeIf(String::isNotBlank) }.distinct().sorted()

fun List<SeanimeChapterDetails>.availableScanlators(): List<String> =
    mapNotNull { it.scanlator?.trim()?.takeIf(String::isNotBlank) }.distinct().sorted()

private inline fun <T, K : Comparable<K>> compareMissingLast(
    ascending: Boolean,
    crossinline selector: (T) -> K?
): Comparator<T> = Comparator { a, b ->
    val ka = selector(a)
    val kb = selector(b)
    when {
        ka == null && kb == null -> 0
        ka == null -> 1
        kb == null -> -1
        ascending -> ka.compareTo(kb)
        else -> kb.compareTo(ka)
    }
}

fun List<SeanimeChapterDetails>.filterAndSort(
    language: String? = null,
    scanlator: String? = null,
    sortBy: SeanimeChapterSort = SeanimeChapterSort.CHAPTER,
    ascending: Boolean = true
): List<SeanimeChapterDetails> {
    val filtered = filter { ch ->
        (language.isNullOrBlank() || ch.language.equals(language, ignoreCase = true)) &&
            (scanlator.isNullOrBlank() || ch.scanlator.equals(scanlator, ignoreCase = true))
    }
    val comparator = when (sortBy) {
        SeanimeChapterSort.INDEX -> compareBy<SeanimeChapterDetails> { if (ascending) it.index else -it.index }
        SeanimeChapterSort.CHAPTER -> compareMissingLast<SeanimeChapterDetails, Double>(ascending) {
            it.chapter.toDoubleOrNull()
        }.thenBy { if (ascending) it.index else -it.index }
            .thenBy { it.title.lowercase() }
        SeanimeChapterSort.UPDATED_AT -> compareMissingLast<SeanimeChapterDetails, String>(ascending) {
            it.updatedAt?.trim()?.takeIf(String::isNotBlank)
        }.thenBy { it.index }
        SeanimeChapterSort.RATING -> compareMissingLast<SeanimeChapterDetails, Float>(ascending) {
            it.rating
        }.thenBy { it.index }
    }
    return filtered.sortedWith(comparator)
}

// ── Torrent Filter & Sort Helpers ────────────────────────────────────────────

enum class SeanimeTorrentSort {
    SEEDERS,
    SIZE,
    DATE,
    NAME,
    BEST_RELEASE
}

data class SeanimeTorrentFilter(
    val resolution: String? = null,
    val releaseGroup: String? = null,
    val minSeeders: Int = 0,
    val excludeBatch: Boolean = false,
    val confirmedOnly: Boolean = false,
    val query: String? = null
)

fun List<SeanimeTorrent>.filterAndSort(
    filter: SeanimeTorrentFilter = SeanimeTorrentFilter(),
    sortBy: SeanimeTorrentSort = SeanimeTorrentSort.SEEDERS,
    ascending: Boolean = false
): List<SeanimeTorrent> {
    val filtered = filter { t ->
        (filter.resolution.isNullOrBlank() ||
            t.resolution.equals(filter.resolution, ignoreCase = true) ||
            t.name.contains(filter.resolution, ignoreCase = true)) &&
            (filter.releaseGroup.isNullOrBlank() || t.releaseGroup.equals(filter.releaseGroup, ignoreCase = true)) &&
            t.seeders >= filter.minSeeders &&
            (!filter.excludeBatch || !t.isBatch) &&
            (!filter.confirmedOnly || t.confirmed) &&
            (filter.query.isNullOrBlank() || t.name.contains(filter.query, ignoreCase = true))
    }
    val comparator = when (sortBy) {
        SeanimeTorrentSort.SEEDERS -> compareBy<SeanimeTorrent> { if (ascending) it.seeders else -it.seeders }
            .thenBy { it.name.lowercase() }
        SeanimeTorrentSort.SIZE -> compareBy<SeanimeTorrent> { if (ascending) it.size else -it.size }
            .thenBy { -it.seeders }
        SeanimeTorrentSort.DATE -> compareMissingLast<SeanimeTorrent, String>(ascending) {
            it.date.trim().takeIf(String::isNotBlank)
        }.thenBy { -it.seeders }
        SeanimeTorrentSort.NAME -> compareBy<SeanimeTorrent> { it.name.lowercase() }
            .let { if (ascending) it else it.reversed() }
        SeanimeTorrentSort.BEST_RELEASE -> compareBy<SeanimeTorrent> { it.isBestRelease }
            .thenBy { it.confirmed }
            .thenBy { it.seeders }
            .let { if (ascending) it else it.reversed() }
    }
    return filtered.sortedWith(comparator)
}
