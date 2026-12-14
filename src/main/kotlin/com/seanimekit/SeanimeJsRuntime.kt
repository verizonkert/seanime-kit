package com.seanimekit

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.asyncFunction
import com.dokar.quickjs.binding.function
import com.dokar.quickjs.quickJs
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.Headers.Companion.toHeaders
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.util.concurrent.TimeUnit

/**
 * Sandboxed QuickJS runtime that executes Seanime-compatible `provider.js` scripts.
 *
 * Provides the standard Seanime host globals:
 * - `fetch(url, init)` backed by [OkHttpClient]
 * - `LoadDoc(html)` Cheerio-like HTML selector backed by [Jsoup]
 * - `console.log / warn / error`
 */
class SeanimeJsRuntime(
    private val scriptContent: String,
    private val httpClient: OkHttpClient = defaultHttpClient,
    private val isTypeScript: Boolean = false
) {
    private val executableJs: String by lazy {
        if (isTypeScript || looksLikeTypeScript(scriptContent)) {
            TypeScriptStripper.strip(scriptContent)
        } else {
            scriptContent
        }
    }
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
    }

    suspend fun getSettings(): SeanimeSettings {
        val raw = runProviderCall(
            "typeof __provider.getSettings === 'function' ? JSON.stringify(__provider.getSettings()) : '{}'"
        )
        return runCatching { json.decodeFromString<SeanimeSettings>(raw) }
            .getOrDefault(SeanimeSettings())
    }

    suspend fun search(query: String, year: Int? = null): List<SeanimeSearchResult> {
        val opts = JSONObject().put("query", query).apply {
            if (year != null) put("year", year)
        }
        val raw = runProviderCall("JSON.stringify(await __provider.search($opts))")
        return runCatching { json.decodeFromString<List<SeanimeSearchResult>>(raw) }
            .getOrDefault(emptyList())
    }

    suspend fun findChapters(mangaId: String): List<SeanimeChapterDetails> {
        val idJson = JSONObject.quote(mangaId)
        val raw = runProviderCall("JSON.stringify(await __provider.findChapters($idJson))")
        return runCatching { json.decodeFromString<List<SeanimeChapterDetails>>(raw) }
            .getOrDefault(emptyList())
    }

    suspend fun findChapterPages(chapterId: String): List<SeanimeChapterPage> {
        val idJson = JSONObject.quote(chapterId)
        val raw = runProviderCall("JSON.stringify(await __provider.findChapterPages($idJson))")
        return runCatching { json.decodeFromString<List<SeanimeChapterPage>>(raw) }
            .getOrDefault(emptyList())
    }

    suspend fun findMangaDetails(mangaId: String): SeanimeMangaDetails? {
        val idJson = JSONObject.quote(mangaId)
        val raw = runProviderCall(
            "typeof __provider.getManga === 'function' ? JSON.stringify(await __provider.getManga($idJson)) : 'null'"
        )
        if (raw.isBlank() || raw == "null") return null
        return runCatching { json.decodeFromString<SeanimeMangaDetails>(raw) }.getOrNull()
    }

    private suspend fun runProviderCall(expression: String): String = withContext(Dispatchers.IO) {
        val deferred = CompletableDeferred<String>()
        quickJs(Dispatchers.IO) {
            bindHostApis(this)
            function("__tarina_resolve") { args ->
                deferred.complete(args.getOrNull(0)?.toString() ?: "null")
            }
            function("__tarina_reject") { args ->
                deferred.completeExceptionally(
                    RuntimeException(args.getOrNull(0)?.toString() ?: "Unknown JS error")
                )
            }
            evaluate<Any?>(HOST_SHIM_JS, asModule = false)
            evaluate<Any?>(executableJs, asModule = false)
            evaluate<Any?>(
                """
                (async () => {
                    try {
                        const __provider = new Provider();
                        __tarina_resolve(String($expression));
                    } catch (e) {
                        __tarina_reject(e ? ((e.message || String(e)) + "\n" + (e.stack || "")) : "Unknown JS error");
                    }
                })()
                """.trimIndent(),
                asModule = false
            )
            deferred.await()
        }
    }

    private fun bindHostApis(quickJs: QuickJs) {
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

        quickJs.function("__tarina_jsoup_select") { args ->
            val html = args.getOrNull(0)?.toString() ?: ""
            val selector = args.getOrNull(1)?.toString() ?: ""
            val doc = Jsoup.parseBodyFragment(html)
            val elements = if (selector.isBlank()) doc.body().children() else doc.select(selector)
            val out = JSONArray()
            for (el in elements) {
                out.put(elementToJson(el))
            }
            out.toString()
        }
    }

    private fun elementToJson(el: Element): JSONObject {
        val attrs = JSONObject()
        for (attr in el.attributes()) {
            attrs.put(attr.key, attr.value)
        }
        return JSONObject()
            .put("html", el.html())
            .put("outerHtml", el.outerHtml())
            .put("text", el.text())
            .put("attrs", attrs)
    }

    private fun executeFetch(url: String, initJson: String?): String {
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
        val mediaType = (headersMap["Content-Type"] ?: headersMap["content-type"] ?: "text/plain; charset=utf-8")
            .toMediaTypeOrNull()

        val reqBuilder = Request.Builder()
            .url(url)
            .headers(headersMap.toHeaders())

        if (method == "GET" || method == "HEAD") {
            reqBuilder.method(method, null)
        } else {
            val reqBody = (bodyStr ?: "").toRequestBody(mediaType)
            reqBuilder.method(method, reqBody)
        }

        httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val respHeaders = JSONObject()
            for (name in resp.headers.names()) {
                respHeaders.put(name.lowercase(), resp.header(name) ?: "")
            }
            val bodyText = resp.body?.string() ?: ""
            return JSONObject()
                .put("ok", resp.isSuccessful)
                .put("status", resp.code)
                .put("statusText", resp.message)
                .put("url", resp.request.url.toString())
                .put("headers", respHeaders)
                .put("body", bodyText)
                .toString()
        }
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
                .followRedirects(true)
                .build()
        }

        private val HOST_SHIM_JS = """
            const console = {
                log: (...args) => __tarina_log("LOG", args.map(String).join(" ")),
                warn: (...args) => __tarina_log("WARN", args.map(String).join(" ")),
                error: (...args) => __tarina_log("ERROR", args.map(String).join(" "))
            };

            function ${'$'}getUserPreference(key) {
                return undefined;
            }

            function ${'$'}storeUserPreference(key, value) {
                // no-op default
            }

            async function fetch(url, init) {
                const raw = await __tarina_fetch(String(url), init ? JSON.stringify(init) : null);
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

            function __wrapElements(items) {
                const api = {
                    length: items.length,
                    text: () => items.map(e => e.text).join(" ").trim(),
                    html: () => items.length > 0 ? items[0].html : "",
                    attr: (name) => items.length > 0 ? (items[0].attrs[name] ?? undefined) : undefined,
                    first: () => __wrapElements(items.length > 0 ? [items[0]] : []),
                    last: () => __wrapElements(items.length > 0 ? [items[items.length - 1]] : []),
                    eq: (idx) => __wrapElements(items[idx] ? [items[idx]] : []),
                    find: (sel) => {
                        const found = [];
                        for (const item of items) {
                            const sub = JSON.parse(__tarina_jsoup_select(item.html, String(sel)));
                            for (const s of sub) found.push(s);
                        }
                        return __wrapElements(found);
                    },
                    each: (cb) => {
                        items.forEach((item, i) => cb(i, __wrapElements([item])));
                        return api;
                    },
                    map: (cb) => {
                        const mapped = items.map((item, i) => cb(i, __wrapElements([item])));
                        return { get: () => mapped };
                    },
                    toArray: () => items.map(item => __wrapElements([item]))
                };
                return api;
            }

            function LoadDoc(html) {
                const rootHtml = String(html ?? "");
                return function $(selector) {
                    if (typeof selector === "object" && selector !== null && typeof selector.text === "function") {
                        return selector;
                    }
                    const items = JSON.parse(__tarina_jsoup_select(rootHtml, String(selector)));
                    return __wrapElements(items);
                };
            }
        """.trimIndent()
    }
}
