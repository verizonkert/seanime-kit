# seanime-kit

A standalone, headless Kotlin/JVM library for running Seanime-compatible JavaScript and TypeScript extensions (`manga-provider`, `onlinestream-provider`, `anime-torrent-provider`, and `custom-source`) in any JVM or Android app, with automatic, no-login AniList metadata enrichment.

> **Documentation:** Read the full guides, architecture, and API reference in the **[SeanimeKit Wiki](https://github.com/verizonkert/seanime-kit/wiki)**.

## Features

### 1. All 4 Headless Seanime Provider Types
- **Manga (`SeanimeSource`)**: `search`, `getMangaDetails`, `getChapters` (with language/scanlator/sort options), `getPages` (stably ordered by `index`).
- **Anime Streaming (`SeanimeAnimeSource`)**: `search`, `getEpisodes`, `getEpisodeServer`, `getAllEpisodeServers`.
- **Anime Torrents (`SeanimeTorrentSource`)**: `search`, `smartSearch`, `getLatest`, `getTorrentInfoHash`, `getTorrentMagnetLink`.
- **Custom Sources (`SeanimeCustomSource`)**: `listAnimePaged`, `listMangaPaged`, `getAnime`, `getManga`, `getAnimeDetails`, `getMangaDetails`, `getAnimeMetadata`, `getAnimeWithRelations`, plus typed convenience models (`SeanimeCustomSourceMedia`, `SeanimeCustomSourceMetadata`).
*(Desktop UI `plugin` entries are skipped by design.)*

### 2. Marketplace, Filtering, Sorting & Capabilities
- **Repository Parser (`SeanimeRepoParser`)**: Supports both `payloadURI` and `manifestURI`-only marketplace feeds, HTTP `ETag` / `Last-Modified` (`304 Not Modified`) caching (`clearRepositoryCache()`, `forceRefresh`), `fetchRepositories()` multi-repo merging, automatic transient `IOException` retries, `10 MiB` response cap, `tags`, `permissions`, `userConfig`, `isNSFW`, and throwing (`...OrThrow`) vs non-throwing fetch APIs.
- **Catalog Filter & Sort**: Filter by `types`, `languages` (with `includeMultiLanguage`), `tags`, `scriptLanguages`, `excludeNsfw`/`nsfwOnly`, `author`, `query`, `requiresConfig`; sort by `NAME`, `LANGUAGE`, `TYPE`, `AUTHOR`, or SemVer `VERSION`; extract case-normalized facets (`availableLanguages`, `availableTags`, `availableTypes`).
- **Unified Capabilities (`getCapabilities()`)**: Combines manifest flags with provider `getSettings(strict = true)` (`supportsMultiLanguage`, `supportsMultiScanlator`, `episodeServers`, `supportsDub`, `canSmartSearch`, `smartSearchFilters`, `supportsAdult`, `supportsAnime`, `supportsManga`, `settingsError`).
- **Result Helpers**: Chapter filter/sort (`SeanimeChapterSort.CHAPTER`, `INDEX`, `UPDATED_AT`, `RATING`) and torrent filter/sort (`SeanimeTorrentFilter`, `SeanimeTorrentSort`), keeping missing values last in both directions.

### 3. Sandboxed JS/TS Runtime & Host Shims
- **TypeScript Support (`TypeScriptStripper`)**: Strips `interface`, `type`, `enum`, `export`, rest parameters, type predicates, angle-bracket casts, and handles nested template literals — no Node.js or `esbuild` required.
- **Pooled QuickJS Engine (`SeanimeJsRuntime`)**: Reuses a single-threaded VM per extension (`Closeable`), serialized with `callMutex` and bounded by async `callTimeoutMs` *(QuickJS does not interrupt synchronous infinite loops mid-instruction)*.
- **Seanime Host Shims**: `fetch()` (OkHttp, domain-migration redirect preservation, `maxResponseBytes` cap, optional `urlFilter`), `LoadDoc()` (Jsoup Cheerio-style selector), `CryptoJS` (`MD5`, `SHA1/256/512`, `HmacSHA256/512`, `AES`), `$store`, `$getUserPreference`, `{{placeholder}}` substitution with `userConfig` defaults, `$scannerUtils`, `$habari.parse`, `URL`, `URLSearchParams`, `FormData`, `Buffer`, and `$sleep`.

### 4. Extension Lifecycle & Manga Enrichment
- **Extension Manager (`SeanimeKitManager : Closeable`)**: Staged installs with backup/rollback and `$store` preservation, reversible post-install rollback (`canRollback`, `rollback`), startup recovery for leftover temp folders, sanitized-ID collision detection, enable/disable (`disabled.json`), validation, selective reload, single & multi-repo SemVer + SHA-256 hash update checks (`checkForUpdates`, `appVersion` / `semverConstraint` filtering, `isBreakingChange`), per-item batch results (`updateExtensions`, `updateAllWithResults`, `includeBreaking`), and `onPersistenceError` reporting.
- **Automatic Manga Enrichment (`AniListMetadataEnricher`)**: Fills missing `description`, `genres`, `status`, `author`, `artist`, `rating`, and fallback cover images via AniList's public GraphQL API with **no user login required**.

### 5. Optional AniList Discovery & Metadata Module (`seanime-kit-anilist`)
- **Headless AniList Client (`AniListMangaClient`)**: Fetches `Trending Manga` (JP), `Trending Manhwa` (KR), `Trending Manhua` (CN), genre-filtered discovery, AniList search, full media details (`author`, `artist`, `startDateLabel`, `chapters`, `volumes`, `format`, `rankings`, `idMal`, `siteUrl`, `popularity`, `favourites`, `synonyms`), **Characters**, **Relations**, and **Recommendations** with zero UI dependencies.
- **Source Matching**: `findSourceCandidates()`, `pickBestMatch()`, and `loadChaptersForMedia()` match AniList entries to any `SeanimeSource` (with English/Romaji fallback) so you can build any custom UI on top.
- **Chapter Downloader (`ChapterDownloader`)**: Headless single-chapter (`downloadChapter`) and concurrent bulk-chapter (`downloadChapters`) downloads with `SeanimeChapterPage.headers` forwarding, atomic page writes, `chapter.json` completion markers, and offline helpers (`isChapterDownloaded`, `getDownloadedPageFiles`, `deleteDownloadedChapter`).
- **No Hardcoded Repo URLs**: Neither library hardcodes a marketplace URL—your app passes any `repoUrl` to `SeanimeRepoParser` and `SeanimeKitManager`.

## Architecture & Modules

| Module | Artifact | Description |
| :--- | :--- | :--- |
| **`:` (root)** | `com.github.verizonkert:seanime-kit:0.3.2` | Headless-only extension engine (QuickJS runtime, repo parser, manager, providers, filter/sort). |
| **`:anilist`** | `com.github.verizonkert:seanime-kit-anilist:0.3.2` | Optional headless AniList metadata & source-matching client (includes `seanime-kit` via `api`). |

## Installation

### GitHub Maven Repository (`mvn-repo`)
Add the repository to `settings.gradle.kts`:
```kotlin
dependencyResolutionManagement {
    repositories {
        mavenCentral()
        maven { url = uri("https://raw.githubusercontent.com/verizonkert/seanime-kit/mvn-repo") }
    }
}
```
Add **one** of the dependencies depending on your app:
```kotlin
dependencies {
    // Option 1: Headless extension engine only (bring your own metadata + UI)
    implementation("com.github.verizonkert:seanime-kit:0.3.2")

    // Option 2: Headless extension engine + AniList metadata client (bring your own custom UI)
    // implementation("com.github.verizonkert:seanime-kit-anilist:0.3.2")
}
```

### Local Maven (`publishToMavenLocal`)
```bash
./gradlew publishToMavenLocal
```
Then add `mavenLocal()` to repositories and depend on `com.github.verizonkert:seanime-kit:0.3.2` or `com.github.verizonkert:seanime-kit-anilist:0.3.2`.

## Quick Usage

```kotlin
import com.seanimekit.*
import java.io.File

suspend fun example() {
    val manager = SeanimeKitManager(File("extensions/seanime"))

    // 1. Fetch supported extensions and filter/sort them
    val all = SeanimeRepoParser.fetchExtensions(
        "https://raw.githubusercontent.com/Bas1874/Seanime-Marketplace/main/Marketplace/Main.json"
    )
    val englishManga = all.filterAndSort(
        SeanimeExtensionFilter(
            types = setOf(SeanimeExtensionType.MANGA_PROVIDER),
            languages = setOf("en"),
            excludeNsfw = true
        ),
        sortBy = SeanimeExtensionSort.NAME
    )

    // 2. Install & inspect capabilities
    val installed = manager.installFromRemote(englishManga.first())
    val caps = manager.getCapabilities(installed)

    // 3. Search, fetch enriched manga details, chapters, and pages
    val source = manager.getOrLoadSource(installed)
    val results = source.search("Solo Leveling")
    val details = source.getMangaDetails(results.first().id)
    val chapters = source.getChapters(results.first().id).filterAndSort(ascending = true)
    val pages = source.getPages(chapters.first().id)
}
```

### Using `seanime-kit-anilist` (Optional AniList Discovery + Chapter Downloads)
```kotlin
import com.seanimekit.anilist.AniListMangaClient
import com.seanimekit.anilist.ChapterDownloader
import java.io.File

suspend fun discoverAndDownload(source: SeanimeSource, downloadsDir: File) {
    val anilist = AniListMangaClient()
    val sections = anilist.fetchDiscoverSections(genre = "Action")
    val first = sections.first().items.first()
    val extras = anilist.fetchMediaExtras(first.id) // characters, relations, recommendations
    val match = anilist.loadChaptersForMedia(first, source)

    // Single or bulk chapter download (forwards page headers automatically)
    val downloader = ChapterDownloader()
    downloader.downloadChapters(source, first.title, match.chapters.take(5), downloadsDir, concurrency = 2)
}
```

## Documentation & Wiki

Full documentation, examples, and API references are available in the **[SeanimeKit Wiki](https://github.com/verizonkert/seanime-kit/wiki)**:
- [Quick Start](https://github.com/verizonkert/seanime-kit/wiki/Quick-Start)
- [API Reference](https://github.com/verizonkert/seanime-kit/wiki/API-Reference)
- [Host API Bindings](https://github.com/verizonkert/seanime-kit/wiki/06-Host-API-Bindings)
- [Extension Management](https://github.com/verizonkert/seanime-kit/wiki/08-Extension-Management)
- [Source API, Filtering & Capabilities](https://github.com/verizonkert/seanime-kit/wiki/09-Source-API)
- [App Integration Guide](https://github.com/verizonkert/seanime-kit/wiki/13-App-Integration)
