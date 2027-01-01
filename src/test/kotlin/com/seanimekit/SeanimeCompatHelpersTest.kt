package com.seanimekit

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64

class SeanimeCompatHelpersTest {

    @Test
    fun torrentUtilsBuildsMagnetLinkFromBencodedTorrent() {
        val infoDict = "d4:name10:Test.Anime12:piece lengthi16384e6:pieces20:01234567890123456789e"
        val torrent = "d8:announce24:http://tracker.test/anno4:info${infoDict}e"
        val b64 = Base64.getEncoder().encodeToString(torrent.toByteArray(Charsets.ISO_8859_1))

        val expectedHash = MessageDigest.getInstance("SHA-1")
            .digest(infoDict.toByteArray(Charsets.ISO_8859_1))
            .joinToString("") { "%02x".format(it) }

        val js = """
            class Provider {
                getSettings() { return { canSmartSearch: false, smartSearchFilters: [], supportsAdult: false }; }
                async search() {
                    const magnet = ${'$'}torrentUtils.getMagnetLinkFromTorrentData("$b64");
                    return [{ name: magnet, hash: "$expectedHash" }];
                }
            }
        """.trimIndent()

        SeanimeJsRuntime(js).use { runtime ->
            val res = runBlocking { runtime.searchTorrents(SeanimeTorrentSearchOptions(query = "test")) }
            assertEquals(1, res.size)
            val magnet = res.first().name.orEmpty()
            assertTrue(magnet.startsWith("magnet:?xt=urn:btih:$expectedHash"))
            assertTrue(magnet.contains("dn=Test.Anime"))
            assertTrue(magnet.contains("tr=http%3A%2F%2Ftracker.test%2Fanno"))
        }
    }

    @Test
    fun goFeedParsesRssAndAtomAndGojaHelpersWork() {
        val rssXml = """
            <rss version="2.0">
              <channel>
                <title>Test Feed</title>
                <link>https://example.com</link>
                <item>
                  <title>Episode 01</title>
                  <link>https://example.com/1</link>
                  <enclosure url="https://example.com/1.torrent" length="1024" type="application/x-bittorrent" />
                </item>
              </channel>
            </rss>
        """.trimIndent().replace("\"", "\\\"").replace("\n", "\\n")

        var offlineFlag = true
        val js = """
            class Provider {
                getSettings() { return { supportsMultiLanguage: false, supportsMultiScanlator: false }; }
                async search() {
                    const feed = ${'$'}goFeed.parse("$rssXml");
                    const bytes = ${'$'}toBytes("hi");
                    const str = ${'$'}toString(bytes);
                    const dst = {};
                    ${'$'}unmarshalJSON('{"ok":true}', dst);
                    const cloned = ${'$'}clone(dst);
                    const title = feed.title + "|" + feed.items[0].title + "|" + str + "|" + cloned.ok + "|" + __isOffline__ + "|" + ${'$'}isOffline();
                    return [{ id: "1", title }];
                }
            }
        """.trimIndent()

        SeanimeJsRuntime(js, isOffline = { offlineFlag }).use { runtime ->
            val res = runBlocking { runtime.search("q") }
            assertEquals(1, res.size)
            assertEquals("Test Feed|Episode 01|hi|true|true|true", res.first().title)

            offlineFlag = false
            val res2 = runBlocking { runtime.search("q") }
            assertEquals("Test Feed|Episode 01|hi|true|false|false", res2.first().title)
        }
    }

    @Test
    fun chromeDpBridgeWorksWhenConfiguredAndFailsClearlyWhenMissing() = runBlocking {
        val js = """
            class Provider {
                getSettings() { return { supportsMultiLanguage: false, supportsMultiScanlator: false }; }
                async search() {
                    const html = await ChromeDP.scrape("https://example.com/page");
                    const b = await ChromeDP.newBrowser({ timeout: 10 });
                    await b.navigate("https://example.com/2");
                    const txt = await b.text("h1");
                    await b.close();
                    return [{ id: "1", title: html + "|" + txt }];
                }
            }
        """.trimIndent()

        // Without bridge: throws clear host-not-configured error
        var threwWithoutBridge = false
        SeanimeJsRuntime(js).use { runtime ->
            try {
                runtime.search("q")
            } catch (e: Throwable) {
                threwWithoutBridge = e.message?.contains("ChromeDP is not configured") == true
            }
        }
        assertTrue(threwWithoutBridge)

        // With mock bridge: delegates cleanly
        var closedSession = false
        val bridge = object : SeanimeBrowserBridge {
            override suspend fun newBrowser(options: SeanimeBrowserOptions): SeanimeBrowserSession {
                return object : SeanimeBrowserSession {
                    override suspend fun navigate(url: String) {}
                    override suspend fun waitVisible(selector: String) {}
                    override suspend fun waitReady(selector: String) {}
                    override suspend fun click(selector: String) {}
                    override suspend fun sendKeys(selector: String, keys: String) {}
                    override suspend fun evaluate(jsCode: String): String? = null
                    override suspend fun innerHTML(selector: String): String = ""
                    override suspend fun outerHTML(selector: String): String = "<html>ok</html>"
                    override suspend fun text(selector: String): String = "Heading"
                    override suspend fun attribute(selector: String, attributeName: String): String? = null
                    override suspend fun screenshot(selector: String?): ByteArray = byteArrayOf(1, 2)
                    override fun close() { closedSession = true }
                }
            }
        }

        SeanimeJsRuntime(js, browserBridge = bridge).use { runtime ->
            val res = runtime.search("q")
            assertEquals(1, res.size)
            assertEquals("<html>ok</html>|Heading", res.first().title)
        }
        assertTrue(closedSession)
        assertFalse(false)
    }

    @Test
    fun typeScriptStripperStripsAssertionsInsideTemplateInterpolations() {
        val ts = """
            class Provider {
                getSettings(): Settings { return { supportsMultiLanguage: false, supportsMultiScanlator: false }; }
                async search(): Promise<SearchResult[]> {
                    const err: any = { message: "boom" };
                    const title: string = `Err: ${'$'}{(err as Error).message}`;
                    return [{ id: "1", title }];
                }
            }
        """.trimIndent()
        SeanimeJsRuntime(ts, isTypeScript = true).use { rt ->
            val res = runBlocking { rt.search("q") }
            assertEquals(1, res.size)
            assertEquals("Err: boom", res.first().title)
        }
    }

    @Test
    fun loadDocSupportsDocSelectionNavigationAndFilters() {
        val html = """
            <div class="wrapper">
              <section class="box">
                <h2 class="heading">Chapters</h2>
                <p class="lead">Intro</p>
                <ul class="list">
                  <li class="item active"><a href="/1">Ch 1</a></li>
                  <li class="item"><a href="/2">Ch 2</a></li>
                  <li class="item end"><span>End</span></li>
                </ul>
                <p class="tail">Footer</p>
              </section>
            </div>
        """.trimIndent().replace("\"", "\\\"").replace("\n", "")

        val js = """
            class Provider {
                getSettings() { return { supportsMultiLanguage: false, supportsMultiScanlator: false }; }
                async search() {
                    const $ = LoadDoc("$html");
                    const pText = $("a[href='/1']").parent().parent().prev().text();
                    const nextTag = $("h2.heading").next().text();
                    const prevCount = $("p.tail").prevAll().length();
                    const nextCount = $("h2.heading").nextAll("p").length();
                    const sibCount = $("li.active").siblings().length();
                    const hasLink = $("li.item").has("a").length();
                    const isActive = $("li.active").is(".active");
                    const notActive = $("li.item").not(".active").length();
                    const parentsCount = $("a[href='/1']").parentsUntil(".wrapper").length();
                    const nextUntilCount = $("h2.heading").nextUntil("p.tail").length();
                    const prevUntilCount = $("p.tail").prevUntil("h2.heading").length();
                    const title = [pText, nextTag, prevCount, nextCount, sibCount, hasLink, isActive, notActive, parentsCount, nextUntilCount, prevUntilCount].join("|");
                    return [{ id: "1", title }];
                }
            }
        """.trimIndent()

        SeanimeJsRuntime(js).use { rt ->
            val res = runBlocking { rt.search("q") }
            assertEquals(1, res.size)
            assertEquals("Intro|Intro|3|2|2|2|true|2|3|2|2", res.first().title)
        }
    }

    @Test
    fun checkForUpdatesSupportsSemverHashAndUpdateAllBundleReplacement() = runBlocking {
        val extRoot = java.nio.file.Files.createTempDirectory("seanime-upd-test").toFile()
        var versionA = "1.0.0"
        var scriptA = """
            class Provider {
                getSettings() { return { supportsMultiLanguage: false, supportsMultiScanlator: false }; }
                async search() {
                    ${'$'}store.set("k", "keep-me");
                    return [{ id: "1", title: "A-v1" }];
                }
            }
        """.trimIndent()
        var versionB = "1.0.0"
        var scriptB = """
            class Provider {
                getSettings() { return { supportsMultiLanguage: false, supportsMultiScanlator: false }; }
                async search() { return [{ id: "2", title: "B-v1" }]; }
            }
        """.trimIndent()

        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port
        server.createContext("/repo.json") { ex ->
            val body = """
                [
                  {
                    "id": "ext-a", "name": "Ext A", "version": "$versionA",
                    "lang": "en", "type": "manga-provider", "language": "javascript",
                    "manifestURI": "http://127.0.0.1:$port/a.json",
                    "payloadURI": "http://127.0.0.1:$port/a.js"
                  },
                  {
                    "id": "ext-b", "name": "Ext B", "version": "$versionB",
                    "lang": "en", "type": "manga-provider", "language": "javascript",
                    "manifestURI": "http://127.0.0.1:$port/b.json",
                    "payloadURI": "http://127.0.0.1:$port/b.js"
                  }
                ]
            """.trimIndent().toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/a.js") { ex ->
            val b = scriptA.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        server.createContext("/b.js") { ex ->
            val b = scriptB.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        server.start()

        try {
            SeanimeKitManager(extRoot).use { manager ->
                val repoUrl = "http://127.0.0.1:$port/repo.json"
                val remoteList = SeanimeRepoParser.fetchExtensionsOrThrow(repoUrl)
                val instA = manager.installFromRemote(remoteList.first { it.id == "ext-a" })
                val instB = manager.installFromRemote(remoteList.first { it.id == "ext-b" })

                // Populate $store on ext-a and warm runtime cache
                assertEquals("A-v1", manager.getOrLoadSource(instA).search("q").first().title)

                // 1. SemVer bump on ext-a, hotfix (same version, new hash) on ext-b
                versionA = "1.2.0"
                scriptA = """
                    class Provider {
                        getSettings() { return { supportsMultiLanguage: false, supportsMultiScanlator: false }; }
                        async search() { return [{ id: "1", title: "A-v2:" + ${'$'}store.get("k") }]; }
                    }
                """.trimIndent()
                scriptB = """
                    class Provider {
                        getSettings() { return { supportsMultiLanguage: false, supportsMultiScanlator: false }; }
                        async search() { return [{ id: "2", title: "B-hotfix" }]; }
                    }
                """.trimIndent()

                val semverOnly = manager.checkForUpdates(repoUrl, listOf(instA, instB), checkPayloadHash = false)
                assertEquals(1, semverOnly.size)
                assertEquals(SeanimeUpdateReason.NEWER_VERSION, semverOnly.first().reason)

                val withHash = manager.checkForUpdates(repoUrl, listOf(instA, instB), checkPayloadHash = true)
                assertEquals(2, withHash.size)
                assertEquals(SeanimeUpdateReason.CONTENT_CHANGED, withHash.first { it.installed.manifest.id == "ext-b" }.reason)

                // 2. Apply all updates and verify bundle replacement + $store preservation + runtime eviction
                val updated = manager.updateAll(repoUrl, checkPayloadHash = true)
                assertEquals(2, updated.size)

                val newA = manager.listInstalled().first { it.manifest.id == "ext-a" }
                val newB = manager.listInstalled().first { it.manifest.id == "ext-b" }
                assertEquals("1.2.0", newA.manifest.version)
                assertEquals("A-v2:keep-me", manager.getOrLoadSource(newA).search("q").first().title)
                assertEquals("B-hotfix", manager.getOrLoadSource(newB).search("q").first().title)

                // 3. No further updates remain
                assertTrue(manager.checkForUpdates(repoUrl, checkPayloadHash = true).isEmpty())
            }
        } finally {
            server.stop(0)
            extRoot.deleteRecursively()
        }
    }

    @Test
    fun multiRepoUpdatesSemverConstraintEtagCacheAndPartialFailuresWork() = runBlocking {
        SeanimeRepoParser.clearRepositoryCache()
        val extRoot = java.nio.file.Files.createTempDirectory("seanime-multi-upd").toFile()
        var etagHits = 0
        var sentIfNoneMatch: String? = null

        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port

        server.createContext("/repo1.json") { ex ->
            val inm = ex.requestHeaders.getFirst("If-None-Match")
            if (inm == "\"v1-etag\"") {
                sentIfNoneMatch = inm
                etagHits++
                ex.sendResponseHeaders(304, -1)
                ex.close()
                return@createContext
            }
            val body = """
                [
                  {
                    "id": "ext-1", "name": "Ext 1", "version": "1.1.0",
                    "lang": "en", "type": "manga-provider", "language": "javascript",
                    "manifestURI": "http://127.0.0.1:$port/m1.json",
                    "payloadURI": "http://127.0.0.1:$port/ok.js"
                  },
                  {
                    "id": "ext-2", "name": "Ext 2", "version": "2.0.0",
                    "lang": "en", "type": "manga-provider", "language": "javascript",
                    "manifestURI": "http://127.0.0.1:$port/m2.json",
                    "payloadURI": "http://127.0.0.1:$port/missing.js"
                  }
                ]
            """.trimIndent().toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("ETag", "\"v1-etag\"")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/repo2.json") { ex ->
            val body = """
                [
                  {
                    "id": "ext-1", "name": "Ext 1", "version": "1.5.0",
                    "semverConstraint": ">=3.0.0",
                    "lang": "en", "type": "manga-provider", "language": "javascript",
                    "manifestURI": "http://127.0.0.1:$port/m1b.json",
                    "payloadURI": "http://127.0.0.1:$port/ok15.js"
                  },
                  {
                    "id": "ext-1", "name": "Ext 1", "version": "2.0.0",
                    "semverConstraint": ">=4.0.0",
                    "lang": "en", "type": "manga-provider", "language": "javascript",
                    "manifestURI": "http://127.0.0.1:$port/m1c.json",
                    "payloadURI": "http://127.0.0.1:$port/ok15.js"
                  }
                ]
            """.trimIndent().toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/ok.js") { ex ->
            val b = "class Provider { getSettings() { return {}; } }".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        server.createContext("/ok15.js") { ex ->
            val b = "class Provider { getSettings() { return { supportsMultiLanguage: true }; } }".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        server.createContext("/missing.js") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        server.start()

        try {
            SeanimeKitManager(extRoot).use { manager ->
                val m1 = SeanimeManifest(id = "ext-1", name = "Ext 1", version = "1.0.0", lang = "en", type = "manga-provider")
                val m2 = SeanimeManifest(id = "ext-2", name = "Ext 2", version = "1.0.0", lang = "en", type = "manga-provider")
                manager.installExtension(m1, "class Provider {}")
                manager.installExtension(m2, "class Provider {}")

                val repo1 = "http://127.0.0.1:$port/repo1.json"
                val repo2 = "http://127.0.0.1:$port/repo2.json"
                val deadRepo = "http://127.0.0.1:1/unreachable.json"

                // 1. Multi-repo + appVersion="3.5.0" picks 1.5.0 from repo2 (skips >=4.0.0) and tolerates deadRepo
                val updates = manager.checkForUpdates(
                    repoUrls = listOf(deadRepo, repo1, repo2),
                    appVersion = "3.5.0"
                )
                assertEquals(2, updates.size)
                val u1 = updates.first { it.installed.manifest.id == "ext-1" }
                assertEquals("1.5.0", u1.remote.version)
                assertEquals(repo2, u1.repoUrl)
                assertTrue(u1.isCompatible)

                // 2. Second fetch of repo1 hits ETag 304 cache
                val cachedList = SeanimeRepoParser.fetchExtensionsOrThrow(repo1)
                assertEquals(2, cachedList.size)
                assertEquals(1, etagHits)
                assertEquals("\"v1-etag\"", sentIfNoneMatch)

                // 3. Batch update returns Success for ext-1 and Failure for ext-2 (404) without aborting
                val batchResults = manager.updateExtensions(updates)
                assertEquals(2, batchResults.size)
                assertTrue(batchResults.any { it is SeanimeUpdateResult.Success && it.installed.manifest.id == "ext-1" && it.installed.manifest.version == "1.5.0" })
                assertTrue(batchResults.any { it is SeanimeUpdateResult.Failure && it.update.installed.manifest.id == "ext-2" })
            }
        } finally {
            SeanimeRepoParser.clearRepositoryCache()
            server.stop(0)
            extRoot.deleteRecursively()
        }
    }

    @Test
    fun forceRefreshFetchRepositoriesBreakingFilterAndRollbackWork() = runBlocking {
        SeanimeRepoParser.clearRepositoryCache()
        val extRoot = java.nio.file.Files.createTempDirectory("seanime-rb-test").toFile()
        var etag304Count = 0
        var repoCalls = 0
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val port = server.address.port

        server.createContext("/repoA.json") { ex ->
            repoCalls++
            val inm = ex.requestHeaders.getFirst("If-None-Match")
            if (inm == "\"etag-a\"") {
                etag304Count++
                ex.sendResponseHeaders(304, -1)
                ex.close()
                return@createContext
            }
            val body = """
                [
                  {
                    "id": "ext-major", "name": "Major Ext", "version": "2.0.0",
                    "lang": "en", "type": "manga-provider", "language": "javascript",
                    "manifestURI": "http://127.0.0.1:$port/m1.json",
                    "payloadURI": "http://127.0.0.1:$port/v2.js"
                  }
                ]
            """.trimIndent().toByteArray(Charsets.UTF_8)
            ex.responseHeaders.add("ETag", "\"etag-a\"")
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/repoB.json") { ex ->
            val body = """
                [
                  {
                    "id": "ext-minor", "name": "Minor Ext", "version": "1.2.0",
                    "lang": "en", "type": "manga-provider", "language": "javascript",
                    "manifestURI": "http://127.0.0.1:$port/m2.json",
                    "payloadURI": "http://127.0.0.1:$port/v12.js"
                  }
                ]
            """.trimIndent().toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/v2.js") { ex ->
            val b = "class Provider { getSettings() { return {}; } async search() { return [{ id: '2', title: 'v2' }]; } }".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        server.createContext("/v12.js") { ex ->
            val b = "class Provider { getSettings() { return {}; } async search() { return [{ id: '12', title: 'v12' }]; } }".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        server.start()

        try {
            val repoA = "http://127.0.0.1:$port/repoA.json"
            val repoB = "http://127.0.0.1:$port/repoB.json"

            // 1. fetchRepositories + forceRefresh bypasses ETag 304
            val merged1 = SeanimeRepoParser.fetchRepositories(listOf(repoA, repoB))
            assertEquals(2, merged1.size)
            SeanimeRepoParser.fetchRepositories(listOf(repoA), forceRefresh = false)
            assertEquals(1, etag304Count)
            SeanimeRepoParser.fetchRepositories(listOf(repoA), forceRefresh = true)
            assertEquals(1, etag304Count) // forceRefresh did not send If-None-Match

            // 2. Breaking change detection + includeBreaking = false + reversible rollback
            SeanimeKitManager(extRoot).use { manager ->
                manager.installExtension(
                    SeanimeManifest(id = "ext-major", name = "Major Ext", version = "1.0.0", lang = "en", type = "manga-provider"),
                    "class Provider { getSettings() { return {}; } async search() { return [{ id: '1', title: 'v1' }]; } }"
                )
                manager.installExtension(
                    SeanimeManifest(id = "ext-minor", name = "Minor Ext", version = "1.0.0", lang = "en", type = "manga-provider"),
                    "class Provider { getSettings() { return {}; } async search() { return [{ id: '1', title: 'v1' }]; } }"
                )

                val updates = manager.checkForUpdates(listOf(repoA, repoB))
                assertEquals(2, updates.size)
                assertTrue(updates.first { it.installed.manifest.id == "ext-major" }.isBreakingChange)
                assertFalse(updates.first { it.installed.manifest.id == "ext-minor" }.isBreakingChange)

                val nonBreakingOnly = manager.updateAllWithResults(listOf(repoA, repoB), includeBreaking = false)
                assertEquals(1, nonBreakingOnly.size)
                assertTrue(nonBreakingOnly.first() is SeanimeUpdateResult.Success)

                // Minor updated to 1.2.0 and can roll back to 1.0.0 (and back forward to 1.2.0)
                assertTrue(manager.canRollback("ext-minor"))
                val rolledBack = manager.rollback("ext-minor")
                assertEquals("1.0.0", rolledBack.manifest.version)
                assertTrue(manager.canRollback("ext-minor"))
                val rolledForward = manager.rollback("ext-minor")
                assertEquals("1.2.0", rolledForward.manifest.version)
            }
        } finally {
            SeanimeRepoParser.clearRepositoryCache()
            server.stop(0)
            extRoot.deleteRecursively()
        }
    }
}
