package com.seanimekit

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SeanimeKitTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val sampleProviderJs = """
        class Provider {
            getSettings() {
                return {
                    supportsMultiLanguage: true,
                    supportsMultiScanlator: false
                };
            }

            async search(opts) {
                const $ = LoadDoc('<div class="card"><a href="/manga/solo"><img src="https://img.example/solo.jpg"/><span>Solo Leveling</span></a></div>');
                const results = [];
                $(".card").each((_, el) => {
                    results.push({
                        id: el.find("a").attr("href"),
                        title: el.find("span").text(),
                        image: el.find("img").attr("src"),
                        synonyms: ["Ore dake Level Up na Ken"]
                    });
                });
                return results;
            }

            async findChapters(mangaId) {
                return [
                    {
                        id: mangaId + "/ch-1",
                        url: "https://example.com" + mangaId + "/ch-1",
                        title: "Chapter 1",
                        chapter: "1",
                        index: 0,
                        language: "fr"
                    }
                ];
            }

            async findChapterPages(chapterId) {
                return [
                    {
                        url: "https://cdn.example.com/1.jpg",
                        index: 0,
                        headers: { "Referer": "https://example.com/" }
                    }
                ];
            }
        }
    """.trimIndent()

    @Test
    fun `runtime executes provider search, LoadDoc, chapters, and pages`() = runBlocking {
        val runtime = SeanimeJsRuntime(sampleProviderJs)

        val settings = runtime.getSettings()
        assertTrue(settings.supportsMultiLanguage)

        val searchResults = runtime.search("Solo Leveling")
        assertEquals(1, searchResults.size)
        assertEquals("/manga/solo", searchResults[0].id)
        assertEquals("Solo Leveling", searchResults[0].title)

        val chapters = runtime.findChapters("/manga/solo")
        assertEquals(1, chapters.size)
        assertEquals("Chapter 1", chapters[0].title)
        assertEquals("fr", chapters[0].language)

        val pages = runtime.findChapterPages("/manga/solo/ch-1")
        assertEquals(1, pages.size)
        assertEquals("https://cdn.example.com/1.jpg", pages[0].url)
        assertEquals("https://example.com/", pages[0].headers["Referer"])
    }

    @Test
    fun `kit manager installs, discovers, and loads SeanimeSource`() = runBlocking {
        val manager = SeanimeKitManager(tempFolder.newFolder("seanime"))
        val manifest = SeanimeManifest(
            id = "test.animesama",
            name = "AnimeSama",
            version = "1.0.0",
            lang = "fr",
            baseUrl = "https://anime-sama.fr"
        )

        manager.installExtension(manifest, sampleProviderJs)
        val installed = manager.listInstalled()
        assertEquals(1, installed.size)

        val source = manager.getOrLoadSource(installed.first())
        val searchResults = source.search("Solo Leveling")
        assertEquals(1, searchResults.size)

        val details = source.getMangaDetails("/manga/solo", enrichWithAniList = false)
        assertEquals("Solo Leveling", details.title)
        assertEquals("https://img.example/solo.jpg", details.image)

        val chapters = source.getChapters("/manga/solo")
        assertEquals(1, chapters.size)

        val pages = source.getPages(chapters[0].id)
        assertEquals(1, pages.size)
        assertEquals("https://example.com/", pages[0].headers["Referer"])
    }

    @Test
    fun `repo parser keeps only manga-provider and drops anime, torrent, and plugins`() {
        val marketplaceJson = """
            [
              {
                "id": "animesama-manga",
                "name": "AnimeSama",
                "version": "1.0.0",
                "type": "manga-provider",
                "language": "javascript",
                "lang": "fr",
                "payloadURI": "https://raw.githubusercontent.com/example/provider.js"
              },
              {
                "id": "gogoanime",
                "name": "Gogoanime",
                "version": "1.0.0",
                "type": "onlinestream-provider",
                "language": "javascript",
                "payloadURI": "https://raw.githubusercontent.com/example/anime.js"
              },
              {
                "id": "nyaa",
                "name": "Nyaa",
                "version": "1.0.0",
                "type": "anime-torrent-provider",
                "language": "javascript",
                "payloadURI": "https://raw.githubusercontent.com/example/nyaa.js"
              },
              {
                "id": "discord-rpc",
                "name": "Discord RPC",
                "version": "1.0.0",
                "type": "plugin",
                "language": "javascript",
                "payloadURI": "https://raw.githubusercontent.com/example/plugin.js"
              }
            ]
        """.trimIndent()

        val filtered = SeanimeRepoParser.parseMarketplace(marketplaceJson)
        assertEquals(1, filtered.size)
        assertEquals("animesama-manga", filtered[0].id)
        assertEquals("manga-provider", filtered[0].type)
        assertEquals("fr", filtered[0].lang)
    }

    @Test
    fun `runtime transpiles and executes TypeScript provider like cubari`() = runBlocking {
        val tsProvider = """
            /// <reference path="../manga-provider.d.ts" />
            interface QueryOptions {
                query: string;
                year?: number;
            }
            type SearchResult = {
                id: string;
                title: string;
                image?: string;
            };

            let globalRsCache: any[] | null = null;

            class Provider {
                private apiBase: string = "https://cubari.moe";

                getSettings(): { supportsMultiLanguage: boolean } {
                    return { supportsMultiLanguage: false };
                }

                async search({ query }: QueryOptions): Promise<SearchResult[]> {
                    const cache = new Map<string, any[]>();
                    const hasYear = query.length > 0 ? 1 : 0
                    const synonyms: string[] = hasYear === 1 ? [query] : []
                    globalRsCache = cache.size === 0 ? [{ id: "cubari-1", title: query, image: "https://img/1.jpg" }] : [];
                    const list = (globalRsCache as SearchResult[]);
                    return list.map((item: SearchResult, idx?: number) => ({
                        id: item.id,
                        title: item.title + (idx === 0 ? "" : " #"),
                        image: item.image,
                        synonyms
                    }));
                }

                async findChapters(id: string): Promise<any[]> {
                    const chap = { url: "https://cubari.moe/read/test/1" };
                    return [{
                        id: id + "/1",
                        url: chap.url ? chap.url.replace("https://cubari.moe", "") : "",
                        title: "Ch 1",
                        chapter: "1",
                        index: 0
                    }];
                }

                async findChapterPages(id: string): Promise<any[]> {
                    return [{ url: "https://cubari.moe/p/1.png", index: 0, headers: { "Referer": "https://cubari.moe/" } }];
                }
            }
        """.trimIndent()

        val runtime = SeanimeJsRuntime(tsProvider, isTypeScript = true)
        val results = runtime.search("Cubari Test")
        assertEquals(1, results.size)
        assertEquals("cubari-1", results[0].id)
        assertEquals("Cubari Test", results[0].title)

        val chapters = runtime.findChapters("cubari-1")
        assertEquals(1, chapters.size)
        assertEquals("Ch 1", chapters[0].title)

        val pages = runtime.findChapterPages("cubari-1/1")
        assertEquals(1, pages.size)
        assertEquals("https://cubari.moe/p/1.png", pages[0].url)
    }
}
