package com.seanimekit.sample

import com.seanimekit.SeanimeKitManager
import com.seanimekit.SeanimeRepoParser
import kotlinx.coroutines.runBlocking
import java.io.File

private const val DEFAULT_MARKETPLACE_URL =
    "https://raw.githubusercontent.com/Bas1874/Seanime-Marketplace/refs/heads/main/Marketplace/Main.json"

fun main(args: Array<String>) = runBlocking {
    val workDir = File(System.getProperty("java.io.tmpdir"), "seanime-kit-sample")
    val manager = SeanimeKitManager(workDir)

    val command = args.getOrNull(0)?.lowercase() ?: "help"

    when (command) {
        "list" -> {
            val repoUrl = args.getOrNull(1) ?: DEFAULT_MARKETPLACE_URL
            println("Fetching manga-provider extensions from:\n  $repoUrl\n")
            val extensions = SeanimeRepoParser.fetchMangaExtensions(repoUrl)
            println("Found ${extensions.size} manga-provider extension(s):")
            extensions.forEachIndexed { idx, ext ->
                println("  ${idx + 1}. [${ext.id}] ${ext.name} (${ext.lang}, ${ext.scriptLanguage}, v${ext.version})")
            }
        }

        "test" -> {
            val target = args.getOrNull(1) ?: error("Usage: test <extensionId|manifestUrl> [query]")
            val query = args.drop(2).joinToString(" ").ifBlank { "Solo Leveling" }

            val installed = if (target.startsWith("http://") || target.startsWith("https://")) {
                println("Installing from manifest URL: $target")
                manager.installFromManifestUrl(target)
            } else {
                println("Looking up '$target' in default marketplace...")
                val all = SeanimeRepoParser.fetchMangaExtensions(DEFAULT_MARKETPLACE_URL)
                val match = all.firstOrNull { it.id.equals(target, ignoreCase = true) }
                    ?: error("Extension '$target' not found in marketplace (use 'list' to see IDs)")
                manager.installFromRemote(match)
            }

            val source = manager.getOrLoadSource(installed)
            println("\nLoaded: ${source.manifest.name} (${source.manifest.scriptLanguage})")

            println("\n--- Searching for: \"$query\" ---")
            val results = source.search(query)
            println("Found ${results.size} result(s)")
            results.take(5).forEachIndexed { i, r ->
                println("  ${i + 1}. ${r.title} [id=${r.id}]")
            }

            val first = results.firstOrNull() ?: return@runBlocking

            println("\n--- Fetching Manga Details (with AniList enrichment) ---")
            val details = source.getMangaDetails(first.id, enrichWithAniList = true)
            println("  Title:  ${details.title}")
            println("  Author: ${details.author ?: "Unknown"} | Artist: ${details.artist ?: "Unknown"}")
            println("  Status: ${details.parsedStatus()} | Rating: ${details.rating ?: "N/A"}")
            println("  Genres: ${details.genres.joinToString(", ").ifBlank { "None" }}")
            println("  Cover:  ${details.image ?: "None"}")
            println("  Desc:   ${details.description?.take(160)?.replace("\n", " ") ?: "None"}...")

            println("\n--- Fetching Chapters ---")
            val chapters = source.getChapters(first.id)
            println("Found ${chapters.size} chapter(s)")
            chapters.take(5).forEach { ch ->
                println("  • ${ch.title.ifBlank { "Chapter ${ch.chapter}" }} (ch=${ch.chapter}, id=${ch.id})")
            }

            val firstChapter = chapters.firstOrNull() ?: return@runBlocking
            println("\n--- Fetching Pages for: ${firstChapter.title.ifBlank { "Chapter ${firstChapter.chapter}" }} ---")
            val pages = source.getPages(firstChapter.id)
            println("Found ${pages.size} page(s)")
            pages.take(3).forEach { p ->
                println("  [${p.index}] ${p.imageUrlSafe()} headers=${p.headers}")
            }
        }

        "test-all" -> {
            val repoUrl = args.getOrNull(1) ?: DEFAULT_MARKETPLACE_URL
            val query = args.getOrNull(2) ?: "Solo Leveling"
            val extensions = SeanimeRepoParser.fetchMangaExtensions(repoUrl)
            println("Testing ${extensions.size} manga-provider extensions with query=\"$query\"...\n")

            var fullPass = 0
            var searchOnly = 0
            var emptySearch = 0
            var failed = 0
            val failures = mutableListOf<String>()

            for ((idx, ext) in extensions.withIndex()) {
                val prefix = "[${idx + 1}/${extensions.size}] ${ext.id} (${ext.lang}, ${ext.scriptLanguage})"
                val outcome = runCatching {
                    kotlinx.coroutines.withTimeout(20_000L) {
                        val installed = manager.installFromRemote(ext)
                        val source = manager.getOrLoadSource(installed)
                        val results = source.search(query)
                        if (results.isEmpty()) {
                            "EMPTY_SEARCH"
                        } else {
                            val chaps = runCatching { source.getChapters(results.first().id) }.getOrNull()
                            if (chaps.isNullOrEmpty()) {
                                "SEARCH_OK(${results.size})_NO_CHAPS"
                            } else {
                                val pages = runCatching { source.getPages(chaps.first().id) }.getOrNull()
                                if (pages.isNullOrEmpty()) {
                                    "CHAPS_OK(${chaps.size})_NO_PAGES"
                                } else {
                                    "FULL_PASS(res=${results.size},ch=${chaps.size},pg=${pages.size})"
                                }
                            }
                        }
                    }
                }

                outcome.onSuccess { status ->
                    when {
                        status.startsWith("FULL_PASS") -> {
                            fullPass++
                            println("PASS  $prefix -> $status")
                        }
                        status == "EMPTY_SEARCH" -> {
                            emptySearch++
                            println("ZERO  $prefix -> 0 results for '$query' (no error)")
                        }
                        else -> {
                            searchOnly++
                            println("PART  $prefix -> $status")
                        }
                    }
                }.onFailure { err ->
                    failed++
                    val msg = (err.message ?: err::class.simpleName ?: "error").lines().firstOrNull().orEmpty()
                    println("FAIL  $prefix -> $msg")
                    failures.add("${ext.id}: $msg")
                }
            }

            println("\n=== SUMMARY (${extensions.size} extensions) ===")
            println("  Full pass (search+chapters+pages): $fullPass")
            println("  Partial (search or chapters only): $searchOnly")
            println("  Ran cleanly, 0 results for query:  $emptySearch")
            println("  Errors / Timeouts:                 $failed")
            if (failures.isNotEmpty()) {
                println("\nFailures:")
                failures.forEach { println("  - $it") }
            }
        }

        "strip" -> {
            val target = args.getOrNull(1) ?: error("Usage: strip <extensionId>")
            val all = SeanimeRepoParser.fetchMangaExtensions(DEFAULT_MARKETPLACE_URL)
            val match = all.firstOrNull { it.id.equals(target, ignoreCase = true) }
                ?: error("Extension '$target' not found")
            val installed = manager.installFromRemote(match)
            val stripped = com.seanimekit.TypeScriptStripper.strip(installed.scriptContent)
            val lines = stripped.lines()
            val from = (args.getOrNull(2)?.toIntOrNull() ?: 305).coerceAtLeast(1)
            val to = (args.getOrNull(3)?.toIntOrNull() ?: 330).coerceAtMost(lines.size)
            for (ln in from..to) {
                println(String.format("%4d: %s", ln, lines[ln - 1]))
            }
        }

        else -> {
            println(
                """
                seanime-kit test app

                Commands:
                  list [marketplaceUrl]                  List all manga-provider extensions
                  test <extensionId|manifestUrl> [query] Install, search, fetch details/chapters/pages

                Examples:
                  .\gradlew.bat :sample:run --args="list"
                  .\gradlew.bat :sample:run --args="test cubari Solo Leveling"
                """.trimIndent()
            )
        }
    }
}

private fun com.seanimekit.SeanimeChapterPage.imageUrlSafe(): String = url
