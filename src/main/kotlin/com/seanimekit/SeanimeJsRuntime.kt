package com.seanimekit

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Backing key-value store for the Seanime `$store` global.
 * Values are serialized as JSON strings so objects, arrays, numbers, and booleans round-trip cleanly.
 */
interface SeanimeKeyValueStore {
    fun get(key: String): String?
    fun set(key: String, jsonValue: String)
    fun remove(key: String)
    fun clear()
    fun keys(): List<String>
}

class InMemoryKeyValueStore : SeanimeKeyValueStore {
    private val map = ConcurrentHashMap<String, String>()
    override fun get(key: String): String? = map[key]
    override fun set(key: String, jsonValue: String) { map[key] = jsonValue }
    override fun remove(key: String) { map.remove(key) }
    override fun clear() { map.clear() }
    override fun keys(): List<String> = map.keys.toList()
}

class FileKeyValueStore(
    private val file: File,
    private val onError: ((Throwable) -> Unit)? = null
) : SeanimeKeyValueStore {
    private val lock = Any()
    private val map: MutableMap<String, String> = loadFromDisk()

    private fun loadFromDisk(): MutableMap<String, String> {
        if (!file.exists()) return mutableMapOf()
        return runCatching {
            val obj = JSONObject(file.readText(Charsets.UTF_8))
            val result = mutableMapOf<String, String>()
            for (k in obj.keys()) {
                result[k] = obj.optString(k, "")
            }
            result
        }.onFailure { err ->
            println("[FileKeyValueStore] Failed to load ${file.absolutePath}: ${err.message}")
            onError?.invoke(err)
        }.getOrElse { mutableMapOf() }
    }

    private fun saveToDisk() {
        runCatching {
            file.parentFile?.mkdirs()
            val obj = JSONObject()
            for ((k, v) in map) {
                obj.put(k, v)
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(obj.toString(), Charsets.UTF_8)
            try {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING
                )
            }
        }.onFailure { err ->
            println("[FileKeyValueStore] Failed to save ${file.absolutePath}: ${err.message}")
            onError?.invoke(err)
        }
    }

    override fun get(key: String): String? = synchronized(lock) { map[key] }

    override fun set(key: String, jsonValue: String) {
        synchronized(lock) {
            map[key] = jsonValue
            saveToDisk()
        }
    }

    override fun remove(key: String) {
        synchronized(lock) {
            map.remove(key)
            saveToDisk()
        }
    }

    override fun clear() {
        synchronized(lock) {
            map.clear()
            saveToDisk()
        }
    }

    override fun keys(): List<String> = synchronized(lock) { map.keys.toList() }
}

/**
 * Sandboxed QuickJS runtime that executes Seanime-compatible `provider.js` scripts.
 *
 * Provides the standard Seanime host globals:
 * - `fetch(url, init)` backed by [OkHttpClient]
 * - `LoadDoc(html)` Cheerio-like HTML selector backed by [Jsoup]
 * - `$store`, `$getUserPreference`, `$storeUserPreference`, `$sleep`
 * - `URL`, `URLSearchParams`, `FormData`, `Buffer`, `atob`, `btoa`
 * - `console.log / info / debug / warn / error / trace`
 */
class SeanimeJsRuntime(
    private val scriptContent: String,
    private val httpClient: OkHttpClient = defaultHttpClient,
    private val isTypeScript: Boolean = false,
    private val store: SeanimeKeyValueStore = InMemoryKeyValueStore(),
    private val getPreference: (String) -> String? = { null },
    private val setPreference: (String, String) -> Unit = { _, _ -> },
    private val callTimeoutMs: Long = 30_000L,
    private val strictDecode: Boolean = false,
    private val urlFilter: ((String) -> Boolean)? = null,
    private val maxResponseBytes: Long = 10L * 1024 * 1024,
    private val browserBridge: SeanimeBrowserBridge? = null,
    private val isOffline: () -> Boolean = { false }
) : Closeable {
    private val effectiveHttpClient: OkHttpClient by lazy {
        if (urlFilter != null && (httpClient.followRedirects || httpClient.followSslRedirects)) {
            httpClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
        } else {
            httpClient
        }
    }
    private val callMutex = Mutex()
    private val jsExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "SeanimeJsRuntime").apply { isDaemon = true }
    }
    private val jsDispatcher = jsExecutor.asCoroutineDispatcher()

    @Volatile
    private var vm: QuickJs? = null
    @Volatile
    private var closed = false
    @Volatile
    private var activeDeferred: CompletableDeferred<String>? = null
    private val browserSessions = java.util.concurrent.ConcurrentHashMap<String, SeanimeBrowserSession>()
    private val browserSessionSeq = java.util.concurrent.atomic.AtomicInteger(0)
    private val jsoupDocs = java.util.concurrent.ConcurrentHashMap<String, Pair<org.jsoup.nodes.Document, Map<Element, Int>>>()
    private val jsoupDocSeq = java.util.concurrent.atomic.AtomicInteger(0)

    private val executableJs: String by lazy {
        val stripped = if (isTypeScript || looksLikeTypeScript(scriptContent)) {
            TypeScriptStripper.strip(scriptContent)
        } else {
            scriptContent
        }
        substitutePlaceholders(stripped)
    }

    private fun substitutePlaceholders(code: String): String {
        if (!code.contains("{{")) return code
        return Regex("\\{\\{([a-zA-Z0-9_.-]+)\\}\\}").replace(code) { match ->
            val key = match.groupValues[1]
            val value = getPreference(key) ?: return@replace match.value
            escapeForJsString(value)
        }
    }

    private fun escapeForJsString(value: String): String = buildString(value.length) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\'' -> append("\\'")
                '`' -> append("\\`")
                '$' -> append("\\$")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '\u2028' -> append("\\u2028")
                '\u2029' -> append("\\u2029")
                else -> append(ch)
            }
        }
    }
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    private inline fun <reified T> decodeSettings(raw: String, label: String, strict: Boolean, default: T): T {
        return runCatching { json.decodeFromString<T>(raw) }
            .onFailure {
                println("[SeanimeJsRuntime] $label decode failed: ${it.message}")
                if (strict || strictDecode) throw IllegalStateException("$label decode failed: ${it.message}", it)
            }
            .getOrDefault(default)
    }

    suspend fun getSettings(strict: Boolean = false): SeanimeSettings {
        val raw = runProviderCall(
            "typeof __provider.getSettings === 'function' ? JSON.stringify(__provider.getSettings()) : '{}'"
        )
        return decodeSettings(raw, "getSettings", strict, SeanimeSettings())
    }

    private inline fun <reified T> decodeList(raw: String, label: String): List<T> {
        return runCatching { json.decodeFromString<List<T>>(raw) }
            .onFailure {
                println("[SeanimeJsRuntime] $label decode failed: ${it.message}")
                if (strictDecode) throw IllegalStateException("$label decode failed: ${it.message}", it)
            }
            .getOrDefault(emptyList())
    }

    suspend fun search(query: String, year: Int? = null): List<SeanimeSearchResult> {
        val opts = JSONObject().put("query", query).apply {
            if (year != null) put("year", year)
        }
        val raw = runProviderCall("JSON.stringify(await __provider.search($opts))")
        return decodeList(raw, "search")
    }

    suspend fun findChapters(mangaId: String): List<SeanimeChapterDetails> {
        val idJson = JSONObject.quote(mangaId)
        val raw = runProviderCall("JSON.stringify(await __provider.findChapters($idJson))")
        return decodeList<SeanimeChapterDetails>(raw, "findChapters").sortedBy { it.index }
    }

    suspend fun findChapterPages(chapterId: String): List<SeanimeChapterPage> {
        val idJson = JSONObject.quote(chapterId)
        val raw = runProviderCall("JSON.stringify(await __provider.findChapterPages($idJson))")
        return decodeList<SeanimeChapterPage>(raw, "findChapterPages").sortedBy { it.index }
    }

    suspend fun findMangaDetails(mangaId: String): SeanimeMangaDetails? {
        val idJson = JSONObject.quote(mangaId)
        val raw = runProviderCall(
            "typeof __provider.getManga === 'function' ? JSON.stringify(await __provider.getManga($idJson)) : 'null'"
        )
        if (raw.isBlank() || raw == "null") return null
        return runCatching { json.decodeFromString<SeanimeMangaDetails>(raw) }.getOrNull()
    }

    // ── OnlineStream Provider (Anime Streaming) ──────────────────────────────

    suspend fun getAnimeSettings(strict: Boolean = false): SeanimeAnimeSettings {
        val raw = runProviderCall(
            "typeof __provider.getSettings === 'function' ? JSON.stringify(__provider.getSettings()) : '{}'"
        )
        return decodeSettings(raw, "getAnimeSettings", strict, SeanimeAnimeSettings())
    }

    suspend fun searchAnime(
        query: String,
        media: SeanimeMedia = SeanimeMedia(romajiTitle = query),
        dub: Boolean = false,
        year: Int? = null
    ): List<SeanimeAnimeSearchResult> {
        val mediaJson = json.encodeToString(media)
        val opts = JSONObject()
            .put("media", JSONObject(mediaJson))
            .put("query", query)
            .put("dub", dub)
            .apply { if (year != null) put("year", year) }
        val raw = runProviderCall("JSON.stringify(await __provider.search($opts))")
        return decodeList(raw, "searchAnime")
    }

    suspend fun findEpisodes(animeId: String): List<SeanimeEpisodeDetails> {
        val idJson = JSONObject.quote(animeId)
        val raw = runProviderCall("JSON.stringify(await __provider.findEpisodes($idJson))")
        return decodeList(raw, "findEpisodes")
    }

    suspend fun findEpisodeServer(episode: SeanimeEpisodeDetails, server: String): SeanimeEpisodeServer? {
        val epJson = json.encodeToString(episode)
        val serverJson = JSONObject.quote(server)
        val raw = runProviderCall("JSON.stringify(await __provider.findEpisodeServer($epJson, $serverJson))")
        if (raw.isBlank() || raw == "null") return null
        return runCatching { json.decodeFromString<SeanimeEpisodeServer>(raw) }
            .onFailure { println("[SeanimeJsRuntime] findEpisodeServer decode failed: ${it.message}") }
            .getOrNull()
    }

    // ── Anime Torrent Provider ───────────────────────────────────────────────

    suspend fun getTorrentSettings(strict: Boolean = false): SeanimeTorrentSettings {
        val raw = runProviderCall(
            "typeof __provider.getSettings === 'function' ? JSON.stringify(__provider.getSettings()) : '{}'"
        )
        return decodeSettings(raw, "getTorrentSettings", strict, SeanimeTorrentSettings())
    }

    suspend fun searchTorrents(opts: SeanimeTorrentSearchOptions): List<SeanimeTorrent> {
        val optsJson = json.encodeToString(opts)
        val raw = runProviderCall("JSON.stringify(await __provider.search($optsJson))")
        return decodeList(raw, "searchTorrents")
    }

    suspend fun smartSearchTorrents(opts: SeanimeTorrentSmartSearchOptions): List<SeanimeTorrent> {
        val optsJson = json.encodeToString(opts)
        val raw = runProviderCall("JSON.stringify(await __provider.smartSearch($optsJson))")
        return decodeList(raw, "smartSearchTorrents")
    }

    suspend fun getLatestTorrents(): List<SeanimeTorrent> {
        val raw = runProviderCall(
            "typeof __provider.getLatest === 'function' ? JSON.stringify(await __provider.getLatest()) : '[]'"
        )
        return decodeList(raw, "getLatestTorrents")
    }

    suspend fun getTorrentInfoHash(torrent: SeanimeTorrent): String {
        val tJson = json.encodeToString(torrent)
        val raw = runProviderCall("String(await __provider.getTorrentInfoHash($tJson))")
        return if (raw == "null" || raw == "undefined") "" else raw
    }

    suspend fun getTorrentMagnetLink(torrent: SeanimeTorrent): String {
        val tJson = json.encodeToString(torrent)
        val raw = runProviderCall("String(await __provider.getTorrentMagnetLink($tJson))")
        return if (raw == "null" || raw == "undefined") "" else raw
    }

    // ── Custom Source Provider ───────────────────────────────────────────────

    suspend fun getCustomSourceSettings(strict: Boolean = false): SeanimeCustomSourceSettings {
        val raw = runProviderCall(
            "typeof __provider.getSettings === 'function' ? JSON.stringify(__provider.getSettings()) : '{}'"
        )
        return decodeSettings(raw, "getCustomSourceSettings", strict, SeanimeCustomSourceSettings())
    }

    suspend fun listCustomAnime(search: String, page: Int = 1, perPage: Int = 20): JsonElement? {
        val qJson = JSONObject.quote(search)
        val raw = runProviderCall("JSON.stringify(await __provider.listAnime($qJson, $page, $perPage))")
        if (raw.isBlank() || raw == "null") return null
        return runCatching { json.parseToJsonElement(raw) }.getOrNull()
    }

    suspend fun listCustomManga(search: String, page: Int = 1, perPage: Int = 20): JsonElement? {
        val qJson = JSONObject.quote(search)
        val raw = runProviderCall("JSON.stringify(await __provider.listManga($qJson, $page, $perPage))")
        if (raw.isBlank() || raw == "null") return null
        return runCatching { json.parseToJsonElement(raw) }.getOrNull()
    }

    suspend fun getCustomAnime(ids: List<Int>): JsonArray? {
        val idsJson = JSONArray(ids).toString()
        val raw = runProviderCall("JSON.stringify(await __provider.getAnime($idsJson))")
        if (raw.isBlank() || raw == "null") return null
        return runCatching { json.parseToJsonElement(raw) as? JsonArray }.getOrNull()
    }

    suspend fun getCustomManga(ids: List<Int>): JsonArray? {
        val idsJson = JSONArray(ids).toString()
        val raw = runProviderCall("JSON.stringify(await __provider.getManga($idsJson))")
        if (raw.isBlank() || raw == "null") return null
        return runCatching { json.parseToJsonElement(raw) as? JsonArray }.getOrNull()
    }

    suspend fun getCustomAnimeDetails(id: Int): JsonElement? {
        val raw = runProviderCall("JSON.stringify(await __provider.getAnimeDetails($id))")
        if (raw.isBlank() || raw == "null") return null
        return runCatching { json.parseToJsonElement(raw) }.getOrNull()
    }

    suspend fun getCustomMangaDetails(id: Int): JsonElement? {
        val raw = runProviderCall("JSON.stringify(await __provider.getMangaDetails($id))")
        if (raw.isBlank() || raw == "null") return null
        return runCatching { json.parseToJsonElement(raw) }.getOrNull()
    }

    suspend fun getCustomAnimeMetadata(id: Int): JsonElement? {
        val raw = runProviderCall(
            "typeof __provider.getAnimeMetadata === 'function' ? JSON.stringify(await __provider.getAnimeMetadata($id)) : 'null'"
        )
        if (raw.isBlank() || raw == "null") return null
        return runCatching { json.parseToJsonElement(raw) }.getOrNull()
    }

    suspend fun getCustomAnimeWithRelations(id: Int): JsonElement? {
        val raw = runProviderCall(
            "typeof __provider.getAnimeWithRelations === 'function' ? JSON.stringify(await __provider.getAnimeWithRelations($id)) : 'null'"
        )
        if (raw.isBlank() || raw == "null") return null
        return runCatching { json.parseToJsonElement(raw) }.getOrNull()
    }

    private suspend fun getOrCreateVm(): QuickJs {
        check(!closed) { "SeanimeJsRuntime has been closed" }
        vm?.let { return it }

        val instance = QuickJs.create(jsDispatcher)
        try {
            bindHostApis(instance)
            instance.function("__tarina_resolve") { args ->
                activeDeferred?.complete(args.getOrNull(0)?.toString() ?: "null")
            }
            instance.function("__tarina_reject") { args ->
                activeDeferred?.completeExceptionally(
                    RuntimeException(args.getOrNull(0)?.toString() ?: "Unknown JS error")
                )
            }
            instance.evaluate<Any?>(HOST_SHIM_JS, asModule = false)
            instance.evaluate<Any?>(executableJs, asModule = false)
            instance.evaluate<Any?>("const __provider = new Provider();", asModule = false)
            vm = instance
            return instance
        } catch (t: Throwable) {
            runCatching { instance.close() }
            throw t
        }
    }

    private suspend fun runProviderCall(expression: String): String = callMutex.withLock {
        if (closed) throw IllegalStateException("SeanimeJsRuntime is closed")
        withTimeout(callTimeoutMs) {
            withContext(jsDispatcher) {
                if (closed) throw IllegalStateException("SeanimeJsRuntime is closed")
                val instance = getOrCreateVm()
                val deferred = CompletableDeferred<String>()
                activeDeferred = deferred
                try {
                    instance.evaluate<Any?>(
                        """
                        (async () => {
                            try {
                                __tarina_resolve(String($expression));
                            } catch (e) {
                                __tarina_reject(e ? ((e.message || String(e)) + "\n" + (e.stack || "")) : "Unknown JS error");
                            }
                        })()
                        """.trimIndent(),
                        asModule = false
                    )
                    deferred.await()
                } finally {
                    activeDeferred = null
                }
            }
        }
    }

    /**
     * Releases the pooled QuickJS runtime and its dedicated thread.
     */
    override fun close() {
        if (closed) return
        closed = true
        activeDeferred?.cancel()
        activeDeferred = null
        browserSessions.values.forEach { runCatching { it.close() } }
        browserSessions.clear()
        jsoupDocs.clear()
        val existing = vm
        vm = null
        if (existing != null) {
            runCatching {
                jsExecutor.submit { runCatching { existing.close() } }
            }
        }
        jsExecutor.shutdown()
        runCatching { jsExecutor.awaitTermination(2, TimeUnit.SECONDS) }
    }

    fun dispose() = close()

    private fun bindHostApis(quickJs: QuickJs) {
        quickJs.function("__tarina_crypto_hash") { args ->
            val algo = args.getOrNull(0)?.toString() ?: "SHA-256"
            val hexIn = args.getOrNull(1)?.toString() ?: ""
            val bytes = hexToBytes(hexIn)
            val digest = java.security.MessageDigest.getInstance(algo).digest(bytes)
            bytesToHex(digest)
        }

        quickJs.function("__tarina_crypto_hmac") { args ->
            val algo = args.getOrNull(0)?.toString() ?: "HmacSHA256"
            val hexIn = args.getOrNull(1)?.toString() ?: ""
            val hexKey = args.getOrNull(2)?.toString() ?: ""
            val mac = javax.crypto.Mac.getInstance(algo)
            mac.init(javax.crypto.spec.SecretKeySpec(hexToBytes(hexKey), algo))
            bytesToHex(mac.doFinal(hexToBytes(hexIn)))
        }

        quickJs.function("__tarina_crypto_aes") { args ->
            val mode = args.getOrNull(0)?.toString() ?: "decrypt"
            val payload = args.getOrNull(1)?.toString() ?: ""
            val keyOrPass = args.getOrNull(2)?.toString() ?: ""
            val isPassphrase = (args.getOrNull(3) as? Boolean) ?: true
            val ivHex = args.getOrNull(4)?.toString()?.takeIf { it.isNotBlank() && it != "null" }
            val cipherMode = args.getOrNull(5)?.toString()?.ifBlank { "CBC" } ?: "CBC"

            runCatching {
                executeAes(mode, payload, keyOrPass, isPassphrase, ivHex, cipherMode)
            }.getOrElse { e ->
                throw RuntimeException("CryptoJS.AES.$mode failed: ${e.message}")
            }
        }

        quickJs.function("__tarina_log") { args ->
            val level = args.getOrNull(0)?.toString() ?: "INFO"
            val msg = args.getOrNull(1)?.toString() ?: ""
            println("[SeanimeJS][$level] $msg")
        }

        quickJs.asyncFunction("__tarina_fetch") { args ->
            val url = args.getOrNull(0)?.toString()
                ?: throw IllegalArgumentException("fetch: missing url")
            val initJson = args.getOrNull(1)?.toString()
            withContext(Dispatchers.IO) {
                executeFetch(url, initJson)
            }
        }

        quickJs.asyncFunction("__tarina_sleep") { args ->
            val ms = (args.getOrNull(0) as? Number)?.toLong()?.coerceIn(0L, 30_000L) ?: 0L
            kotlinx.coroutines.delay(ms)
            null
        }

        quickJs.function("__tarina_store_get") { args ->
            val key = args.getOrNull(0)?.toString() ?: return@function null
            store.get(key)
        }
        quickJs.function("__tarina_store_set") { args ->
            val key = args.getOrNull(0)?.toString() ?: return@function null
            val jsonVal = args.getOrNull(1)?.toString() ?: "null"
            store.set(key, jsonVal)
            null
        }
        quickJs.function("__tarina_store_remove") { args ->
            val key = args.getOrNull(0)?.toString() ?: return@function null
            store.remove(key)
            null
        }
        quickJs.function("__tarina_store_clear") { _ ->
            store.clear()
            null
        }
        quickJs.function("__tarina_store_keys") { _ ->
            JSONArray(store.keys()).toString()
        }

        quickJs.function("__tarina_pref_get") { args ->
            val key = args.getOrNull(0)?.toString() ?: return@function null
            getPreference(key)
        }
        quickJs.function("__tarina_pref_set") { args ->
            val key = args.getOrNull(0)?.toString() ?: return@function null
            val value = args.getOrNull(1)?.toString() ?: ""
            setPreference(key, value)
            null
        }

        quickJs.function("__tarina_base64_encode") { args ->
            val input = args.getOrNull(0)?.toString() ?: ""
            java.util.Base64.getEncoder().encodeToString(input.toByteArray(Charsets.UTF_8))
        }

        quickJs.function("__tarina_base64_decode") { args ->
            val input = args.getOrNull(0)?.toString() ?: ""
            runCatching {
                String(java.util.Base64.getDecoder().decode(input), Charsets.UTF_8)
            }.getOrDefault("")
        }

        quickJs.function("__tarina_parse_url") { args ->
            val raw = args.getOrNull(0)?.toString() ?: ""
            val base = args.getOrNull(1)?.toString()?.takeIf { it.isNotBlank() && it != "undefined" && it != "null" }
            val resolved = runCatching {
                if (base != null) java.net.URI(base).resolve(raw) else java.net.URI(raw)
            }.getOrNull() ?: return@function "null"

            val scheme = resolved.scheme ?: ""
            val host = resolved.host ?: ""
            val port = if (resolved.port > 0) resolved.port.toString() else ""
            val hostWithPort = if (port.isNotEmpty()) "$host:$port" else host
            val origin = if (scheme.isNotEmpty() && hostWithPort.isNotEmpty()) "$scheme://$hostWithPort" else ""
            val rawPath = resolved.rawPath ?: "/"
            val rawQuery = resolved.rawQuery?.let { "?$it" } ?: ""
            val rawFragment = resolved.rawFragment?.let { "#$it" } ?: ""
            JSONObject()
                .put("href", resolved.toString())
                .put("protocol", if (scheme.isNotEmpty()) "$scheme:" else "")
                .put("host", hostWithPort)
                .put("hostname", host)
                .put("port", port)
                .put("origin", origin)
                .put("pathname", rawPath.ifEmpty { "/" })
                .put("search", rawQuery)
                .put("hash", rawFragment)
                .toString()
        }

        quickJs.function("__tarina_jsoup_parse") { args ->
            val html = args.getOrNull(0)?.toString() ?: ""
            val doc = Jsoup.parse(html)
            val all = doc.getAllElements()
            val indexMap = java.util.IdentityHashMap<Element, Int>(all.size)
            for (idx in all.indices) {
                indexMap[all[idx]] = idx
            }
            val docId = "doc-${jsoupDocSeq.incrementAndGet()}"
            jsoupDocs[docId] = doc to indexMap
            docId
        }

        quickJs.function("__tarina_jsoup_select") { args ->
            val htmlOrDocId = args.getOrNull(0)?.toString() ?: ""
            val selector = args.getOrNull(1)?.toString() ?: ""
            val docEntry = jsoupDocs[htmlOrDocId]
            val doc = docEntry?.first ?: Jsoup.parseBodyFragment(htmlOrDocId)
            val elements = if (selector.isBlank()) doc.body().children() else doc.select(selector)
            val out = JSONArray()
            for (el in elements) {
                val idx = docEntry?.second?.get(el) ?: -1
                out.put(elementToJson(el, if (docEntry != null) htmlOrDocId else null, idx))
            }
            out.toString()
        }

        quickJs.function("__tarina_jsoup_nav") { args ->
            val docId = args.getOrNull(0)?.toString() ?: return@function "[]"
            val elemIdx = (args.getOrNull(1) as? Number)?.toInt() ?: -1
            val op = args.getOrNull(2)?.toString() ?: ""
            val sel = args.getOrNull(3)?.toString()?.takeIf { it.isNotBlank() && it != "null" && it != "undefined" }
            val untilSel = args.getOrNull(4)?.toString()?.takeIf { it.isNotBlank() && it != "null" && it != "undefined" }

            val (doc, indexMap) = jsoupDocs[docId] ?: return@function "[]"
            val all = doc.getAllElements()
            val el = all.getOrNull(elemIdx) ?: return@function "[]"

            fun matchesOptional(target: Element, query: String?): Boolean =
                query == null || runCatching { target.`is`(query) }.getOrDefault(false)

            val resultList: List<Element> = when (op) {
                "find" -> if (sel == null) emptyList() else el.select(sel).filter { it != el }
                "children" -> el.children().filter { matchesOptional(it, sel) }
                "parent" -> {
                    val p: Element? = el.parent()
                    if (p != null && p.tagName() != "#root" && matchesOptional(p, sel)) listOf(p) else emptyList()
                }
                "parents" -> el.parents().filter { it.tagName() != "#root" && matchesOptional(it, sel) }
                "parentsUntil" -> {
                    val acc = mutableListOf<Element>()
                    for (p in el.parents()) {
                        if (p.tagName() == "#root") break
                        if (sel != null && runCatching { p.`is`(sel) }.getOrDefault(false)) break
                        if (matchesOptional(p, untilSel)) acc.add(p)
                    }
                    acc
                }
                "next" -> {
                    val n: Element? = el.nextElementSibling()
                    if (n != null && matchesOptional(n, sel)) listOf(n) else emptyList()
                }
                "nextAll" -> el.nextElementSiblings().filter { matchesOptional(it, sel) }
                "nextUntil" -> {
                    val acc = mutableListOf<Element>()
                    for (s in el.nextElementSiblings()) {
                        if (sel != null && runCatching { s.`is`(sel) }.getOrDefault(false)) break
                        if (matchesOptional(s, untilSel)) acc.add(s)
                    }
                    acc
                }
                "prev" -> {
                    val p: Element? = el.previousElementSibling()
                    if (p != null && matchesOptional(p, sel)) listOf(p) else emptyList()
                }
                "prevAll" -> el.previousElementSiblings().filter { matchesOptional(it, sel) }
                "prevUntil" -> {
                    val acc = mutableListOf<Element>()
                    for (s in el.previousElementSiblings()) {
                        if (sel != null && runCatching { s.`is`(sel) }.getOrDefault(false)) break
                        if (matchesOptional(s, untilSel)) acc.add(s)
                    }
                    acc
                }
                "siblings" -> el.siblingElements().filter { matchesOptional(it, sel) }
                "has" -> if (sel != null && el.selectFirst(sel) != null) listOf(el) else emptyList()
                "is" -> if (sel != null && runCatching { el.`is`(sel) }.getOrDefault(false)) listOf(el) else emptyList()
                else -> emptyList()
            }

            val out = JSONArray()
            for (target in resultList) {
                val idx = indexMap[target] ?: -1
                out.put(elementToJson(target, docId, idx))
            }
            out.toString()
        }

        quickJs.function("__tarina_is_offline") { _ ->
            isOffline()
        }

        quickJs.function("__tarina_torrent_magnet") { args ->
            val b64 = args.getOrNull(0)?.toString()
                ?: throw IllegalArgumentException("\$torrentUtils.getMagnetLinkFromTorrentData: missing base64 data")
            SeanimeCompatHelpers.getMagnetLinkFromTorrentData(b64)
        }

        quickJs.function("__tarina_gofeed_parse") { args ->
            val xml = args.getOrNull(0)?.toString() ?: ""
            SeanimeCompatHelpers.parseFeedToJson(xml)
        }

        quickJs.asyncFunction("__tarina_cdp_new_browser") { args ->
            val bridge = browserBridge
                ?: throw IllegalStateException("ChromeDP is not configured by this host app")
            val opts = parseBrowserOptions(args.getOrNull(0)?.toString())
            val session = bridge.newBrowser(opts)
            val id = "cdp-${browserSessionSeq.incrementAndGet()}"
            browserSessions[id] = session
            id
        }

        quickJs.asyncFunction("__tarina_cdp_scrape") { args ->
            val bridge = browserBridge
                ?: throw IllegalStateException("ChromeDP is not configured by this host app")
            val url = args.getOrNull(0)?.toString()
                ?: throw IllegalArgumentException("ChromeDP.scrape: missing url")
            val opts = parseBrowserOptions(args.getOrNull(1)?.toString())
            bridge.scrape(url, opts)
        }

        quickJs.asyncFunction("__tarina_cdp_screenshot") { args ->
            val bridge = browserBridge
                ?: throw IllegalStateException("ChromeDP is not configured by this host app")
            val url = args.getOrNull(0)?.toString()
                ?: throw IllegalArgumentException("ChromeDP.screenshot: missing url")
            val opts = parseBrowserOptions(args.getOrNull(1)?.toString())
            java.util.Base64.getEncoder().encodeToString(bridge.screenshot(url, opts))
        }

        quickJs.asyncFunction("__tarina_cdp_evaluate") { args ->
            val bridge = browserBridge
                ?: throw IllegalStateException("ChromeDP is not configured by this host app")
            val url = args.getOrNull(0)?.toString()
                ?: throw IllegalArgumentException("ChromeDP.evaluate: missing url")
            val jsCode = args.getOrNull(1)?.toString() ?: ""
            val opts = parseBrowserOptions(args.getOrNull(2)?.toString())
            bridge.evaluate(url, jsCode, opts)
        }

        quickJs.asyncFunction("__tarina_cdp_call") { args ->
            val id = args.getOrNull(0)?.toString()
                ?: throw IllegalArgumentException("ChromeBrowser: missing session id")
            val method = args.getOrNull(1)?.toString()
                ?: throw IllegalArgumentException("ChromeBrowser: missing method")
            val arg1 = args.getOrNull(2)?.toString()
            val arg2 = args.getOrNull(3)?.toString()
            val session = browserSessions[id]
                ?: throw IllegalStateException("ChromeBrowser session '$id' is closed")
            when (method) {
                "navigate" -> { session.navigate(arg1.orEmpty()); null }
                "waitVisible" -> { session.waitVisible(arg1.orEmpty()); null }
                "waitReady" -> { session.waitReady(arg1.orEmpty()); null }
                "click" -> { session.click(arg1.orEmpty()); null }
                "sendKeys" -> { session.sendKeys(arg1.orEmpty(), arg2.orEmpty()); null }
                "evaluate" -> session.evaluate(arg1.orEmpty())
                "innerHTML" -> session.innerHTML(arg1.orEmpty())
                "outerHTML" -> session.outerHTML(arg1.orEmpty())
                "text" -> session.text(arg1.orEmpty())
                "attribute" -> session.attribute(arg1.orEmpty(), arg2.orEmpty())
                "screenshot" -> java.util.Base64.getEncoder().encodeToString(session.screenshot(arg1))
                "fullScreenshot" -> java.util.Base64.getEncoder().encodeToString(session.screenshot(null))
                "executeCDP" -> session.executeCDP(arg1.orEmpty(), arg2)
                "close" -> {
                    browserSessions.remove(id)?.close()
                    null
                }
                else -> throw IllegalArgumentException("Unknown ChromeBrowser method '$method'")
            }
        }
    }

    private fun parseBrowserOptions(rawJson: String?): SeanimeBrowserOptions {
        if (rawJson.isNullOrBlank() || rawJson == "null" || rawJson == "undefined") {
            return SeanimeBrowserOptions()
        }
        return runCatching {
            val obj = JSONObject(rawJson)
            SeanimeBrowserOptions(
                timeoutSeconds = obj.optInt("timeout", 30),
                waitSelector = obj.optString("waitSelector", "").takeIf { it.isNotBlank() && it != "null" },
                waitDurationMs = if (obj.has("waitDuration") && !obj.isNull("waitDuration")) obj.optLong("waitDuration") else null,
                userAgent = obj.optString("userAgent", "").takeIf { it.isNotBlank() && it != "null" },
                headless = obj.optBoolean("headless", true)
            )
        }.getOrDefault(SeanimeBrowserOptions())
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace(Regex("[^0-9a-fA-F]"), "")
        val out = ByteArray(clean.length / 2)
        for (i in out.indices) {
            out[i] = clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        return out
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    private fun evpKdf(password: ByteArray, salt: ByteArray, keyLen: Int = 32, ivLen: Int = 16): Pair<ByteArray, ByteArray> {
        val md5 = java.security.MessageDigest.getInstance("MD5")
        val derived = ByteArray(keyLen + ivLen)
        var offset = 0
        var prev = ByteArray(0)
        while (offset < derived.size) {
            md5.reset()
            if (prev.isNotEmpty()) md5.update(prev)
            md5.update(password)
            md5.update(salt)
            prev = md5.digest()
            val toCopy = minOf(prev.size, derived.size - offset)
            System.arraycopy(prev, 0, derived, offset, toCopy)
            offset += toCopy
        }
        return derived.copyOfRange(0, keyLen) to derived.copyOfRange(keyLen, keyLen + ivLen)
    }

    private fun executeAes(
        mode: String,
        payload: String,
        keyOrPass: String,
        isPassphrase: Boolean,
        ivHex: String?,
        cipherMode: String
    ): String {
        val transformation = if (cipherMode.equals("ECB", ignoreCase = true)) {
            "AES/ECB/PKCS5Padding"
        } else {
            "AES/CBC/PKCS5Padding"
        }
        val cipher = javax.crypto.Cipher.getInstance(transformation)

        if (mode == "encrypt") {
            val plainBytes = hexToBytes(payload)
            if (isPassphrase) {
                val salt = ByteArray(8).also { java.security.SecureRandom().nextBytes(it) }
                val (keyBytes, ivBytes) = evpKdf(keyOrPass.toByteArray(Charsets.UTF_8), salt)
                cipher.init(
                    javax.crypto.Cipher.ENCRYPT_MODE,
                    javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                    javax.crypto.spec.IvParameterSpec(ivBytes)
                )
                val encrypted = cipher.doFinal(plainBytes)
                val saltedHeader = "Salted__".toByteArray(Charsets.US_ASCII)
                val full = saltedHeader + salt + encrypted
                return java.util.Base64.getEncoder().encodeToString(full)
            } else {
                val keySpec = javax.crypto.spec.SecretKeySpec(hexToBytes(keyOrPass), "AES")
                if (cipherMode.equals("ECB", ignoreCase = true) || ivHex == null) {
                    cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, keySpec)
                } else {
                    cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, keySpec, javax.crypto.spec.IvParameterSpec(hexToBytes(ivHex)))
                }
                return java.util.Base64.getEncoder().encodeToString(cipher.doFinal(plainBytes))
            }
        } else {
            val rawBytes = java.util.Base64.getDecoder().decode(payload)
            if (isPassphrase) {
                val prefix = "Salted__".toByteArray(Charsets.US_ASCII)
                val hasSalt = rawBytes.size >= 16 && rawBytes.copyOfRange(0, 8).contentEquals(prefix)
                val salt = if (hasSalt) rawBytes.copyOfRange(8, 16) else ByteArray(0)
                val cipherBytes = if (hasSalt) rawBytes.copyOfRange(16, rawBytes.size) else rawBytes
                val (keyBytes, ivBytes) = evpKdf(keyOrPass.toByteArray(Charsets.UTF_8), salt)
                cipher.init(
                    javax.crypto.Cipher.DECRYPT_MODE,
                    javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
                    javax.crypto.spec.IvParameterSpec(ivBytes)
                )
                return bytesToHex(cipher.doFinal(cipherBytes))
            } else {
                val keySpec = javax.crypto.spec.SecretKeySpec(hexToBytes(keyOrPass), "AES")
                if (cipherMode.equals("ECB", ignoreCase = true) || ivHex == null) {
                    cipher.init(javax.crypto.Cipher.DECRYPT_MODE, keySpec)
                } else {
                    cipher.init(javax.crypto.Cipher.DECRYPT_MODE, keySpec, javax.crypto.spec.IvParameterSpec(hexToBytes(ivHex)))
                }
                return bytesToHex(cipher.doFinal(rawBytes))
            }
        }
    }

    private fun elementToJson(el: Element, docId: String? = null, idx: Int = -1): JSONObject {
        val attrs = JSONObject()
        for (attr in el.attributes()) {
            attrs.put(attr.key, attr.value)
        }
        return JSONObject()
            .put("html", el.html())
            .put("outerHtml", el.outerHtml())
            .put("text", el.text())
            .put("attrs", attrs)
            .apply {
                if (docId != null && idx >= 0) {
                    put("docId", docId)
                    put("idx", idx)
                }
            }
    }

    private fun executeFetch(url: String, initJson: String?): String {
        if (urlFilter != null && !urlFilter.invoke(url)) {
            throw SecurityException("URL blocked by host policy: $url")
        }
        val init = if (!initJson.isNullOrBlank() && initJson != "undefined" && initJson != "null") {
            runCatching { JSONObject(initJson) }.getOrNull()
        } else null

        val method = init?.optString("method", "GET")?.uppercase()?.ifBlank { "GET" } ?: "GET"
        val headersMap = mutableMapOf<String, String>()
        headersMap["User-Agent"] = DEFAULT_USER_AGENT
        init?.optJSONObject("headers")?.let { hObj ->
            for (key in hObj.keys()) {
                headersMap[key] = hObj.optString(key, "")
            }
        }

        val bodyStr = init?.optString("body", "")?.takeIf { init.has("body") && !init.isNull("body") }
        val formPairs = init?.optJSONArray("__formDataPairs")
        val mediaType = (headersMap["Content-Type"] ?: headersMap["content-type"] ?: "text/plain; charset=utf-8")
            .toMediaTypeOrNull()

        val reqBuilder = Request.Builder()
            .url(url)
            .headers(headersMap.toHeaders())

        if (method == "GET" || method == "HEAD") {
            reqBuilder.method(method, null)
        } else if (formPairs != null) {
            val multipart = okhttp3.MultipartBody.Builder().setType(okhttp3.MultipartBody.FORM)
            for (i in 0 until formPairs.length()) {
                val pair = formPairs.optJSONArray(i) ?: continue
                val key = pair.optString(0, "")
                val value = pair.optString(1, "")
                multipart.addFormDataPart(key, value)
            }
            reqBuilder.method(method, multipart.build())
        } else {
            val reqBody = (bodyStr ?: "").toRequestBody(mediaType)
            reqBuilder.method(method, reqBody)
        }

        var currentReq = reqBuilder.build()
        var hops = 0
        while (true) {
            effectiveHttpClient.newCall(currentReq).execute().use { resp ->
                val redirectUrl = resp.header("Location")
                if (resp.code in listOf(301, 302, 303, 307, 308) && !redirectUrl.isNullOrBlank() && hops < 5) {
                    val resolved = currentReq.url.resolve(redirectUrl)
                    if (resolved != null) {
                        if (urlFilter != null && !urlFilter.invoke(resolved.toString())) {
                            throw SecurityException("Redirect URL blocked by host policy: $resolved")
                        }
                        val isDomainMigration = currentReq.method == "POST" &&
                            resolved.host != currentReq.url.host &&
                            resolved.encodedPath == currentReq.url.encodedPath
                        val preserveMethod = isDomainMigration || resp.code == 307 || resp.code == 308
                        currentReq = if (preserveMethod) {
                            currentReq.newBuilder().url(resolved).build()
                        } else {
                            currentReq.newBuilder().url(resolved).method("GET", null).build()
                        }
                        hops++
                        return@use
                    }
                }
                return formatFetchResponse(resp)
            }
        }
    }

    private fun formatFetchResponse(resp: okhttp3.Response): String {
        val respHeaders = JSONObject()
        for (name in resp.headers.names()) {
            respHeaders.put(name.lowercase(), resp.header(name) ?: "")
        }
        val bodyText = resp.body?.let { body ->
            val src = body.source()
            val limit = maxResponseBytes
            if (limit > 0L) {
                src.request(limit + 1)
                if (src.buffer.size > limit) {
                    throw IllegalStateException("Response body exceeds $limit bytes")
                }
            }
            src.readUtf8()
        } ?: ""
        return JSONObject()
            .put("ok", resp.isSuccessful)
            .put("status", resp.code)
            .put("statusText", resp.message)
            .put("url", resp.request.url.toString())
            .put("headers", respHeaders)
            .put("body", bodyText)
            .toString()
    }

    companion object {
        private fun looksLikeTypeScript(src: String): Boolean {
            return Regex("""\b(let|const|var)\s+\w+\s*:\s*[A-Za-z_{\[(]""").containsMatchIn(src) ||
                Regex("""\b(interface|type)\s+\w+\s*[={<]""").containsMatchIn(src) ||
                Regex("""\)\s*:\s*Promise\s*<""").containsMatchIn(src)
        }

        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

        private val defaultHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .followRedirects(false)
                .build()
        }

        private val HOST_SHIM_JS = """
            const console = {
                log: (...args) => __tarina_log("LOG", args.map(String).join(" ")),
                info: (...args) => __tarina_log("INFO", args.map(String).join(" ")),
                debug: (...args) => __tarina_log("DEBUG", args.map(String).join(" ")),
                warn: (...args) => __tarina_log("WARN", args.map(String).join(" ")),
                error: (...args) => __tarina_log("ERROR", args.map(String).join(" ")),
                trace: (...args) => __tarina_log("TRACE", args.map(String).join(" "))
            };

            function ${'$'}getUserPreference(key) {
                const v = __tarina_pref_get(String(key));
                return v === null || v === undefined ? undefined : v;
            }

            function ${'$'}storeUserPreference(key, value) {
                __tarina_pref_set(String(key), value === undefined || value === null ? "" : String(value));
            }

            const ${'$'}store = {
                get: (key) => {
                    const raw = __tarina_store_get(String(key));
                    if (raw === null || raw === undefined) return undefined;
                    try { return JSON.parse(raw); } catch (_) { return raw; }
                },
                set: (key, val) => {
                    const encoded = val === undefined ? "null" : JSON.stringify(val);
                    __tarina_store_set(String(key), encoded);
                },
                remove: (key) => { __tarina_store_remove(String(key)); },
                clear: () => { __tarina_store_clear(); },
                keys: () => JSON.parse(__tarina_store_keys())
            };

            function ${'$'}sleep(ms) {
                return __tarina_sleep(Number(ms) || 0);
            }

            function btoa(str) {
                return __tarina_base64_encode(String(str));
            }

            function atob(str) {
                return __tarina_base64_decode(String(str));
            }

            const Buffer = {
                from: (input, encoding) => {
                    const enc = String(encoding || "utf8").toLowerCase();
                    let rawStr;
                    if (enc === "base64") {
                        rawStr = __tarina_base64_decode(String(input));
                    } else if (Array.isArray(input)) {
                        rawStr = String.fromCharCode(...input);
                    } else {
                        rawStr = String(input);
                    }
                    return {
                        toString: (outEnc) => {
                            const target = String(outEnc || "utf8").toLowerCase();
                            if (target === "base64") return __tarina_base64_encode(rawStr);
                            if (target === "hex") {
                                return Array.from(rawStr).map(c => c.charCodeAt(0).toString(16).padStart(2, "0")).join("");
                            }
                            return rawStr;
                        }
                    };
                }
            };

            class URLSearchParams {
                constructor(init) {
                    this._pairs = [];
                    if (typeof init === "string") {
                        const s = init.startsWith("?") ? init.slice(1) : init;
                        if (s.length > 0) {
                            for (const part of s.split("&")) {
                                const eq = part.indexOf("=");
                                if (eq === -1) {
                                    this._pairs.push([decodeURIComponent(part.replace(/\+/g, " ")), ""]);
                                } else {
                                    this._pairs.push([
                                        decodeURIComponent(part.slice(0, eq).replace(/\+/g, " ")),
                                        decodeURIComponent(part.slice(eq + 1).replace(/\+/g, " "))
                                    ]);
                                }
                            }
                        }
                    } else if (init && typeof init === "object") {
                        for (const k of Object.keys(init)) {
                            this._pairs.push([String(k), String(init[k])]);
                        }
                    }
                }
                get(name) {
                    const f = this._pairs.find(p => p[0] === String(name));
                    return f ? f[1] : null;
                }
                getAll(name) {
                    return this._pairs.filter(p => p[0] === String(name)).map(p => p[1]);
                }
                has(name) {
                    return this._pairs.some(p => p[0] === String(name));
                }
                set(name, value) {
                    this.delete(name);
                    this._pairs.push([String(name), String(value)]);
                }
                append(name, value) {
                    this._pairs.push([String(name), String(value)]);
                }
                delete(name) {
                    this._pairs = this._pairs.filter(p => p[0] !== String(name));
                }
                toString() {
                    return this._pairs
                        .map(p => encodeURIComponent(p[0]) + "=" + encodeURIComponent(p[1]))
                        .join("&");
                }
                forEach(cb) {
                    for (const p of this._pairs) cb(p[1], p[0], this);
                }
                [Symbol.iterator]() {
                    return this._pairs[Symbol.iterator]();
                }
            }

            class URL {
                constructor(input, base) {
                    const raw = __tarina_parse_url(String(input), base !== undefined ? String(base) : null);
                    if (!raw || raw === "null") {
                        throw new TypeError("Invalid URL: " + input);
                    }
                    const parsed = JSON.parse(raw);
                    this.href = parsed.href;
                    this.protocol = parsed.protocol;
                    this.host = parsed.host;
                    this.hostname = parsed.hostname;
                    this.port = parsed.port;
                    this.origin = parsed.origin;
                    this.pathname = parsed.pathname;
                    this.search = parsed.search;
                    this.hash = parsed.hash;
                    this.searchParams = new URLSearchParams(parsed.search);
                }
                toString() {
                    return this.href;
                }
            }

            class FormData {
                constructor() {
                    this._pairs = [];
                }
                append(name, value) {
                    this._pairs.push([String(name), String(value)]);
                }
                set(name, value) {
                    this.delete(name);
                    this._pairs.push([String(name), String(value)]);
                }
                get(name) {
                    const f = this._pairs.find(p => p[0] === String(name));
                    return f ? f[1] : null;
                }
                getAll(name) {
                    return this._pairs.filter(p => p[0] === String(name)).map(p => p[1]);
                }
                has(name) {
                    return this._pairs.some(p => p[0] === String(name));
                }
                delete(name) {
                    this._pairs = this._pairs.filter(p => p[0] !== String(name));
                }
                forEach(cb) {
                    for (const p of this._pairs) cb(p[1], p[0], this);
                }
                [Symbol.iterator]() {
                    return this._pairs[Symbol.iterator]();
                }
            }

            async function fetch(url, init) {
                let normalizedInit = init;
                if (init && init.body instanceof FormData) {
                    normalizedInit = Object.assign({}, init, {
                        body: undefined,
                        __formDataPairs: init.body._pairs
                    });
                } else if (init && init.body instanceof URLSearchParams) {
                    normalizedInit = Object.assign({}, init, {
                        body: init.body.toString()
                    });
                }
                const raw = await __tarina_fetch(String(url), normalizedInit ? JSON.stringify(normalizedInit) : null);
                const res = JSON.parse(raw);
                return {
                    ok: res.ok,
                    status: res.status,
                    statusText: res.statusText,
                    url: res.url,
                    headers: {
                        get: (name) => res.headers[String(name).toLowerCase()] ?? null
                    },
                    text: async () => res.body,
                    json: async () => JSON.parse(res.body)
                };
            }

            function __navElements(items, op, sel, untilSel) {
                const found = [];
                const seen = new Set();
                for (const item of items) {
                    const sub = item.docId
                        ? JSON.parse(__tarina_jsoup_nav(item.docId, item.idx, op, sel ?? null, untilSel ?? null))
                        : (op === "find" || op === "children"
                            ? JSON.parse(__tarina_jsoup_select(item.html, op === "children" ? (sel ? ":root > " + String(sel) : "") : String(sel)))
                            : []);
                    for (const s of sub) {
                        const key = s.docId ? (s.docId + ":" + s.idx) : (s.outerHtml + ":" + found.length);
                        if (!seen.has(key)) {
                            seen.add(key);
                            found.push(s);
                        }
                    }
                }
                return __wrapElements(found);
            }

            function __wrapElements(items) {
                const api = {
                    length: () => items.length,
                    text: () => items.map(e => e.text).join(" ").trim(),
                    html: () => items.length > 0 ? items[0].html : "",
                    attr: (name) => items.length > 0 ? (items[0].attrs[name] ?? undefined) : undefined,
                    attrs: () => items.length > 0 ? items[0].attrs : {},
                    first: () => __wrapElements(items.length > 0 ? [items[0]] : []),
                    last: () => __wrapElements(items.length > 0 ? [items[items.length - 1]] : []),
                    eq: (idx) => __wrapElements(items[idx] ? [items[idx]] : []),
                    find: (sel) => __navElements(items, "find", String(sel)),
                    children: (sel) => __navElements(items, "children", sel ? String(sel) : null),
                    parent: (sel) => __navElements(items, "parent", sel ? String(sel) : null),
                    parents: (sel) => __navElements(items, "parents", sel ? String(sel) : null),
                    parentsUntil: (sel, until) => __navElements(items, "parentsUntil", sel ? String(sel) : null, until ? String(until) : null),
                    next: (sel) => __navElements(items, "next", sel ? String(sel) : null),
                    nextAll: (sel) => __navElements(items, "nextAll", sel ? String(sel) : null),
                    nextUntil: (sel, until) => __navElements(items, "nextUntil", sel ? String(sel) : null, until ? String(until) : null),
                    prev: (sel) => __navElements(items, "prev", sel ? String(sel) : null),
                    prevAll: (sel) => __navElements(items, "prevAll", sel ? String(sel) : null),
                    prevUntil: (sel, until) => __navElements(items, "prevUntil", sel ? String(sel) : null, until ? String(until) : null),
                    siblings: (sel) => __navElements(items, "siblings", sel ? String(sel) : null),
                    has: (sel) => __navElements(items, "has", String(sel)),
                    is: (selOrFn) => {
                        if (typeof selOrFn === "function") {
                            return items.some((item, i) => Boolean(selOrFn(i, __wrapElements([item]))));
                        }
                        return __navElements(items, "is", String(selOrFn)).length() > 0;
                    },
                    not: (selOrFn) => {
                        if (typeof selOrFn === "function") {
                            return __wrapElements(items.filter((item, i) => !selOrFn(i, __wrapElements([item]))));
                        }
                        const matched = items.filter(item => __navElements([item], "is", String(selOrFn)).length() === 0);
                        return __wrapElements(matched);
                    },
                    each: (cb) => {
                        items.forEach((item, i) => cb(i, __wrapElements([item])));
                        return api;
                    },
                    map: (cb) => {
                        const mapped = items.map((item, i) => cb(i, __wrapElements([item])));
                        mapped.get = () => mapped;
                        return mapped;
                    },
                    toArray: () => items.map(item => __wrapElements([item])),
                    [Symbol.iterator]: () => items.map(item => __wrapElements([item]))[Symbol.iterator]()
                };
                return api;
            }

            function LoadDoc(html) {
                const docId = __tarina_jsoup_parse(String(html ?? ""));
                return function $(selector) {
                    if (typeof selector === "object" && selector !== null && typeof selector.text === "function") {
                        return selector;
                    }
                    const items = JSON.parse(__tarina_jsoup_select(docId, String(selector)));
                    return __wrapElements(items);
                };
            }

            const CryptoJS = (() => {
                function utf8ToHex(str) {
                    const b64 = __tarina_base64_encode(String(str));
                    return base64ToHex(b64);
                }
                function hexToUtf8(hex) {
                    return __tarina_base64_decode(hexToBase64(hex));
                }
                function hexToBytes(hex) {
                    const clean = String(hex || "").replace(/[^0-9a-fA-F]/g, "");
                    const out = [];
                    for (let i = 0; i + 1 < clean.length; i += 2) {
                        out.push(parseInt(clean.slice(i, i + 2), 16));
                    }
                    return out;
                }
                function bytesToHex(bytes) {
                    return Array.from(bytes, b => (b & 0xff).toString(16).padStart(2, "0")).join("");
                }
                function base64ToHex(b64) {
                    const chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
                    const clean = String(b64 || "").replace(/=+$/, "").replace(/\s+/g, "");
                    let bits = 0, val = 0;
                    const out = [];
                    for (let i = 0; i < clean.length; i++) {
                        const idx = chars.indexOf(clean[i]);
                        if (idx === -1) continue;
                        val = (val << 6) | idx;
                        bits += 6;
                        if (bits >= 8) {
                            bits -= 8;
                            out.push((val >> bits) & 0xff);
                        }
                    }
                    return bytesToHex(out);
                }
                function hexToBase64(hex) {
                    const bytes = hexToBytes(hex);
                    const chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
                    let out = "";
                    for (let i = 0; i < bytes.length; i += 3) {
                        const b0 = bytes[i];
                        const b1 = i + 1 < bytes.length ? bytes[i + 1] : 0;
                        const b2 = i + 2 < bytes.length ? bytes[i + 2] : 0;
                        const triplet = (b0 << 16) | (b1 << 8) | b2;
                        out += chars[(triplet >> 18) & 63];
                        out += chars[(triplet >> 12) & 63];
                        out += i + 1 < bytes.length ? chars[(triplet >> 6) & 63] : "=";
                        out += i + 2 < bytes.length ? chars[triplet & 63] : "=";
                    }
                    return out;
                }

                const enc = {
                    Hex: {
                        parse: (s) => wordArray(String(s || "")),
                        stringify: (wa) => String(wa && wa.__hex ? wa.__hex : "")
                    },
                    Utf8: {
                        parse: (s) => wordArray(utf8ToHex(String(s ?? ""))),
                        stringify: (wa) => hexToUtf8(wa && wa.__hex ? wa.__hex : "")
                    },
                    Base64: {
                        parse: (s) => wordArray(base64ToHex(String(s || ""))),
                        stringify: (wa) => hexToBase64(wa && wa.__hex ? wa.__hex : "")
                    },
                    Latin1: {
                        parse: (s) => wordArray(Array.from(String(s ?? ""), c => (c.charCodeAt(0) & 0xff).toString(16).padStart(2, "0")).join("")),
                        stringify: (wa) => hexToBytes(wa && wa.__hex ? wa.__hex : "").map(b => String.fromCharCode(b)).join("")
                    }
                };

                function wordArray(hex) {
                    const cleanHex = String(hex || "").toLowerCase();
                    return {
                        __hex: cleanHex,
                        sigBytes: cleanHex.length / 2,
                        toString: (encoder) => (encoder || enc.Hex).stringify({ __hex: cleanHex })
                    };
                }

                function toHex(input) {
                    if (input && typeof input === "object" && typeof input.__hex === "string") return input.__hex;
                    return utf8ToHex(String(input ?? ""));
                }

                return {
                    enc,
                    lib: {
                        WordArray: {
                            create: (words) => {
                                if (Array.isArray(words)) {
                                    return wordArray(words.map(w => ((w >>> 0).toString(16).padStart(8, "0"))).join(""));
                                }
                                return wordArray("");
                            }
                        }
                    },
                    mode: { CBC: "CBC", ECB: "ECB" },
                    pad: { Pkcs7: "Pkcs7" },
                    MD5: (msg) => wordArray(__tarina_crypto_hash("MD5", toHex(msg))),
                    SHA1: (msg) => wordArray(__tarina_crypto_hash("SHA-1", toHex(msg))),
                    SHA256: (msg) => wordArray(__tarina_crypto_hash("SHA-256", toHex(msg))),
                    SHA512: (msg) => wordArray(__tarina_crypto_hash("SHA-512", toHex(msg))),
                    HmacMD5: (msg, key) => wordArray(__tarina_crypto_hmac("HmacMD5", toHex(msg), toHex(key))),
                    HmacSHA1: (msg, key) => wordArray(__tarina_crypto_hmac("HmacSHA1", toHex(msg), toHex(key))),
                    HmacSHA256: (msg, key) => wordArray(__tarina_crypto_hmac("HmacSHA256", toHex(msg), toHex(key))),
                    HmacSHA512: (msg, key) => wordArray(__tarina_crypto_hmac("HmacSHA512", toHex(msg), toHex(key))),
                    AES: {
                        encrypt: (msg, keyOrPass, cfg) => {
                            const isPass = typeof keyOrPass === "string";
                            const keyArg = isPass ? keyOrPass : toHex(keyOrPass);
                            const ivHex = cfg && cfg.iv ? toHex(cfg.iv) : null;
                            const modeName = cfg && cfg.mode ? String(cfg.mode) : "CBC";
                            const b64 = __tarina_crypto_aes("encrypt", toHex(msg), keyArg, isPass, ivHex, modeName);
                            return {
                                ciphertext: enc.Base64.parse(b64),
                                toString: (formatter) => formatter ? formatter.stringify({ ciphertext: enc.Base64.parse(b64) }) : b64
                            };
                        },
                        decrypt: (cipher, keyOrPass, cfg) => {
                            const isPass = typeof keyOrPass === "string";
                            const keyArg = isPass ? keyOrPass : toHex(keyOrPass);
                            const ivHex = cfg && cfg.iv ? toHex(cfg.iv) : null;
                            const modeName = cfg && cfg.mode ? String(cfg.mode) : "CBC";
                            const cipherArg = (cipher && cipher.ciphertext)
                                ? enc.Base64.stringify(cipher.ciphertext)
                                : (cipher && typeof cipher.__hex === "string" ? hexToBase64(cipher.__hex) : String(cipher ?? ""));
                            const plainHex = __tarina_crypto_aes("decrypt", cipherArg, keyArg, isPass, ivHex, modeName);
                            return wordArray(plainHex);
                        }
                    }
                };
            })();

            globalThis.${'$'}scannerUtils = (() => {
                const STOP_WORDS = new Set(["the", "a", "an", "of", "and", "to", "in", "on", "at", "for", "with", "by", "from"]);
                const sanitizeQuery = (q) => String(q ?? "")
                    .replace(/[^\p{L}\p{N}\s]+/gu, " ")
                    .replace(/\s+/g, " ")
                    .trim();
                const getSignificantTokens = (title) => {
                    const clean = sanitizeQuery(title).toLowerCase();
                    if (!clean) return [];
                    const all = clean.split(" ").filter(Boolean);
                    const sig = all.filter(t => !STOP_WORDS.has(t));
                    return sig.length > 0 ? sig : all;
                };
                const extractSeasonNumber = (title) => {
                    const m = String(title ?? "").match(/(?:\bseason\s*|\bs)(\d+)\b/i);
                    return m ? parseInt(m[1], 10) : 0;
                };
                const extractPartNumber = (title) => {
                    const m = String(title ?? "").match(/\b(?:part|cour)\s*(\d+)\b/i);
                    return m ? parseInt(m[1], 10) : 0;
                };
                const normalizeTitle = (title) => {
                    const raw = String(title ?? "");
                    const normalized = sanitizeQuery(raw).toLowerCase();
                    return {
                        original: raw,
                        normalized,
                        tokens: getSignificantTokens(raw),
                        season: extractSeasonNumber(raw),
                        part: extractPartNumber(raw)
                    };
                };
                const compareTitles = (a, b) => {
                    const ta = new Set(getSignificantTokens(a));
                    const tb = new Set(getSignificantTokens(b));
                    if (ta.size === 0 || tb.size === 0) return 0;
                    let inter = 0;
                    for (const t of ta) if (tb.has(t)) inter++;
                    return inter / (ta.size + tb.size - inter);
                };
                const findBestMatch = (query, candidates) => {
                    if (!Array.isArray(candidates) || candidates.length === 0) return null;
                    let best = candidates[0];
                    let bestScore = -1;
                    for (const c of candidates) {
                        const score = compareTitles(query, c);
                        if (score > bestScore) {
                            bestScore = score;
                            best = c;
                        }
                    }
                    return best;
                };
                const buildSmartSearchTitles = (titles) => {
                    const list = Array.isArray(titles) ? titles : (titles ? [titles] : []);
                    const out = [];
                    const seen = new Set();
                    for (const t of list) {
                        const raw = String(t ?? "").trim();
                        if (!raw) continue;
                        for (const v of [raw, sanitizeQuery(raw)]) {
                            if (v && !seen.has(v.toLowerCase())) {
                                seen.add(v.toLowerCase());
                                out.push(v);
                            }
                        }
                    }
                    return { titles: out };
                };
                return {
                    sanitizeQuery,
                    getSignificantTokens,
                    extractSeasonNumber,
                    extractPartNumber,
                    normalizeTitle,
                    compareTitles,
                    findBestMatch,
                    buildSmartSearchTitles,
                    buildSearchQuery: (q) => sanitizeQuery(q),
                    buildSeasonQuery: (q, s) => (sanitizeQuery(q) + " season " + s).trim(),
                    buildPartQuery: (q, p) => (sanitizeQuery(q) + " part " + p).trim()
                };
            })();

            globalThis.${'$'}habari = (() => {
                const parse = (input) => {
                    const raw = String(input ?? "");
                    const groupMatch = raw.match(/^\s*\[([^\]]+)\]/);
                    const releaseGroup = groupMatch ? groupMatch[1].trim() : "";
                    const resMatch = raw.match(/\b(2160p|1440p|1080p|720p|540p|480p|360p|4K)\b/i);
                    const videoResolution = resMatch ? resMatch[1].toLowerCase() : "";
                    const seasonMatch = raw.match(/(?:\bS|\bSeason\s*)(\d{1,2})\b/i);
                    const seasonNumber = seasonMatch ? [String(parseInt(seasonMatch[1], 10))] : [];
                    const epMatch = raw.match(/(?:\bE|\bEP|\bEpisode\s*|-\s+)(\d{1,4})\b/i);
                    const episodeNumber = epMatch ? [String(parseInt(epMatch[1], 10))] : [];
                    const cleaned = raw
                        .replace(/^\s*\[[^\]]+\]\s*/g, "")
                        .replace(/\.[a-z0-9]{2,4}$/i, "")
                        .replace(/\[[^\]]*\]|\([^)]*\)/g, " ")
                        .replace(/\b(2160p|1440p|1080p|720p|540p|480p|360p|4K|x264|x265|HEVC|10bit|AAC|FLAC|WEB-DL|WEBRip|BluRay|BDRip)\b/gi, " ")
                        .replace(/(?:\bS\d{1,2}E\d{1,4}|\bSeason\s*\d+|\s-\s+\d+.*)$/i, " ")
                        .replace(/[._]+/g, " ")
                        .replace(/\s+/g, " ")
                        .trim();
                    return {
                        title: cleaned || raw,
                        formatted_title: cleaned || raw,
                        release_group: releaseGroup,
                        video_resolution: videoResolution,
                        season_number: seasonNumber,
                        episode_number: episodeNumber
                    };
                };
                return { parse };
            })();

            globalThis.${'$'}isOffline = () => Boolean(__tarina_is_offline());
            Object.defineProperty(globalThis, "__isOffline__", {
                get: () => Boolean(__tarina_is_offline()),
                configurable: true
            });

            globalThis.${'$'}toString = (value) => {
                if (value === null || value === undefined) return "";
                if (typeof value === "string") return value;
                if (value instanceof Uint8Array) {
                    let s = "";
                    for (let i = 0; i < value.length; i++) s += String.fromCharCode(value[i]);
                    try { return decodeURIComponent(escape(s)); } catch (_) { return s; }
                }
                if (typeof value === "object") {
                    try { return JSON.stringify(value); } catch (_) { return String(value); }
                }
                return String(value);
            };

            globalThis.${'$'}toBytes = (value) => {
                if (value instanceof Uint8Array) return value;
                if (value instanceof ArrayBuffer) return new Uint8Array(value);
                if (Array.isArray(value)) return new Uint8Array(value);
                const str = value === null || value === undefined ? "" : String(value);
                const utf8 = unescape(encodeURIComponent(str));
                const out = new Uint8Array(utf8.length);
                for (let i = 0; i < utf8.length; i++) out[i] = utf8.charCodeAt(i);
                return out;
            };

            globalThis.${'$'}await = (promise) => promise;

            globalThis.${'$'}clone = (value) => {
                if (value === null || typeof value !== "object") return value;
                try { return JSON.parse(JSON.stringify(value)); } catch (_) { return value; }
            };

            globalThis.${'$'}replace = (target, newValue) => {
                if (target && typeof target === "object" && newValue && typeof newValue === "object") {
                    if (Array.isArray(target) && Array.isArray(newValue)) {
                        target.length = 0;
                        for (let i = 0; i < newValue.length; i++) target.push(newValue[i]);
                    } else {
                        for (const k of Object.keys(target)) delete target[k];
                        Object.assign(target, newValue);
                    }
                }
            };

            globalThis.${'$'}arrayOf = () => [];

            globalThis.${'$'}unmarshalJSON = (data, dst) => {
                const parsed = typeof data === "string" ? JSON.parse(data) : globalThis.${'$'}clone(data);
                if (dst && typeof dst === "object" && parsed && typeof parsed === "object") {
                    globalThis.${'$'}replace(dst, parsed);
                }
                return parsed;
            };

            globalThis.${'$'}torrentUtils = {
                getMagnetLinkFromTorrentData: (b64) => __tarina_torrent_magnet(String(b64 ?? ""))
            };

            globalThis.${'$'}goFeed = {
                parse: (xml) => JSON.parse(__tarina_gofeed_parse(String(xml ?? "")))
            };

            const __decodeBase64ToBytes = (b64) => {
                const raw = __tarina_base64_decode(String(b64 ?? ""));
                const out = new Uint8Array(raw.length);
                for (let i = 0; i < raw.length; i++) out[i] = raw.charCodeAt(i);
                return out;
            };

            const __tryJsonParse = (raw) => {
                if (raw === null || raw === undefined) return raw;
                try { return JSON.parse(raw); } catch (_) { return raw; }
            };

            class ChromeDP {
                static async newBrowser(options) {
                    const id = await __tarina_cdp_new_browser(options ? JSON.stringify(options) : null);
                    return {
                        navigate: (url) => __tarina_cdp_call(id, "navigate", String(url ?? ""), null),
                        waitVisible: (selector) => __tarina_cdp_call(id, "waitVisible", String(selector ?? ""), null),
                        waitReady: (selector) => __tarina_cdp_call(id, "waitReady", String(selector ?? ""), null),
                        click: (selector) => __tarina_cdp_call(id, "click", String(selector ?? ""), null),
                        sendKeys: (selector, keys) => __tarina_cdp_call(id, "sendKeys", String(selector ?? ""), String(keys ?? "")),
                        evaluate: async (jsCode) => __tryJsonParse(await __tarina_cdp_call(id, "evaluate", String(jsCode ?? ""), null)),
                        innerHTML: (selector) => __tarina_cdp_call(id, "innerHTML", String(selector ?? ""), null),
                        outerHTML: (selector) => __tarina_cdp_call(id, "outerHTML", String(selector ?? ""), null),
                        text: (selector) => __tarina_cdp_call(id, "text", String(selector ?? ""), null),
                        attribute: (selector, attr) => __tarina_cdp_call(id, "attribute", String(selector ?? ""), String(attr ?? "")),
                        screenshot: async (selector) => __decodeBase64ToBytes(await __tarina_cdp_call(id, "screenshot", selector ? String(selector) : null, null)),
                        fullScreenshot: async () => __decodeBase64ToBytes(await __tarina_cdp_call(id, "fullScreenshot", null, null)),
                        sleep: (ms) => __tarina_sleep(Number(ms) || 0),
                        listenBrowser: () => {},
                        listenTarget: () => {},
                        executeCDP: async (method, params) => __tryJsonParse(await __tarina_cdp_call(id, "executeCDP", String(method ?? ""), params ? JSON.stringify(params) : null)),
                        close: () => __tarina_cdp_call(id, "close", null, null)
                    };
                }

                static scrape(url, options) {
                    return __tarina_cdp_scrape(String(url ?? ""), options ? JSON.stringify(options) : null);
                }

                static async screenshot(url, options) {
                    const b64 = await __tarina_cdp_screenshot(String(url ?? ""), options ? JSON.stringify(options) : null);
                    return __decodeBase64ToBytes(b64);
                }

                static async evaluate(url, jsCode, options) {
                    const raw = await __tarina_cdp_evaluate(String(url ?? ""), String(jsCode ?? ""), options ? JSON.stringify(options) : null);
                    return __tryJsonParse(raw);
                }
            }
            globalThis.ChromeDP = ChromeDP;
        """.trimIndent()
    }
}
