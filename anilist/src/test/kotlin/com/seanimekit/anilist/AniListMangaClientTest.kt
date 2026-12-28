package com.seanimekit.anilist

import com.seanimekit.SeanimeSearchResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AniListMangaClientTest {

    private fun mockClient(handler: (okhttp3.Request) -> Response): AniListMangaClient {
        val http = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain -> handler(chain.request()) })
            .build()
        return AniListMangaClient(httpClient = http)
    }

    @Test
    fun parseMediaStripsHtmlAndHandlesNulls() {
        val client = AniListMangaClient()
        val json = JSONObject(
            """
            {
              "id": 105398,
              "title": { "romaji": "Ore dake Level Up na Ken", "english": "Solo Leveling" },
              "description": "<p>Ten years ago, <b>the Gate</b> appeared.</p>",
              "status": "FINISHED",
              "coverImage": { "large": "https://img.example/cover.jpg" },
              "bannerImage": null,
              "genres": ["Action", "Adventure"],
              "averageScore": 86,
              "chapters": 200,
              "volumes": 14,
              "format": "MANGA",
              "siteUrl": "https://anilist.co/manga/105398",
              "startDate": { "year": 2018, "month": 3, "day": 4 },
              "countryOfOrigin": "KR",
              "rankings": [
                { "rank": 4, "type": "RATED", "context": "highest rated all time", "year": null, "allTime": true },
                { "rank": 1, "type": "RATED", "context": "highest rated", "year": 2018, "allTime": false }
              ],
              "staff": {
                "edges": [
                  { "role": "Story", "node": { "name": { "full": "Chugong" } } },
                  { "role": "Art", "node": { "name": { "full": "DUBU" } } }
                ]
              }
            }
            """.trimIndent()
        )
        val media = client.parseMedia(json)
        assertNotNull(media)
        assertEquals(105398, media!!.id)
        assertEquals("Solo Leveling", media.title)
        assertEquals("Ore dake Level Up na Ken", media.romajiTitle)
        assertEquals("Ten years ago, the Gate appeared.", media.description)
        assertNull(media.bannerImage)
        assertEquals(listOf("Action", "Adventure"), media.genres)
        assertEquals(86, media.averageScore)
        assertEquals(200, media.chapters)
        assertEquals(14, media.volumes)
        assertEquals("MANGA", media.format)
        assertEquals("https://anilist.co/manga/105398", media.siteUrl)
        assertEquals(2018, media.year)
        assertEquals(3, media.startMonth)
        assertEquals("Mar 2018", media.startDateLabel)
        assertEquals("KR", media.countryOfOrigin)
        assertEquals(2, media.rankings.size)
        assertEquals("#4 Highest Rated", media.rankings[0].toDisplayLabel())
        assertEquals("#1 2018", media.rankings[1].toDisplayLabel())
        assertEquals("Chugong", media.author)
        assertEquals("DUBU", media.artist)

        val details = media.toSeanimeMangaDetails()
        assertEquals("anilist:105398", details.id)
        assertEquals("Chugong", details.author)
        assertEquals("DUBU", details.artist)
        assertEquals(8.6f, details.rating)
    }

    @Test
    fun parseExtrasExtractsCharactersRelationsAndRecommendations() {
        val client = AniListMangaClient()
        val json = JSONObject(
            """
            {
              "characters": {
                "edges": [
                  {
                    "role": "MAIN",
                    "node": {
                      "name": { "full": "Yoichi Isagi" },
                      "age": "17",
                      "image": { "medium": "https://img.example/isagi.jpg" }
                    }
                  }
                ]
              },
              "relations": {
                "edges": [
                  {
                    "relationType": "ADAPTATION",
                    "node": {
                      "id": 137822,
                      "type": "ANIME",
                      "title": { "romaji": "Blue Lock", "english": "Blue Lock" },
                      "season": "FALL",
                      "seasonYear": 2022,
                      "coverImage": { "large": "https://img.example/bl.jpg" },
                      "genres": ["Sports"]
                    }
                  },
                  {
                    "relationType": "SIDE_STORY",
                    "node": {
                      "id": 150000,
                      "type": "MANGA",
                      "title": { "romaji": "Blue Lock: Episode Nagi", "english": null },
                      "season": null,
                      "seasonYear": null,
                      "startDate": { "year": 2022 },
                      "coverImage": { "large": "https://img.example/nagi.jpg" },
                      "genres": ["Sports"]
                    }
                  }
                ]
              },
              "recommendations": {
                "nodes": [
                  {
                    "mediaRecommendation": {
                      "id": 999,
                      "title": { "romaji": "Ao Ashi", "english": "Ao Ashi" },
                      "genres": ["Sports"]
                    }
                  }
                ]
              }
            }
            """.trimIndent()
        )

        val extras = client.parseExtras(json)
        assertEquals(1, extras.characters.size)
        assertEquals("Yoichi Isagi", extras.characters.first().name)
        assertEquals("17", extras.characters.first().age)

        assertEquals(2, extras.relations.size)
        assertEquals("Adaptation", extras.relations[0].relationType)
        assertEquals("Fall 2022", extras.relations[0].seasonLabel)
        assertFalse(extras.relations[0].isManga)

        assertEquals("Side Story", extras.relations[1].relationType)
        assertEquals("2022", extras.relations[1].seasonLabel)
        assertTrue(extras.relations[1].isManga)

        assertEquals(1, extras.recommendations.size)
        assertEquals("Ao Ashi", extras.recommendations.first().title)
    }

    @Test
    fun pickBestMatchPrefersNormalizedTitleOrSynonym() {
        val client = AniListMangaClient()
        val media = AniListMedia(
            id = 1,
            title = "Solo Leveling",
            romajiTitle = "Ore dake Level Up na Ken",
            englishTitle = "Solo Leveling"
        )
        val candidates = listOf(
            SeanimeSearchResult(id = "a", title = "Solo Leveling: Ragnarok"),
            SeanimeSearchResult(id = "b", title = "Only I Level Up", synonyms = listOf("Solo Leveling"))
        )
        val best = client.pickBestMatch(media, candidates)
        assertEquals("b", best?.id)
    }

    @Test
    fun fetchTrendingParsesMockedGraphQlResponse() = runBlocking {
        val client = mockClient { req ->
            val json = """
                {
                  "data": {
                    "Page": {
                      "media": [
                        {
                          "id": 42,
                          "title": { "romaji": "Test Manga", "english": "Test Manga" },
                          "genres": ["Action"]
                        }
                      ]
                    }
                  }
                }
            """.trimIndent()
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(json.toResponseBody("application/json".toMediaType()))
                .build()
        }

        val list = client.fetchTrending(countryOfOrigin = "JP", genre = "Action")
        assertEquals(1, list.size)
        assertEquals("Test Manga", list.first().title)
    }

    @Test
    fun fetchTrendingPropagatesCancellation() = runBlocking {
        val client = mockClient { req ->
            Thread.sleep(5000)
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body("{}".toResponseBody("application/json".toMediaType()))
                .build()
        }
        val job = async {
            client.fetchTrending(countryOfOrigin = "JP")
        }
        delay(50)
        job.cancel()
        var cancelled = false
        try {
            job.await()
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }
}
