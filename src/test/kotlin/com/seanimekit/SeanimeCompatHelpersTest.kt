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
}
