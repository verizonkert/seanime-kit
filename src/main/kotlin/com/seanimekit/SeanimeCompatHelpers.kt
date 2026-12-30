package com.seanimekit

import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.Base64

/**
 * Pure-JVM helpers backing Seanime Goja globals `$torrentUtils` and `$goFeed`.
 */
internal object SeanimeCompatHelpers {

    /**
     * Parses a base64-encoded `.torrent` (bencoded) payload and builds a `magnet:?xt=urn:btih:...` URI.
     */
    fun getMagnetLinkFromTorrentData(b64: String): String {
        val clean = b64.replace(Regex("\\s+"), "")
        val bytes = Base64.getDecoder().decode(clean)
        val parsed = BencodeParser(bytes).parseValue() as? Map<*, *>
            ?: throw IllegalArgumentException("Invalid torrent data: root is not a bencode dictionary")

        val infoRange = parsed["__info_range__"] as? IntRange
            ?: throw IllegalArgumentException("Invalid torrent data: missing 'info' dictionary")
        val infoBytes = bytes.copyOfRange(infoRange.first, infoRange.last + 1)
        val infoHash = MessageDigest.getInstance("SHA-1").digest(infoBytes)
            .joinToString("") { "%02x".format(it) }

        val sb = StringBuilder("magnet:?xt=urn:btih:$infoHash")
        val infoMap = parsed["info"] as? Map<*, *>
        val nameBytes = infoMap?.get("name") as? ByteArray
        if (nameBytes != null && nameBytes.isNotEmpty()) {
            val dn = String(nameBytes, Charsets.UTF_8)
            sb.append("&dn=").append(urlEncode(dn))
        }

        val trackers = linkedSetOf<String>()
        (parsed["announce"] as? ByteArray)?.let {
            val tr = String(it, Charsets.UTF_8).trim()
            if (tr.isNotEmpty()) trackers.add(tr)
        }
        (parsed["announce-list"] as? List<*>)?.forEach { tier ->
            (tier as? List<*>)?.forEach { entry ->
                (entry as? ByteArray)?.let {
                    val tr = String(it, Charsets.UTF_8).trim()
                    if (tr.isNotEmpty()) trackers.add(tr)
                }
            }
        }
        for (tr in trackers) {
            sb.append("&tr=").append(urlEncode(tr))
        }
        return sb.toString()
    }

    /**
     * Parses an RSS 2.0 or Atom XML string into a JSON object matching `gofeed.Feed`.
     */
    fun parseFeedToJson(xml: String): String {
        val doc = Jsoup.parse(xml, "", Parser.xmlParser())
        val rssChannel = doc.selectFirst("rss > channel, channel")
        val atomFeed = if (rssChannel == null) doc.selectFirst("feed") else null

        val root = JSONObject()
        val itemsArr = JSONArray()

        if (rssChannel != null) {
            root.put("title", rssChannel.selectFirst("> title")?.text().orEmpty())
            root.put("description", rssChannel.selectFirst("> description")?.text().orEmpty())
            root.put("link", rssChannel.selectFirst("> link")?.text().orEmpty())
            root.put("updated", rssChannel.selectFirst("> lastBuildDate, > pubDate")?.text().orEmpty())
            root.put("feedType", "rss")

            for (item in rssChannel.select("> item")) {
                val itemObj = JSONObject()
                itemObj.put("title", item.selectFirst("> title")?.text().orEmpty())
                val desc = item.selectFirst("> description")?.text().orEmpty()
                val content = item.selectFirst("> content|encoded, > encoded")?.text().orEmpty()
                itemObj.put("description", desc)
                itemObj.put("content", content.ifBlank { desc })
                itemObj.put("link", item.selectFirst("> link")?.text().orEmpty())
                itemObj.put("guid", item.selectFirst("> guid")?.text().orEmpty())
                val pub = item.selectFirst("> pubDate")?.text().orEmpty()
                itemObj.put("published", pub)
                itemObj.put("updated", pub)

                val encArr = JSONArray()
                for (enc in item.select("> enclosure")) {
                    encArr.put(
                        JSONObject()
                            .put("url", enc.attr("url"))
                            .put("length", enc.attr("length"))
                            .put("type", enc.attr("type"))
                    )
                }
                itemObj.put("enclosures", encArr)

                val catArr = JSONArray()
                for (cat in item.select("> category")) {
                    val c = cat.text().trim()
                    if (c.isNotEmpty()) catArr.put(c)
                }
                itemObj.put("categories", catArr)
                itemsArr.put(itemObj)
            }
        } else if (atomFeed != null) {
            root.put("title", atomFeed.selectFirst("> title")?.text().orEmpty())
            root.put("description", atomFeed.selectFirst("> subtitle")?.text().orEmpty())
            val feedLink = atomFeed.selectFirst("> link[rel=alternate]")?.attr("href")
                ?: atomFeed.selectFirst("> link")?.attr("href").orEmpty()
            root.put("link", feedLink)
            root.put("updated", atomFeed.selectFirst("> updated")?.text().orEmpty())
            root.put("feedType", "atom")

            for (entry in atomFeed.select("> entry")) {
                val itemObj = JSONObject()
                itemObj.put("title", entry.selectFirst("> title")?.text().orEmpty())
                val summary = entry.selectFirst("> summary")?.text().orEmpty()
                val content = entry.selectFirst("> content")?.text().orEmpty()
                itemObj.put("description", summary)
                itemObj.put("content", content.ifBlank { summary })
                val entryLink = entry.selectFirst("> link[rel=alternate]")?.attr("href")
                    ?: entry.selectFirst("> link:not([rel=enclosure])")?.attr("href").orEmpty()
                itemObj.put("link", entryLink)
                itemObj.put("guid", entry.selectFirst("> id")?.text().orEmpty())
                itemObj.put("published", entry.selectFirst("> published")?.text().orEmpty())
                itemObj.put("updated", entry.selectFirst("> updated")?.text().orEmpty())

                val encArr = JSONArray()
                for (enc in entry.select("> link[rel=enclosure]")) {
                    encArr.put(
                        JSONObject()
                            .put("url", enc.attr("href"))
                            .put("length", enc.attr("length"))
                            .put("type", enc.attr("type"))
                    )
                }
                itemObj.put("enclosures", encArr)

                val catArr = JSONArray()
                for (cat in entry.select("> category")) {
                    val c = cat.attr("term").ifBlank { cat.text() }.trim()
                    if (c.isNotEmpty()) catArr.put(c)
                }
                itemObj.put("categories", catArr)
                itemsArr.put(itemObj)
            }
        }

        root.put("items", itemsArr)
        return root.toString()
    }

    private fun urlEncode(value: String): String =
        URLEncoder.encode(value, "UTF-8").replace("+", "%20")

    private class BencodeParser(private val data: ByteArray) {
        private var pos = 0

        fun parseValue(captureInfoRange: Boolean = true): Any {
            if (pos >= data.size) throw IllegalArgumentException("Unexpected end of bencode")
            return when (val b = data[pos].toInt().toChar()) {
                'i' -> parseInt()
                'l' -> parseList()
                'd' -> parseDict(captureInfoRange)
                in '0'..'9' -> parseBytes()
                else -> throw IllegalArgumentException("Invalid bencode token '$b' at $pos")
            }
        }

        private fun parseInt(): Long {
            pos++ // 'i'
            val end = indexOf('e'.code.toByte(), pos)
            val num = String(data, pos, end - pos, Charsets.US_ASCII).toLong()
            pos = end + 1
            return num
        }

        private fun parseBytes(): ByteArray {
            val colon = indexOf(':'.code.toByte(), pos)
            val len = String(data, pos, colon - pos, Charsets.US_ASCII).toInt()
            val start = colon + 1
            val end = start + len
            if (end > data.size) throw IllegalArgumentException("Bencode string out of bounds")
            pos = end
            return data.copyOfRange(start, end)
        }

        private fun parseList(): List<Any> {
            pos++ // 'l'
            val out = mutableListOf<Any>()
            while (pos < data.size && data[pos] != 'e'.code.toByte()) {
                out.add(parseValue(captureInfoRange = false))
            }
            if (pos >= data.size) throw IllegalArgumentException("Unterminated bencode list")
            pos++
            return out
        }

        private fun parseDict(captureInfoRange: Boolean): Map<String, Any> {
            pos++ // 'd'
            val map = linkedMapOf<String, Any>()
            while (pos < data.size && data[pos] != 'e'.code.toByte()) {
                val key = String(parseBytes(), Charsets.UTF_8)
                val valStart = pos
                val value = parseValue(captureInfoRange = false)
                val valEnd = pos - 1
                map[key] = value
                if (captureInfoRange && key == "info") {
                    map["__info_range__"] = valStart..valEnd
                }
            }
            if (pos >= data.size) throw IllegalArgumentException("Unterminated bencode dict")
            pos++
            return map
        }

        private fun indexOf(target: Byte, from: Int): Int {
            for (i in from until data.size) {
                if (data[i] == target) return i
            }
            throw IllegalArgumentException("Expected '${target.toInt().toChar()}' in bencode")
        }
    }
}
