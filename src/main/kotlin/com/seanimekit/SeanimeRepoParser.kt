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
 * and strictly filters out everything except `manga-provider` extensions
 * (skipping `onlinestream-provider`, `anime-torrent-provider`, `plugin`, etc.).
 */
object SeanimeRepoParser {

    const val MANGA_PROVIDER_TYPE = "manga-provider"

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    /**
     * Fetches a Seanime Marketplace JSON URL (or single `manifest.json` URL) and returns
     * **only** `manga-provider` extensions.
     */
    suspend fun fetchMangaExtensions(repoUrl: String): List<SeanimeRemoteExtension> =
        withContext(Dispatchers.IO) {
            val body = httpGet(repoUrl) ?: return@withContext emptyList()
            parseMarketplace(body)
        }

    /**
     * Parses a Seanime Marketplace JSON string (array or object wrapper) and returns
     * **only** `type == "manga-provider"` entries.
     */
    fun parseMarketplace(rawJson: String): List<SeanimeRemoteExtension> {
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

        return items.mapNotNull(::parseEntryIfManga)
    }

    private fun parseEntryIfManga(obj: JSONObject): SeanimeRemoteExtension? {
        val type = obj.optString("type", "").trim()
        if (!type.equals(MANGA_PROVIDER_TYPE, ignoreCase = true)) {
            return null
        }

        val id = obj.optString("id", "").trim()
        val name = obj.optString("name", "").trim()
        if (id.isBlank() || name.isBlank()) return null

        val scriptLang = obj.optString("language", "javascript").ifBlank { "javascript" }
        val payloadUri = obj.optString("payloadURI", "").takeIf { it.isNotBlank() }
        val payloadInline = obj.optString("payload", "").takeIf { it.isNotBlank() }
        if (payloadUri == null && payloadInline == null) return null

        return SeanimeRemoteExtension(
            id = id,
            name = name,
            version = obj.optString("version", "1.0.0").ifBlank { "1.0.0" },
            lang = obj.optString("lang", "all").ifBlank { "all" },
            type = type,
            scriptLanguage = scriptLang,
            manifestUri = obj.optString("manifestURI", ""),
            payloadUri = payloadUri,
            payloadInline = payloadInline,
            iconUrl = obj.optString("icon", "").takeIf { it.isNotBlank() },
            description = obj.optString("description", "").takeIf { it.isNotBlank() },
            author = obj.optString("author", "").takeIf { it.isNotBlank() },
            isNsfw = obj.optBoolean("isNSFW", obj.optBoolean("nsfw", false))
        )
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
