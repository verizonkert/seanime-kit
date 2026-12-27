package com.seanimekit

import kotlinx.coroutines.launch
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

    @Test
    fun `persistent store, user preferences, imageHeaders, and version check work across calls`() = runBlocking {
        val prefs = mutableMapOf("apiURL" to "https://custom.example")
        val jsWithStoreAndPrefs = """
            class Provider {
                async search(opts) {
                    const prev = ${'$'}store.get("count") || 0;
                    ${'$'}store.set("count", prev + 1);
                    ${'$'}storeUserPreference("lastQuery", opts.query);
                    return [{
                        id: "m1",
                        title: ${'$'}getUserPreference("apiURL") + " #" + (prev + 1),
                        image: "https://cdn.example/cover.jpg",
                        imageHeaders: { "Referer": "https://custom.example/" }
                    }];
                }
                async findChapters(id) { return []; }
                async findChapterPages(id) { return []; }
            }
        """.trimIndent()

        val manager = SeanimeKitManager(
            extensionsRoot = tempFolder.newFolder("ext-store"),
            getPreference = { _, k -> prefs[k] },
            setPreference = { _, k, v -> prefs[k] = v }
        )
        val installed = manager.installExtension(
            SeanimeManifest(id = "store.test", name = "StoreTest", version = "1.0.0"),
            jsWithStoreAndPrefs
        )
        val source = manager.getOrLoadSource(installed)

        val first = source.search("One Piece")
        assertEquals("https://custom.example #1", first[0].title)
        assertEquals("One Piece", prefs["lastQuery"])

        // Reload from disk to verify FileKeyValueStore persisted across calls/instances
        val manager2 = SeanimeKitManager(
            extensionsRoot = java.io.File(installed.directoryPath).parentFile,
            getPreference = { _, k -> prefs[k] },
            setPreference = { _, k, v -> prefs[k] = v }
        )
        val source2 = manager2.getOrLoadSource(manager2.listInstalled().first())
        val second = source2.search("Bleach")
        assertEquals("https://custom.example #2", second[0].title)

        val details = source2.getMangaDetails("m1", enrichWithAniList = false)
        assertEquals("https://custom.example/", details.imageHeaders["Referer"])

        assertTrue(SeanimeKitManager.isNewerVersion("1.2.0", "1.1.9"))
        assertTrue(!SeanimeKitManager.isNewerVersion("1.0.0", "1.0.0"))
    }

    @Test
    fun `CryptoJS hashes, HMAC, AES encrypt-decrypt, and manifest userConfig defaults work`() = runBlocking {
        val manifestJson = """
            {
              "id": "crypto-test",
              "name": "CryptoTest",
              "version": "1.0.0",
              "type": "manga-provider",
              "language": "javascript",
              "payload": "class Provider {}",
              "userConfig": {
                "requiresConfig": false,
                "fields": [
                  { "type": "text", "name": "apiBase", "label": "API", "default": "https://default.api" }
                ]
              }
            }
        """.trimIndent()

        val parsed = SeanimeRepoParser.parseMarketplace(manifestJson)
        assertEquals(1, parsed.size)
        assertEquals("https://default.api", parsed[0].userConfig?.fields?.firstOrNull()?.default)

        val cryptoProviderJs = """
            class Provider {
                async search(opts) {
                    const hash = CryptoJS.SHA256("hello").toString(CryptoJS.enc.Hex);
                    const hmac = CryptoJS.HmacSHA256("msg", "secret").toString();
                    const encPass = CryptoJS.AES.encrypt("Tarina Manga", "pass123").toString();
                    const decPass = CryptoJS.AES.decrypt(encPass, "pass123").toString(CryptoJS.enc.Utf8);

                    const key = CryptoJS.enc.Utf8.parse("1234567890123456");
                    const iv = CryptoJS.enc.Utf8.parse("6543210987654321");
                    const encKey = CryptoJS.AES.encrypt("RawAES", key, { iv: iv, mode: CryptoJS.mode.CBC });
                    const decKey = CryptoJS.AES.decrypt(encKey, key, { iv: iv, mode: CryptoJS.mode.CBC }).toString(CryptoJS.enc.Utf8);

                    const pref = ${'$'}getUserPreference("apiBase");
                    return [{
                        id: "c1",
                        title: [pref, decPass, decKey, hash.slice(0, 8), hmac.slice(0, 8)].join("|")
                    }];
                }
                async findChapters(id) {
                    return [{ id: "ch1", url: "u", title: "Ch 1", chapter: "1", index: 0, rating: 9.5 }];
                }
                async findChapterPages(id) { return []; }
            }
        """.trimIndent()

        val manager = SeanimeKitManager(tempFolder.newFolder("crypto-ext"))
        val installed = manager.installExtension(parsed[0].toManifest(), cryptoProviderJs)
        val source = manager.getOrLoadSource(installed)

        val results = source.search("test")
        assertEquals(1, results.size)
        // SHA256("hello") starts with 2cf24dba
        assertEquals("https://default.api|Tarina Manga|RawAES|2cf24dba", results[0].title.substringBeforeLast("|"))

        val chapters = source.getChapters("c1")
        assertEquals(9.5f, chapters[0].rating)
    }

    @Test
    fun `supports all 4 headless provider types while filtering out plugin`() = runBlocking {
        val marketplaceJson = """
            [
              { "id": "m1", "name": "Manga", "type": "manga-provider", "payload": "class Provider {}" },
              { "id": "a1", "name": "Anime", "type": "onlinestream-provider", "payload": "class Provider {}" },
              { "id": "t1", "name": "Torrent", "type": "anime-torrent-provider", "payload": "class Provider {}" },
              { "id": "c1", "name": "Custom", "type": "custom-source", "payload": "class Provider {}" },
              { "id": "p1", "name": "UI Plugin", "type": "plugin", "payload": "function init(){}" }
            ]
        """.trimIndent()

        val allSupported = SeanimeRepoParser.parseMarketplace(marketplaceJson, SeanimeRepoParser.SUPPORTED_TYPES)
        assertEquals(4, allSupported.size)
        assertEquals(listOf("m1", "a1", "t1", "c1"), allSupported.map { it.id })

        val manager = SeanimeKitManager(tempFolder.newFolder("all-types"))

        // 1. OnlineStream (Anime)
        val animeJs = """
            class Provider {
                getSettings() { return { episodeServers: ["vidstream"], supportsDub: true }; }
                async search(opts) { return [{ id: "ep-show", title: opts.query, url: "https://a/1", subOrDub: "both" }]; }
                async findEpisodes(id) { return [{ id: id + "/1", number: 1, url: "https://a/1/1", title: "Ep 1" }]; }
                async findEpisodeServer(ep, server) {
                    return {
                        server,
                        headers: { "Referer": "https://a/" },
                        videoSources: [{ url: "https://cdn.a/1.m3u8", type: "m3u8", quality: "1080p", subtitles: [] }]
                    };
                }
            }
        """.trimIndent()
        val animeExt = manager.installExtension(
            SeanimeManifest(id = "a1", name = "Anime", type = SeanimeRepoParser.ONLINESTREAM_PROVIDER_TYPE),
            animeJs
        )
        val animeSource = manager.getOrLoadAnimeSource(animeExt)
        assertTrue(animeSource.getSettings().supportsDub)
        val animeResults = animeSource.search("Naruto")
        assertEquals("ep-show", animeResults[0].id)
        val episodes = animeSource.getEpisodes("ep-show")
        assertEquals(1f, episodes[0].number)
        val server = animeSource.getEpisodeServer(episodes[0])!!
        assertEquals("vidstream", server.server)
        assertEquals("https://cdn.a/1.m3u8", server.videoSources[0].url)

        // 2. Anime Torrent
        val torrentJs = """
            class Provider {
                getSettings() { return { canSmartSearch: true, smartSearchFilters: ["resolution"], supportsAdult: false, type: "main" }; }
                async search(opts) { return [{ name: opts.query + " 1080p", date: "2026-01-01T00:00:00Z", size: 1024, formattedSize: "1 KB", seeders: 10, leechers: 2, downloadCount: 5, link: "https://t/1", downloadUrl: "", resolution: "1080p", isBatch: false, episodeNumber: 1, isBestRelease: true, confirmed: true }]; }
                async smartSearch(opts) { return this.search({ media: opts.media, query: opts.query + " " + opts.resolution }); }
                async getLatest() { return [{ name: "Latest", date: "", size: 0, formattedSize: "", seeders: 1, leechers: 0, downloadCount: 0, link: "", downloadUrl: "", isBestRelease: false, confirmed: false }]; }
                async getTorrentInfoHash(t) { return "deadbeef"; }
                async getTorrentMagnetLink(t) { return "magnet:?xt=urn:btih:deadbeef"; }
            }
        """.trimIndent()
        val torrentExt = manager.installExtension(
            SeanimeManifest(id = "t1", name = "Torrent", type = SeanimeRepoParser.ANIME_TORRENT_PROVIDER_TYPE),
            torrentJs
        )
        val torrentSource = manager.getOrLoadTorrentSource(torrentExt)
        assertTrue(torrentSource.getSettings().canSmartSearch)
        val torrents = torrentSource.search("Bleach")
        assertEquals("t1", torrents[0].provider)
        assertEquals("deadbeef", torrentSource.getTorrentInfoHash(torrents[0]))
        assertEquals("magnet:?xt=urn:btih:deadbeef", torrentSource.getTorrentMagnetLink(torrents[0]))
        assertEquals(1, torrentSource.getLatest().size)

        // 3. Custom Source
        val customJs = """
            class Provider {
                getSettings() { return { supportsAnime: true, supportsManga: true }; }
                async listAnime(search, page, perPage) { return { media: [{ id: 1, title: { romaji: search } }] }; }
                async listManga(search, page, perPage) { return { media: [{ id: 2, title: { romaji: search } }] }; }
            }
        """.trimIndent()
        val customExt = manager.installExtension(
            SeanimeManifest(id = "c1", name = "Custom", type = SeanimeRepoParser.CUSTOM_SOURCE_TYPE),
            customJs
        )
        val customSource = manager.getOrLoadCustomSource(customExt)
        assertTrue(customSource.getSettings().supportsAnime)
        assertTrue(customSource.listAnime("Test") != null)
        assertTrue(customSource.listManga("Test") != null)
    }

    @Test
    fun `reusable runtime, enable-disable persistence, selective reload, and invalid diagnostics work`() = runBlocking {
        val root = tempFolder.newFolder("lifecycle")
        val manager = SeanimeKitManager(root)

        val statefulJs = """
            class Provider {
                constructor() { this.calls = 0; }
                async search(opts) {
                    this.calls += 1;
                    return [{ id: "id-" + this.calls, title: opts.query + " #" + this.calls }];
                }
                async findChapters(id) { return []; }
                async findChapterPages(id) { return []; }
            }
        """.trimIndent()

        val ext = manager.installExtension(
            SeanimeManifest(id = "stateful", name = "Stateful"),
            statefulJs
        )
        val src = manager.getOrLoadSource(ext)

        // Same Provider instance is reused across calls
        assertEquals("Test #1", src.search("Test")[0].title)
        assertEquals("Test #2", src.search("Test")[0].title)

        // Selective reload disposes the old QuickJS runtime and starts fresh
        val reloaded = manager.reloadExtension("stateful")!!
        val srcAfterReload = manager.getOrLoadSource(reloaded)
        assertEquals("Test #1", srcAfterReload.search("Test")[0].title)

        // Disable / enable persists to disabled.json
        manager.disableExtension("stateful")
        assertTrue(!manager.isEnabled("stateful"))
        assertEquals(0, manager.listEnabled().size)
        assertEquals(1, manager.listDisabled().size)

        val manager2 = SeanimeKitManager(root)
        assertTrue(!manager2.isEnabled("stateful"))
        manager2.enableExtension("stateful")
        assertTrue(manager2.isEnabled("stateful"))

        // Invalid extension diagnostics (requiresConfig without value)
        manager2.installExtension(
            SeanimeManifest(
                id = "needs-cfg",
                name = "NeedsConfig",
                userConfig = SeanimeUserConfig(
                    requiresConfig = true,
                    fields = listOf(SeanimeUserConfigField(name = "apiKey", label = "API Key"))
                )
            ),
            "class Provider {}"
        )
        val invalids = manager2.listInvalidExtensions()
        assertEquals(1, invalids.size)
        assertEquals("needs-cfg", invalids[0].id)
        assertEquals(SeanimeInvalidReason.USER_CONFIG_REQUIRED, invalids[0].reason)

        manager2.unloadAll()
    }

    @Test
    fun `manifest parser captures semverConstraint, website, readme, notes, permissions, and select options`() {
        val manifestJson = """
            {
              "id": "full-meta",
              "name": "FullMeta",
              "version": "1.2.0",
              "semverConstraint": ">=2.0.0",
              "type": "manga-provider",
              "language": "javascript",
              "lang": "en",
              "website": "https://example.com",
              "readme": "https://example.com/README.md",
              "notes": "Initial release",
              "permissions": ["storage", "network"],
              "payload": "class Provider {}",
              "userConfig": {
                "version": 2,
                "requiresConfig": false,
                "fields": [
                  {
                    "type": "select",
                    "name": "quality",
                    "label": "Quality",
                    "options": [{ "value": "high", "label": "High" }],
                    "default": "high"
                  }
                ]
              }
            }
        """.trimIndent()

        val parsed = SeanimeRepoParser.parseMarketplace(manifestJson).first()
        assertEquals(">=2.0.0", parsed.semverConstraint)
        assertEquals("https://example.com", parsed.website)
        assertEquals("https://example.com/README.md", parsed.readme)
        assertEquals("Initial release", parsed.notes)
        assertEquals(listOf("storage", "network"), parsed.permissions)
        assertEquals(2, parsed.userConfig?.version)
        assertEquals("high", parsed.userConfig?.fields?.first()?.options?.first()?.value)
    }

    @Test
    fun `stripper handles rest params enums exports ternaries predicates and nested templates`() {
        val ts = """
            export interface Item {
                id: string;
            }
            export enum Weight {
                First,
                Title = 3.6,
                Five = 5,
                Six,
            }
            class Provider {
                log(...args: any[]) { return args.length; }
                pick(flag: boolean, val: unknown): "tv" | "movie" {
                    return flag ? val as string : "movie";
                }
                isTooLong(err: unknown): err is { code: "query_too_long" } {
                    return typeof err === "object" && err !== null;
                }
                classify(kind: string): string {
                    switch (kind) {
                        case "a":
                            return "A";
                        default:
                            return "OTHER";
                    }
                }
                loopAndCast(current: number, end: number): any[] {
                    while (current < end) {
                        const mapped = [1].map((x: number): number => (x + 1));
                        current += mapped.length;
                    }
                    const msg = `err: ${"$"}{current > 0 ? `n=${"$"}{current}` : ""}`;
                    return <Item[]>[{ id: msg }];
                }
            }
        """.trimIndent()

        val js = TypeScriptStripper.strip(ts)
        kotlinx.coroutines.runBlocking {
            com.dokar.quickjs.QuickJs.create(kotlinx.coroutines.Dispatchers.Unconfined).use { qjs ->
                qjs.evaluate<Any?>(
                    """
                    $js
                    const p = new Provider();
                    if (Weight.First !== 0 || Weight.Title !== 3.6 || Weight.Six !== 6) throw new Error("enum failed");
                    if (p.log(1, 2, 3) !== 3) throw new Error("rest failed");
                    if (p.pick(true, "tv") !== "tv") throw new Error("ternary as failed");
                    if (!p.isTooLong({ code: "query_too_long" })) throw new Error("predicate failed");
                    if (p.classify("z") !== "OTHER") throw new Error("default failed");
                    const res = p.loopAndCast(0, 1);
                    if (res.length !== 1 || res[0].id !== "err: n=1") throw new Error("loopAndCast failed: " + JSON.stringify(res));
                    """.trimIndent(),
                    asModule = false
                )
            }
        }
    }

    @Test
    fun `runtime provides scannerUtils title and matching helpers`() = runBlocking {
        val manifest = SeanimeManifest(
            id = "scanner-test",
            name = "Scanner Test",
            version = "1.0.0",
            lang = "en",
            type = "manga-provider",
            scriptLanguage = "javascript"
        )
        val script = """
            class Provider {
                getSettings() { return { supportsMultiLanguage: false, supportsMultiScanlator: false }; }
                async search(opts) {
                    const norm = ${'$'}scannerUtils.normalizeTitle(opts.query);
                    const smart = ${'$'}scannerUtils.buildSmartSearchTitles([opts.query]);
                    const best = ${'$'}scannerUtils.findBestMatch(opts.query, ["Other Title", "Solo Leveling Season 2"]);
                    return [{
                        id: norm.tokens.join("-"),
                        title: best + " (" + smart.titles.length + ")"
                    }];
                }
                async findChapters() { return []; }
                async findChapterPages() { return []; }
            }
        """.trimIndent()

        val manager = SeanimeKitManager(tempFolder.newFolder("scanner"))
        manager.installExtension(manifest, script)
        val source = manager.getOrLoadSource(manager.listInstalled().first())
        val results = source.search("Solo Leveling: Season 2")
        assertEquals(1, results.size)
        assertEquals("solo-leveling-season-2", results.first().id)
        assertTrue(results.first().title.startsWith("Solo Leveling Season 2"))
    }

    @Test
    fun `runtime provides habari parse metadata helper`() = runBlocking {
        val manifest = SeanimeManifest(
            id = "habari-test",
            name = "Habari Test",
            version = "1.0.0",
            lang = "en",
            type = "anime-torrent-provider",
            scriptLanguage = "javascript"
        )
        val script = """
            class Provider {
                getSettings() { return { canSmartSearch: false, smartSearchFilters: [], supportsAdult: false, type: "main" }; }
                async search(opts) {
                    const meta = ${'$'}habari.parse("[SubsPlease] Solo Leveling - 12 (1080p) [ABCD].mkv");
                    return [{
                        name: meta.title + "|" + meta.release_group + "|" + meta.video_resolution + "|" + (meta.episode_number[0] || ""),
                        hash: "abc",
                        link: "magnet:?xt=urn:btih:abc",
                        date: "",
                        size: 0,
                        seeders: 1,
                        leechers: 0,
                        downloads: 0,
                        isBestRelease: false,
                        confirmed: false
                    }];
                }
                async smartSearch() { return []; }
                async getTorrentInfoHash() { return ""; }
                async getTorrentMagnetLink() { return ""; }
                async getLatest() { return []; }
            }
        """.trimIndent()

        val manager = SeanimeKitManager(tempFolder.newFolder("habari"))
        manager.installExtension(manifest, script)
        val source = manager.getOrLoadTorrentSource(manager.listInstalled().first())
        val results = source.search("Solo Leveling")
        assertEquals(1, results.size)
        assertEquals("Solo Leveling|SubsPlease|1080p|12", results.first().name)
    }

    @Test
    fun `catalog filter sort facets and capabilities work across extension types`() = runBlocking {
        val json = """
            [
              {
                "id": "ext-b",
                "name": "Beta Manga",
                "version": "1.2.0",
                "type": "manga-provider",
                "lang": "en",
                "language": "javascript",
                "author": "Alice",
                "isNSFW": false,
                "tags": ["fast sources", "large library"],
                "payload": "class Provider { getSettings() { return { supportsMultiLanguage: true, supportsMultiScanlator: false }; } }"
              },
              {
                "id": "ext-a",
                "name": "Alpha Manga",
                "version": "2.0.0",
                "type": "manga-provider",
                "lang": "es",
                "language": "javascript",
                "author": "Bob",
                "isNSFW": true,
                "tags": ["manhwa"],
                "payload": "class Provider { getSettings() { return { supportsMultiLanguage: false, supportsMultiScanlator: false }; } }"
              },
              {
                "id": "ext-c",
                "name": "Gamma Torrent",
                "version": "1.0.0",
                "type": "anime-torrent-provider",
                "lang": "multi",
                "language": "javascript",
                "author": "Charlie",
                "tags": ["fast sources"],
                "userConfig": { "version": 1, "requiresConfig": true, "fields": [] },
                "payload": "class Provider { getSettings() { return { canSmartSearch: true, smartSearchFilters: [\"resolution\", \"episodeNumber\"], supportsAdult: false, type: \"main\" }; } }"
              }
            ]
        """.trimIndent()

        val all = SeanimeRepoParser.parseMarketplace(json, SeanimeRepoParser.SUPPORTED_TYPES)
        assertEquals(3, all.size)
        assertEquals(listOf("en", "es", "multi"), all.availableLanguages())
        assertEquals(listOf("fast sources", "large library", "manhwa"), all.availableTags())

        val filtered = all.filterAndSort(
            SeanimeExtensionFilter(
                types = setOf(SeanimeExtensionType.MANGA_PROVIDER),
                tags = setOf("fast sources"),
                excludeNsfw = true
            ),
            sortBy = SeanimeExtensionSort.NAME
        )
        assertEquals(listOf("ext-b"), filtered.map { it.id })

        val manager = SeanimeKitManager(tempFolder.newFolder("caps"))
        all.forEach { manager.installFromRemote(it) }
        val installed = manager.listInstalled()
        val installedTorrent = installed.first { it.manifest.id == "ext-c" }
        val caps = manager.getCapabilities(installedTorrent)
        assertTrue(caps.canSmartSearch)
        assertEquals(listOf("resolution", "episodeNumber"), caps.smartSearchFilters)
        assertTrue(caps.requiresConfig)
        assertEquals(listOf("fast sources"), caps.tags)
    }

    @Test
    fun `chapter and torrent filter sort helpers and runtime timeout work`() = runBlocking {
        val chapters = listOf(
            SeanimeChapterDetails(id = "2", title = "Ch 2", chapter = "2", language = "es", scanlator = "GroupB"),
            SeanimeChapterDetails(id = "10", title = "Ch 10", chapter = "10", language = "en", scanlator = "GroupA"),
            SeanimeChapterDetails(id = "1", title = "Ch 1", chapter = "1", language = "en", scanlator = "GroupA")
        )
        assertEquals(listOf("en", "es"), chapters.availableChapterLanguages())
        assertEquals(listOf("GroupA", "GroupB"), chapters.availableScanlators())
        assertEquals(listOf("1", "10"), chapters.filterAndSort(language = "en", ascending = true).map { it.id })

        val torrents = listOf(
            SeanimeTorrent(name = "Show 720p", size = 500, seeders = 10, resolution = "720p", isBatch = false, confirmed = true),
            SeanimeTorrent(name = "Show 1080p Batch", size = 5000, seeders = 50, resolution = "1080p", isBatch = true, confirmed = true),
            SeanimeTorrent(name = "Show 1080p", size = 1200, seeders = 30, resolution = "1080p", isBatch = false, confirmed = true)
        )
        val filteredTorrents = torrents.filterAndSort(
            SeanimeTorrentFilter(resolution = "1080p", excludeBatch = true, minSeeders = 5),
            sortBy = SeanimeTorrentSort.SEEDERS
        )
        assertEquals(listOf("Show 1080p"), filteredTorrents.map { it.name })

        val runtime = SeanimeJsRuntime(
            scriptContent = """
                class Provider {
                    getSettings() { return { supportsMultiLanguage: false, supportsMultiScanlator: false }; }
                    async search() { await ${'$'}sleep(500); return []; }
                    async findChapters() { return []; }
                    async findChapterPages() { return []; }
                }
            """.trimIndent(),
            callTimeoutMs = 50L
        )
        var timedOut = false
        try {
            runtime.search("test")
        } catch (_: kotlinx.coroutines.TimeoutCancellationException) {
            timedOut = true
        } finally {
            runtime.close()
        }
        assertTrue("Expected TimeoutCancellationException", timedOut)
    }

    @Test
    fun `chapters and pages sort stably by index and strictDecode throws on invalid json`() = runBlocking {
        val manager = SeanimeKitManager(tempFolder.newFolder("ordering"))
        val manifest = SeanimeManifest(id = "order.test", name = "Order Test", type = "manga-provider")
        val script = """
            class Provider {
                getSettings() { return { supportsMultiLanguage: false, supportsMultiScanlator: false }; }
                async search() { return []; }
                async findChapters() {
                    return [
                        { id: "c2", title: "Ch 2", chapter: "2", index: 2, updatedAt: "2025-01-02", rating: 4.0 },
                        { id: "c0", title: "Ch 0", chapter: "0", index: 0, updatedAt: "2025-01-01", rating: 5.0 },
                        { id: "c1", title: "Ch 1", chapter: "1", index: 1, updatedAt: "2025-01-03", rating: 3.0 }
                    ];
                }
                async findChapterPages() {
                    return [
                        { url: "https://img/2.jpg", index: 2 },
                        { url: "https://img/0.jpg", index: 0 },
                        { url: "https://img/1.jpg", index: 1 }
                    ];
                }
            }
        """.trimIndent()
        val ext = manager.installExtension(manifest, script)
        val source = manager.getOrLoadSource(ext)
        val chapters = source.getChapters("m1")
        assertEquals(listOf("c0", "c1", "c2"), chapters.map { it.id })
        assertEquals(listOf("c1", "c2", "c0"), chapters.filterAndSort(sortBy = SeanimeChapterSort.UPDATED_AT, ascending = false).map { it.id })
        assertEquals(listOf("c0", "c2", "c1"), chapters.filterAndSort(sortBy = SeanimeChapterSort.RATING, ascending = false).map { it.id })
        assertEquals(listOf("https://img/0.jpg", "https://img/1.jpg", "https://img/2.jpg"), source.getPages("c0").map { it.url })

        val strictRuntime = SeanimeJsRuntime(
            scriptContent = "class Provider { async search() { return 'not-an-array'; } }",
            strictDecode = true
        )
        var threw = false
        try {
            strictRuntime.search("q")
        } catch (_: IllegalStateException) {
            threw = true
        } finally {
            strictRuntime.close()
        }
        assertTrue("Expected strictDecode to throw on malformed result", threw)
    }

    @Test
    fun `custom source paged response metadata relations and id collision check work`() = runBlocking {
        val manager = SeanimeKitManager(tempFolder.newFolder("custom-and-collision"))
        val manifest = SeanimeManifest(id = "custom/one", name = "Custom One", type = "custom-source")
        val script = """
            class Provider {
                getSettings() { return { supportsAnime: true, supportsManga: false }; }
                async listAnime(search, page, perPage) {
                    return { media: [{ id: 1, title: { romaji: search } }], page: page, totalPages: 3, total: 42 };
                }
                async getAnimeMetadata(id) { return { id: id, siteUrl: "https://example.com/" + id }; }
                async getAnimeWithRelations(id) { return { id: id, relations: [] }; }
            }
        """.trimIndent()
        val ext = manager.installExtension(manifest, script)
        val cs = manager.getOrLoadCustomSource(ext)
        val paged = cs.listAnimePaged("Solo", page = 2, perPage = 10)
        assertEquals(2, paged.page)
        assertEquals(3, paged.totalPages)
        assertEquals(42, paged.total)
        assertEquals(1, paged.media?.size)
        assertTrue(cs.getAnimeMetadata(1) != null)
        assertTrue(cs.getAnimeWithRelations(1) != null)
        assertEquals("Solo", paged.mediaItems.first().title?.bestTitle())
        assertEquals("https://example.com/1", cs.getAnimeMetadataTyped(1)?.siteUrl)

        val animeExt = manager.installExtension(
            SeanimeManifest(id = "anime.dub", name = "Anime Dub", type = "onlinestream-provider"),
            "class Provider { getSettings() { return { episodeServers: [\"srv1\"], supportsDub: true }; } }"
        )
        val animeCaps = manager.getCapabilities(animeExt)
        assertTrue(animeCaps.supportsDub)
        assertEquals(listOf("srv1"), animeCaps.episodeServers)

        // Re-install same ID via directory swap
        val updatedAnime = manager.installExtension(
            SeanimeManifest(id = "anime.dub", name = "Anime Dub", version = "2.0.0", type = "onlinestream-provider"),
            "class Provider { getSettings() { return { episodeServers: [\"srv2\"], supportsDub: false }; } }"
        )
        assertEquals("2.0.0", updatedAnime.manifest.version)
        assertEquals(false, manager.getCapabilities(updatedAnime).supportsDub)

        var collisionCaught = false
        try {
            manager.installExtension(SeanimeManifest(id = "custom:one", name = "Collision", type = "custom-source"), script)
        } catch (_: IllegalStateException) {
            collisionCaught = true
        }
        assertTrue("Expected sanitized ID collision error", collisionCaught)

        val missingChapters = listOf(
            SeanimeChapterDetails(id = "special", title = "Special", chapter = "", updatedAt = null, rating = null),
            SeanimeChapterDetails(id = "c2", title = "Ch 2", chapter = "2", updatedAt = "2025-02-01", rating = 4.0f),
            SeanimeChapterDetails(id = "c1", title = "Ch 1", chapter = "1", updatedAt = "2025-01-01", rating = 5.0f)
        )
        assertEquals(listOf("c1", "c2", "special"), missingChapters.filterAndSort(sortBy = SeanimeChapterSort.CHAPTER, ascending = true).map { it.id })
        assertEquals(listOf("c2", "c1", "special"), missingChapters.filterAndSort(sortBy = SeanimeChapterSort.CHAPTER, ascending = false).map { it.id })
        assertEquals(listOf("c1", "c2", "special"), missingChapters.filterAndSort(sortBy = SeanimeChapterSort.RATING, ascending = false).map { it.id })
        assertEquals(listOf("c2", "c1", "special"), missingChapters.filterAndSort(sortBy = SeanimeChapterSort.RATING, ascending = true).map { it.id })

        val brokenExt = manager.installExtension(
            SeanimeManifest(id = "broken.settings", name = "Broken", type = "manga-provider"),
            "this is not valid js ((("
        )
        val brokenCaps = manager.getCapabilities(brokenExt)
        assertTrue(!brokenCaps.settingsError.isNullOrBlank())

        val malformedSettingsExt = manager.installExtension(
            SeanimeManifest(id = "bad.json.settings", name = "Bad Settings", type = "manga-provider"),
            "class Provider { getSettings() { return 'not-an-object'; } }"
        )
        val malformedCaps = manager.getCapabilities(malformedSettingsExt)
        assertTrue(!malformedCaps.settingsError.isNullOrBlank())

        // Simulate leftover .staging- and .backup- folders
        val rootDir = java.io.File(brokenExt.directoryPath).parentFile
        val stagingLeftover = java.io.File(rootDir, ".staging-broken.settings-123").apply { mkdirs() }
        java.io.File(stagingLeftover, "manifest.json").writeText("""{"id":"broken.settings","name":"Ghost"}""")
        java.io.File(stagingLeftover, "provider.js").writeText("class Provider {}")

        val backupOnlyDir = java.io.File(rootDir, ".backup-recovered.ext-456").apply { mkdirs() }
        java.io.File(backupOnlyDir, "manifest.json").writeText("""{"id":"recovered.ext","name":"Recovered","type":"manga-provider"}""")
        java.io.File(backupOnlyDir, "provider.js").writeText("class Provider {}")

        val discoveredIds = manager.listInstalled().map { it.manifest.id }
        assertTrue("Expected recovered.ext to be restored", "recovered.ext" in discoveredIds)
        assertEquals(1, discoveredIds.count { it == "broken.settings" })
        assertTrue(!stagingLeftover.exists())
        assertTrue(!backupOnlyDir.exists())

        // SemVer prerelease comparison
        assertTrue(SeanimeKitManager.isNewerVersion("1.0.0", "1.0.0-beta"))
        assertTrue(SeanimeKitManager.isNewerVersion("1.0.0-beta", "1.0.0-alpha"))
        assertTrue(SeanimeKitManager.isNewerVersion("1.0.0-alpha.1", "1.0.0-alpha"))
        assertTrue(!SeanimeKitManager.isNewerVersion("1.0.0-beta", "1.0.0"))

        // URL policy blocks disallowed URLs
        val restrictedRuntime = SeanimeJsRuntime(
            scriptContent = """
                class Provider {
                    getSettings() { return {}; }
                    async search() {
                        await fetch("http://127.0.0.1:8080/internal");
                        return [];
                    }
                    async findChapters() { return []; }
                    async findChapterPages() { return []; }
                }
            """.trimIndent(),
            urlFilter = { url -> !url.contains("127.0.0.1") }
        )
        var blocked = false
        try {
            restrictedRuntime.search("test")
        } catch (t: Throwable) {
            blocked = t.message.orEmpty().contains("blocked by host policy")
        } finally {
            restrictedRuntime.close()
        }
        assertTrue("Expected URL policy to block 127.0.0.1", blocked)

        // includeMultiLanguage + Closeable manager
        val multiFiltered = listOf(
            SeanimeRemoteExtension("e1", "En", "1.0.0", lang = "en", type = "manga-provider", scriptLanguage = "javascript", manifestUri = "", payloadUri = null, payloadInline = "x", iconUrl = null, description = null, author = null, isNsfw = false),
            SeanimeRemoteExtension("e2", "Multi", "1.0.0", lang = "multi", type = "manga-provider", scriptLanguage = "javascript", manifestUri = "", payloadUri = null, payloadInline = "x", iconUrl = null, description = null, author = null, isNsfw = false),
            SeanimeRemoteExtension("e3", "Es", "1.0.0", lang = "es", type = "manga-provider", scriptLanguage = "javascript", manifestUri = "", payloadUri = null, payloadInline = "x", iconUrl = null, description = null, author = null, isNsfw = false)
        ).filterAndSort(
            SeanimeExtensionFilter(languages = setOf("en"), includeMultiLanguage = true)
        )
        assertEquals(listOf("e1", "e2"), multiFiltered.map { it.id })
        manager.close()

        // {{placeholder}} substitution with configured value, escaping, and missing-value preservation
        val prefs = mapOf("api" to "https://api.example.com/v1?a=1&b='2'&x=${'$'}{1+1}\u2028ok")
        val placeholderManager = SeanimeKitManager(
            extensionsRoot = tempFolder.newFolder("placeholders"),
            getPreference = { _, key -> prefs[key] }
        )
        val placeholderExt = placeholderManager.installExtension(
            SeanimeManifest(
                id = "placeholder.test",
                name = "Placeholder Test",
                type = "manga-provider",
                userConfig = SeanimeUserConfig(
                    fields = listOf(
                        SeanimeUserConfigField(name = "api", default = "https://default.example.com"),
                        SeanimeUserConfigField(name = "domain", default = "https://fallback.example.com")
                    )
                )
            ),
            """
                class Provider {
                    getSettings() { return {}; }
                    async search() {
                        return [{
                            id: "{{api}}",
                            title: `{{api}}|{{domain}}|{{missing_key}}`
                        }];
                    }
                    async findChapters() { return []; }
                    async findChapterPages() { return []; }
                }
            """.trimIndent()
        )
        val placeholderRes = placeholderManager.getOrLoadSource(placeholderExt).search("q")
        assertEquals("https://api.example.com/v1?a=1&b='2'&x=${'$'}{1+1}\u2028ok", placeholderRes.first().id)
        assertEquals(
            "https://api.example.com/v1?a=1&b='2'&x=${'$'}{1+1}\u2028ok|https://fallback.example.com|{{missing_key}}",
            placeholderRes.first().title
        )
        placeholderManager.close()

        var fetchFailed = false
        try {
            SeanimeRepoParser.fetchExtensionsOrThrow("http://127.0.0.1:1/nonexistent")
        } catch (_: IllegalStateException) {
            fetchFailed = true
        }
        assertTrue("Expected fetchExtensionsOrThrow to throw on network failure", fetchFailed)

        // Preserve $store across extension updates + propagate checkForUpdates network failures
        val storeManager = SeanimeKitManager(tempFolder.newFolder("store-update"))
        val storeScriptV1 = """
            class Provider {
                getSettings() { return {}; }
                async search(opts) {
                    if (opts.query === "save") ${'$'}store.set("token", "secret-123");
                    return [{ id: "1", title: String(${'$'}store.get("token") || "") }];
                }
                async findChapters() { return []; }
                async findChapterPages() { return []; }
            }
        """.trimIndent()
        val installedV1 = storeManager.installExtension(
            SeanimeManifest(id = "store.ext", name = "Store Ext", version = "1.0.0", type = "manga-provider"),
            storeScriptV1
        )
        assertEquals("secret-123", storeManager.getOrLoadSource(installedV1).search("save").first().title)

        val installedV2 = storeManager.installExtension(
            SeanimeManifest(id = "store.ext", name = "Store Ext", version = "1.1.0", type = "manga-provider"),
            storeScriptV1
        )
        assertEquals("secret-123", storeManager.getOrLoadSource(installedV2).search("read").first().title)

        var updateCheckFailed = false
        try {
            storeManager.checkForUpdates("http://127.0.0.1:1/nonexistent")
        } catch (_: IllegalStateException) {
            updateCheckFailed = true
        }
        assertTrue("Expected checkForUpdates to propagate network failure", updateCheckFailed)
        storeManager.close()

        // Deterministic cancellation regression test on fetchExtensions using local ServerSocket
        val server = java.net.ServerSocket(0)
        val serverThread = Thread {
            runCatching { server.accept().use { kotlinx.coroutines.runBlocking { kotlinx.coroutines.delay(5000) } } }
        }.apply { isDaemon = true; start() }
        var cancelled = false
        val cancelJob = launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                SeanimeRepoParser.fetchExtensions("http://127.0.0.1:${server.localPort}/slow")
            } catch (e: kotlinx.coroutines.CancellationException) {
                cancelled = true
                throw e
            }
        }
        kotlinx.coroutines.delay(80)
        cancelJob.cancel()
        cancelJob.join()
        runCatching { server.close() }
        serverThread.interrupt()
        assertTrue("Expected fetchExtensions to throw CancellationException", cancelled)

        // getAllEpisodeServers, maxResponseBytes, onPersistenceError on corrupt load, and case-normalized facets
        val multiServerExt = SeanimeManifest(id = "anime.multi", name = "Anime Multi", type = "onlinestream-provider")
        var persistedErr: Throwable? = null
        val multiMgr = SeanimeKitManager(
            extensionsRoot = tempFolder.newFolder("readme-features"),
            onPersistenceError = { persistedErr = it }
        )
        val installedMulti = multiMgr.installExtension(
            multiServerExt,
            """
                class Provider {
                    getSettings() { return { episodeServers: ["s1", "s2"], supportsDub: false }; }
                    async search() { return []; }
                    async findEpisodes() { return []; }
                    async findEpisodeServer(ep, srv) {
                        return { server: srv, headers: {}, videoSources: [{ url: "https://v/" + srv + ".m3u8", type: "m3u8", quality: "1080p", subtitles: [] }] };
                    }
                }
            """.trimIndent()
        )
        val servers = multiMgr.getOrLoadAnimeSource(installedMulti)
            .getAllEpisodeServers(SeanimeEpisodeDetails(id = "ep1", number = 1f, url = "/ep1"))
        assertEquals(listOf("s1", "s2"), servers.map { it.server })

        // Corrupt store.json triggers onPersistenceError on load
        val corruptStoreFile = java.io.File(installedMulti.directoryPath, "store.json")
        corruptStoreFile.writeText("{not-valid-json")
        FileKeyValueStore(corruptStoreFile, onError = { persistedErr = it })
        assertTrue("Expected onPersistenceError for corrupt store.json", persistedErr != null)
        multiMgr.close()

        // maxResponseBytes cap on fetch()
        val bigServer = java.net.ServerSocket(0)
        val bigThread = Thread {
            runCatching {
                bigServer.accept().use { sock ->
                    val out = sock.getOutputStream()
                    val body = "A".repeat(200)
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\n\r\n$body".toByteArray())
                    out.flush()
                }
            }
        }.apply { isDaemon = true; start() }
        val cappedRuntime = SeanimeJsRuntime(
            scriptContent = """
                class Provider {
                    getSettings() { return {}; }
                    async search() {
                        await fetch("http://127.0.0.1:${bigServer.localPort}/big");
                        return [];
                    }
                    async findChapters() { return []; }
                    async findChapterPages() { return []; }
                }
            """.trimIndent(),
            maxResponseBytes = 50L
        )
        var sizeExceeded = false
        try {
            cappedRuntime.search("q")
        } catch (t: Throwable) {
            sizeExceeded = t.message.orEmpty().contains("exceeds 50 bytes")
        } finally {
            cappedRuntime.close()
            runCatching { bigServer.close() }
            bigThread.interrupt()
        }
        assertTrue("Expected maxResponseBytes limit to reject oversized response", sizeExceeded)

        // Case-normalized facets
        val caseExts = listOf(
            SeanimeRemoteExtension("a", "A", "1.0.0", lang = "en", type = "manga-provider", scriptLanguage = "javascript", manifestUri = "", payloadUri = null, payloadInline = "x", iconUrl = null, description = null, author = null, isNsfw = false, tags = listOf("Fast", "fast")),
            SeanimeRemoteExtension("b", "B", "1.0.0", lang = "EN", type = "manga-provider", scriptLanguage = "javascript", manifestUri = "", payloadUri = null, payloadInline = "x", iconUrl = null, description = null, author = null, isNsfw = false, tags = listOf("FAST"))
        )
        assertEquals(1, caseExts.availableLanguages().size)
        assertEquals(1, caseExts.availableTags().size)
    }
}
