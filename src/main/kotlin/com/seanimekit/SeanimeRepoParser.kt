package com.seanimekit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Parses Seanime Marketplace / repository indexes (e.g. `Bas1874/Seanime-Marketplace`)
 * and filters to supported headless provider types (`manga-provider`, `onlinestream-provider`,
 * `anime-torrent-provider`, `custom-source`), skipping desktop UI `plugin` entries.
 */
object SeanimeRepoParser {

    const val MANGA_PROVIDER_TYPE = "manga-provider"
    const val ONLINESTREAM_PROVIDER_TYPE = "onlinestream-provider"
    const val ANIME_TORRENT_PROVIDER_TYPE = "anime-torrent-provider"
    const val CUSTOM_SOURCE_TYPE = "custom-source"

    val SUPPORTED_TYPES: Set<String> = setOf(
        MANGA_PROVIDER_TYPE,
        ONLINESTREAM_PROVIDER_TYPE,
        ANIME_TORRENT_PROVIDER_TYPE,
        CUSTOM_SOURCE_TYPE
    )

    private data class CachedRepoResponse(
        val body: String,
        val eTag: String?,
        val lastModified: String?
    )

    private val repoCache = java.util.concurrent.ConcurrentHashMap<String, CachedRepoResponse>()

    const val DEFAULT_MAX_RESPONSE_BYTES: Long = 10L * 1024 * 1024
    const val DEFAULT_RETRY_COUNT: Int = 2

    /**
     * Clears the in-memory HTTP `ETag` / `Last-Modified` cache used by repository fetches.
     */
    fun clearRepositoryCache() {
        repoCache.clear()
    }

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /**
     * Fetches a Seanime Marketplace JSON URL (or single `manifest.json` URL) and returns
     * all extensions matching [allowedTypes] (defaults to all 4 headless provider types).
     * Returns an empty list if the network request or JSON parsing fails
     * (use [fetchExtensionsOrThrow] to handle errors).
     */
    suspend fun fetchExtensions(
        repoUrl: String,
        allowedTypes: Set<String> = SUPPORTED_TYPES,
        forceRefresh: Boolean = false
    ): List<SeanimeRemoteExtension> =
        try {
            fetchExtensionsOrThrow(repoUrl, allowedTypes, forceRefresh)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            emptyList()
        }

    /**
     * Fetches a Seanime Marketplace JSON URL (or single `manifest.json` URL) and throws
     * [IllegalStateException] if the network request fails, allowing callers to distinguish
     * a network failure from a valid empty marketplace.
     */
    suspend fun fetchExtensionsOrThrow(
        repoUrl: String,
        allowedTypes: Set<String> = SUPPORTED_TYPES,
        forceRefresh: Boolean = false
    ): List<SeanimeRemoteExtension> = withContext(Dispatchers.IO) {
        val body = httpGetSuspend(repoUrl, useCache = true, forceRefresh = forceRefresh)
            ?: throw IllegalStateException("Failed to fetch marketplace from $repoUrl")
        parseMarketplace(body, allowedTypes)
    }

    /**
     * Fetches and merges extensions across multiple [repoUrls], keeping the highest SemVer
     * entry when the same extension ID appears in more than one repository.
     */
    suspend fun fetchRepositories(
        repoUrls: List<String>,
        allowedTypes: Set<String> = SUPPORTED_TYPES,
        forceRefresh: Boolean = false
    ): List<SeanimeRemoteExtension> {
        if (repoUrls.isEmpty()) return emptyList()
        val byId = linkedMapOf<String, SeanimeRemoteExtension>()
        var succeeded = 0
        var lastError: Throwable? = null
        for (url in repoUrls) {
            val items = try {
                fetchExtensionsOrThrow(url, allowedTypes, forceRefresh)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastError = t
                if (repoUrls.size == 1) throw t
                continue
            }
            succeeded++
            for (item in items) {
                val existing = byId[item.id]
                if (existing == null || compareSemVer(item.version, existing.version) > 0) {
                    byId[item.id] = item
                }
            }
        }
        if (succeeded == 0 && lastError != null) throw lastError
        return byId.values.toList()
    }

    /**
     * Fetches only `manga-provider` extensions from [repoUrl].
     */
    suspend fun fetchMangaExtensions(repoUrl: String): List<SeanimeRemoteExtension> =
        fetchExtensions(repoUrl, setOf(MANGA_PROVIDER_TYPE))

    suspend fun fetchMangaExtensionsOrThrow(repoUrl: String): List<SeanimeRemoteExtension> =
        fetchExtensionsOrThrow(repoUrl, setOf(MANGA_PROVIDER_TYPE))

    /**
     * Fetches only `onlinestream-provider` (anime streaming) extensions from [repoUrl].
     */
    suspend fun fetchAnimeExtensions(repoUrl: String): List<SeanimeRemoteExtension> =
        fetchExtensions(repoUrl, setOf(ONLINESTREAM_PROVIDER_TYPE))

    suspend fun fetchAnimeExtensionsOrThrow(repoUrl: String): List<SeanimeRemoteExtension> =
        fetchExtensionsOrThrow(repoUrl, setOf(ONLINESTREAM_PROVIDER_TYPE))

    /**
     * Fetches only `anime-torrent-provider` extensions from [repoUrl].
     */
    suspend fun fetchTorrentExtensions(repoUrl: String): List<SeanimeRemoteExtension> =
        fetchExtensions(repoUrl, setOf(ANIME_TORRENT_PROVIDER_TYPE))

    suspend fun fetchTorrentExtensionsOrThrow(repoUrl: String): List<SeanimeRemoteExtension> =
        fetchExtensionsOrThrow(repoUrl, setOf(ANIME_TORRENT_PROVIDER_TYPE))

    /**
     * Fetches only `custom-source` extensions from [repoUrl].
     */
    suspend fun fetchCustomSourceExtensions(repoUrl: String): List<SeanimeRemoteExtension> =
        fetchExtensions(repoUrl, setOf(CUSTOM_SOURCE_TYPE))

    suspend fun fetchCustomSourceExtensionsOrThrow(repoUrl: String): List<SeanimeRemoteExtension> =
        fetchExtensionsOrThrow(repoUrl, setOf(CUSTOM_SOURCE_TYPE))

    /**
     * Parses a Seanime Marketplace JSON string (array or object wrapper) and returns
     * entries matching [allowedTypes] (defaults to `manga-provider` for backward compatibility).
     */
    fun parseMarketplace(
        rawJson: String,
        allowedTypes: Set<String> = setOf(MANGA_PROVIDER_TYPE)
    ): List<SeanimeRemoteExtension> {
        val trimmed = rawJson.trim()
        if (trimmed.isEmpty()) return emptyList()

        val items = mutableListOf<JSONObject>()
        if (trimmed.startsWith("[")) {
            val arr = JSONArray(trimmed)
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let(items::add)
            }
        } else if (trimmed.startsWith("{")) {
            val obj = JSONObject(trimmed)
            val nested = obj.optJSONArray("extensions")
                ?: obj.optJSONArray("plugins")
                ?: obj.optJSONArray("items")
                ?: obj.optJSONArray("data")
            if (nested != null) {
                for (i in 0 until nested.length()) {
                    nested.optJSONObject(i)?.let(items::add)
                }
            } else {
                items.add(obj)
            }
        }

        val normalizedTypes = allowedTypes.map { it.lowercase() }.toSet()
        return items.mapNotNull { parseEntryIfAllowed(it, normalizedTypes) }
    }

    private fun parseEntryIfAllowed(obj: JSONObject, allowedTypes: Set<String>): SeanimeRemoteExtension? {
        val type = obj.optString("type", "").trim()
        if (type.lowercase() !in allowedTypes) {
            return null
        }

        val id = obj.optString("id", "").trim()
        val name = obj.optString("name", "").trim()
        if (id.isBlank() || name.isBlank()) return null

        val scriptLang = obj.optString("language", "javascript").ifBlank { "javascript" }
        val manifestUri = obj.optString("manifestURI", "").trim()
        val payloadUri = obj.optString("payloadURI", "").takeIf { it.isNotBlank() }
        val payloadInline = obj.optString("payload", "").takeIf { it.isNotBlank() }
        if (payloadUri == null && payloadInline == null && manifestUri.isBlank()) return null

        val userConfigObj = obj.optJSONObject("userConfig")
        val userConfig = userConfigObj?.let { uc ->
            val fieldsArr = uc.optJSONArray("fields") ?: JSONArray()
            val fields = (0 until fieldsArr.length()).mapNotNull { i ->
                val f = fieldsArr.optJSONObject(i) ?: return@mapNotNull null
                val fName = f.optString("name", "").trim()
                if (fName.isBlank()) return@mapNotNull null
                val optionsArr = f.optJSONArray("options")
                val options = if (optionsArr != null) {
                    (0 until optionsArr.length()).mapNotNull { j ->
                        val o = optionsArr.optJSONObject(j) ?: return@mapNotNull null
                        val v = o.optString("value", "")
                        if (v.isBlank()) return@mapNotNull null
                        SeanimeUserConfigSelectOption(
                            value = v,
                            label = o.optString("label", v)
                        )
                    }
                } else emptyList()
                SeanimeUserConfigField(
                    type = f.optString("type", "text").ifBlank { "text" },
                    name = fName,
                    label = f.optString("label", ""),
                    options = options,
                    default = if (f.has("default") && !f.isNull("default")) f.optString("default", "") else null
                )
            }
            SeanimeUserConfig(
                version = uc.optInt("version", 1),
                requiresConfig = uc.optBoolean("requiresConfig", false),
                fields = fields
            )
        }

        val permsArr = obj.optJSONArray("permissions")
        val permissions = if (permsArr != null) {
            (0 until permsArr.length()).mapNotNull { permsArr.optString(it).takeIf { p -> p.isNotBlank() } }
        } else emptyList()

        val tagsArr = obj.optJSONArray("tags")
        val tags = if (tagsArr != null) {
            (0 until tagsArr.length()).mapNotNull { tagsArr.optString(it).trim().takeIf { t -> t.isNotBlank() } }
        } else emptyList()

        return SeanimeRemoteExtension(
            id = id,
            name = name,
            version = obj.optString("version", "1.0.0").ifBlank { "1.0.0" },
            semverConstraint = obj.optString("semverConstraint", "").takeIf { it.isNotBlank() },
            lang = obj.optString("lang", "all").ifBlank { "all" },
            type = type,
            scriptLanguage = scriptLang,
            manifestUri = obj.optString("manifestURI", ""),
            payloadUri = payloadUri,
            payloadInline = payloadInline,
            iconUrl = obj.optString("icon", "").takeIf { it.isNotBlank() },
            website = obj.optString("website", "").takeIf { it.isNotBlank() },
            readme = obj.optString("readme", "").takeIf { it.isNotBlank() },
            notes = obj.optString("notes", "").takeIf { it.isNotBlank() },
            description = obj.optString("description", "").takeIf { it.isNotBlank() },
            author = obj.optString("author", "").takeIf { it.isNotBlank() },
            isNsfw = obj.optBoolean("isNSFW", obj.optBoolean("nsfw", false)),
            tags = tags,
            permissions = permissions,
            userConfig = userConfig
        )
    }

    internal suspend fun httpGetSuspend(
        url: String,
        useCache: Boolean = false,
        forceRefresh: Boolean = false,
        maxRetries: Int = DEFAULT_RETRY_COUNT,
        maxBytes: Long = DEFAULT_MAX_RESPONSE_BYTES
    ): String? {
        var attempt = 0
        while (true) {
            try {
                return executeSingleGetSuspend(url, useCache, forceRefresh, maxBytes)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (e: java.io.IOException) {
                if (attempt >= maxRetries) return null
                attempt++
                kotlinx.coroutines.delay(150L * attempt)
            }
        }
    }

    private suspend fun executeSingleGetSuspend(
        url: String,
        useCache: Boolean,
        forceRefresh: Boolean,
        maxBytes: Long
    ): String? =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            val cached = if (useCache && !forceRefresh) repoCache[url] else null
            val reqBuilder = Request.Builder()
                .url(url)
                .header("User-Agent", "seanime-kit/0.1")
                .header("Accept", "application/json, text/plain, */*")
            if (forceRefresh) {
                reqBuilder.cacheControl(okhttp3.CacheControl.FORCE_NETWORK)
            } else if (cached != null) {
                cached.eTag?.let { reqBuilder.header("If-None-Match", it) }
                cached.lastModified?.let { reqBuilder.header("If-Modified-Since", it) }
            }
            val call = client.newCall(reqBuilder.build())
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (cont.isActive) {
                        cont.resumeWith(Result.failure(e))
                    }
                }

                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    response.use { resp ->
                        if (resp.code == 304 && cached != null) {
                            if (cont.isActive) cont.resumeWith(Result.success(cached.body))
                            return
                        }
                        if (!resp.isSuccessful) {
                            if (cont.isActive) cont.resumeWith(Result.success(null))
                            return
                        }
                        val body = runCatching { readBoundedBody(resp.body, maxBytes) }.getOrNull()
                        if (useCache && body != null) {
                            val eTag = resp.header("ETag")
                            val lastModified = resp.header("Last-Modified")
                            if (eTag != null || lastModified != null) {
                                repoCache[url] = CachedRepoResponse(body, eTag, lastModified)
                            }
                        }
                        if (cont.isActive) {
                            cont.resumeWith(Result.success(body))
                        }
                    }
                }
            })
        }

    private fun readBoundedBody(body: okhttp3.ResponseBody?, maxBytes: Long): String? {
        if (body == null) return null
        val contentLength = body.contentLength()
        if (contentLength > maxBytes) {
            throw IllegalStateException("Response size $contentLength bytes exceeds $maxBytes byte limit")
        }
        val source = body.source()
        val buffer = okio.Buffer()
        var total = 0L
        while (true) {
            val read = source.read(buffer, 8192L)
            if (read == -1L) break
            total += read
            if (total > maxBytes) {
                throw IllegalStateException("Response size exceeds $maxBytes byte limit")
            }
        }
        return buffer.readUtf8()
    }

    internal fun httpGet(url: String): String? {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "seanime-kit/0.1")
            .header("Accept", "application/json, text/plain, */*")
            .build()
        return runCatching {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                resp.body?.string()
            }
        }.getOrNull()
    }
}
