# seanime-kit Maven Repository (`mvn-repo`)

This branch hosts the published Maven artifacts for **`com.github.verizonkert:seanime-kit`** and **`com.github.verizonkert:seanime-kit-anilist`** so Android and Kotlin/JVM projects can resolve them directly via Gradle or Apache Maven without Maven Central, JitPack, or a GitHub Packages token.

Artifacts are automatically published here by [`.github/workflows/publish.yml`](https://github.com/verizonkert/seanime-kit/blob/main/.github/workflows/publish.yml) with `keep_files: true`, preserving previous versions alongside new releases.

## Usage

### Gradle (Kotlin DSL)

Add the repository to `settings.gradle.kts` (or `build.gradle.kts`):
```kotlin
dependencyResolutionManagement {
    repositories {
        maven { url = uri("https://raw.githubusercontent.com/verizonkert/seanime-kit/mvn-repo/") }
    }
}
```

Add the dependency (pick one):
```kotlin
dependencies {
    // Option 1: Headless extension engine only
    implementation("com.github.verizonkert:seanime-kit:0.3.2")

    // Option 2: Headless extension engine + AniList metadata & ChapterDownloader
    // implementation("com.github.verizonkert:seanime-kit-anilist:0.3.2")
}
```

### Apache Maven (`pom.xml`)

```xml
<repositories>
    <repository>
        <id>seanime-kit-mvn-repo</id>
        <url>https://raw.githubusercontent.com/verizonkert/seanime-kit/mvn-repo/</url>
    </repository>
</repositories>

<dependencies>
    <dependency>
        <groupId>com.github.verizonkert</groupId>
        <artifactId>seanime-kit</artifactId>
        <version>0.3.2</version>
    </dependency>
</dependencies>
```

## Contents

- `com/github/verizonkert/seanime-kit/<version>/` — `.jar`, `.pom`, `.module`, and checksums (`.md5`, `.sha1`, `.sha256`, `.sha512`)
- `com/github/verizonkert/seanime-kit-anilist/<version>/` — `.jar`, `.pom`, `.module`, and checksums
- `com/github/verizonkert/seanime-kit/maven-metadata.xml` & `com/github/verizonkert/seanime-kit-anilist/maven-metadata.xml` — Published version metadata

For source code and full documentation, see the [`main`](https://github.com/verizonkert/seanime-kit/tree/main) branch and [Wiki](https://github.com/verizonkert/seanime-kit/wiki).
