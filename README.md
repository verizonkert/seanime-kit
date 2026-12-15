# seanime-kit

A standalone Kotlin/JVM library for running Seanime-compatible JavaScript manga providers (`provider.js`) in any JVM or Android app, with strict `manga-provider` marketplace filtering and automatic, no-login AniList metadata enrichment.

## Features

- **Sandboxed QuickJS Runtime (`SeanimeJsRuntime`)**: Executes Seanime `provider.js` scripts with `fetch()` (OkHttp), `LoadDoc()` (Jsoup Cheerio-style selector), and `console` shims.
- **Manga-Only Marketplace Parser (`SeanimeRepoParser`)**: Parses Seanime Marketplace JSON indexes (e.g. `Seanime-Marketplace`) or single `manifest.json` files and filters strictly to `type == "manga-provider"` (ignoring anime streams, torrents, and UI plugins).
- **Full Manga Details (`AniListMetadataEnricher`)**: Automatically enriches `description`, `genres`, `status`, `author`, `artist`, `rating`, and fallback cover images via AniList's public GraphQL API with **no user login required**.
- **Extension Manager (`SeanimeKitManager`)**: Installs, discovers, caches, and uninstalls extensions in any directory (`java.io.File`).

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
Add the dependency:
```kotlin
dependencies {
    implementation("com.github.verizonkert:seanime-kit:0.1.5")
}
```

### Local Maven (`publishToMavenLocal`)
```bash
./gradlew publishToMavenLocal
```
Then add `mavenLocal()` to repositories and depend on `com.github.verizonkert:seanime-kit:0.1.0`.

## Quick Usage

```kotlin
import com.seanimekit.SeanimeKitManager
import com.seanimekit.SeanimeRepoParser
import java.io.File

suspend fun example() {
    val manager = SeanimeKitManager(File("extensions/seanime"))

    // 1. Fetch only manga-provider extensions from a Seanime Marketplace URL
    val mangaExtensions = SeanimeRepoParser.fetchMangaExtensions(
        "https://raw.githubusercontent.com/Bas1874/Seanime-Marketplace/refs/heads/main/Marketplace/Main.json"
    )

    // 2. Install one locally (or use installFromManifestUrl(url))
    val installed = manager.installFromRemote(mangaExtensions.first())
    val source = manager.getOrLoadSource(installed)

    // 3. Search, fetch enriched manga details, chapters, and pages
    val results = source.search("Solo Leveling")
    val details = source.getMangaDetails(results.first().id) // enriched via AniList
    val chapters = source.getChapters(results.first().id)
    val pages = source.getPages(chapters.first().id)
}
```
