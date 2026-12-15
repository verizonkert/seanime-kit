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
            .onFailure { println("[SeanimeJsRuntime] search decode failed: ${it.message}") }
            .getOrDefault(emptyList())
    }

    suspend fun findChapters(mangaId: String): List<SeanimeChapterDetails> {
        val idJson = JSONObject.quote(mangaId)
        val raw = runProviderCall("JSON.stringify(await __provider.findChapters($idJson))")
        return runCatching { json.decodeFromString<List<SeanimeChapterDetails>>(raw) }
            .onFailure { println("[SeanimeJsRuntime] findChapters decode failed: ${it.message}") }
            .getOrDefault(emptyList())
    }

    suspend fun findChapterPages(chapterId: String): List<SeanimeChapterPage> {
        val idJson = JSONObject.quote(chapterId)
        val raw = runProviderCall("JSON.stringify(await __provider.findChapterPages($idJson))")
        return runCatching { json.decodeFromString<List<SeanimeChapterPage>>(raw) }
            .onFailure { println("[SeanimeJsRuntime] findChapterPages decode failed: ${it.message}") }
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

        quickJs.asyncFunction("__tarina_sleep") { args ->
            val ms = (args.getOrNull(0) as? Number)?.toLong()?.coerceIn(0L, 30_000L) ?: 0L
            kotlinx.coroutines.delay(ms)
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
            httpClient.newCall(currentReq).execute().use { resp ->
                val redirectUrl = resp.header("Location")
                if (resp.code in listOf(301, 302, 303, 307, 308) && !redirectUrl.isNullOrBlank() && hops < 5) {
                    val resolved = currentReq.url.resolve(redirectUrl)
                    if (resolved != null) {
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
                return undefined;
            }

            function ${'$'}storeUserPreference(key, value) {
                // no-op default
            }

            const __memoryStore = {};
            const ${'$'}store = {
                get: (key) => __memoryStore[String(key)],
                set: (key, val) => { __memoryStore[String(key)] = val; },
                remove: (key) => { delete __memoryStore[String(key)]; },
                clear: () => { for (const k of Object.keys(__memoryStore)) delete __memoryStore[k]; },
                keys: () => Object.keys(__memoryStore)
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
                    find: (sel) => {
                        const found = [];
                        for (const item of items) {
                            const sub = JSON.parse(__tarina_jsoup_select(item.html, String(sel)));
                            for (const s of sub) found.push(s);
                        }
                        return __wrapElements(found);
                    },
                    children: (sel) => {
                        const found = [];
                        const q = sel ? ":root > " + String(sel) : "";
                        for (const item of items) {
                            const sub = JSON.parse(__tarina_jsoup_select(item.html, q));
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
                        mapped.get = () => mapped;
                        return mapped;
                    },
                    toArray: () => items.map(item => __wrapElements([item])),
                    [Symbol.iterator]: () => items.map(item => __wrapElements([item]))[Symbol.iterator]()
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
