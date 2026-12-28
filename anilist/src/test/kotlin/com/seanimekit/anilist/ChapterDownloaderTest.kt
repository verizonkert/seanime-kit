package com.seanimekit.anilist

import com.seanimekit.SeanimeChapterDetails
import com.seanimekit.SeanimeChapterPage
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ChapterDownloaderTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun downloadPagesSavesOrderedImagesWithHeadersAndMarker() = runBlocking {
        val seenReferer = mutableListOf<String?>()
        val http = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                seenReferer.add(req.header("Referer"))
                val isPng = req.url.encodedPath.endsWith(".png")
                val mime = if (isPng) "image/png" else "image/jpeg"
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", mime)
                    .body(byteArrayOf(1, 2, 3, 4).toResponseBody(mime.toMediaType()))
                    .build()
            })
            .build()

        val downloader = ChapterDownloader(httpClient = http)
        val root = tempFolder.newFolder("downloads")
        val chapter = SeanimeChapterDetails(id = "ch-1", title = "Chapter 1", chapter = "1")
        val chapterDir = downloader.chapterDirectory(root, "One Piece", chapter)

        val pages = listOf(
            SeanimeChapterPage(url = "https://cdn.example/2.jpg", index = 1, headers = mapOf("Referer" to "https://site.example")),
            SeanimeChapterPage(url = "https://cdn.example/1.png", index = 0, headers = mapOf("Referer" to "https://site.example"))
        )

        val progressEvents = mutableListOf<ChapterDownloadProgress>()
        val result = downloader.downloadPages(
            chapter = chapter,
            pages = pages,
            chapterDir = chapterDir,
            onProgress = { progressEvents.add(it) }
        )

        assertTrue(result.isSuccess)
        assertNull(result.error)
        assertEquals(2, result.pageFiles.size)
        assertEquals("001.png", result.pageFiles[0].name)
        assertEquals("002.jpg", result.pageFiles[1].name)
        assertEquals(listOf("https://site.example", "https://site.example"), seenReferer)
        assertEquals(2, progressEvents.size)
        assertEquals(1, progressEvents[0].completedPages)
        assertEquals(2, progressEvents[1].completedPages)

        assertTrue(downloader.isChapterDownloaded("One Piece", chapter, root))
        assertEquals(2, downloader.getDownloadedPageFiles("One Piece", chapter, root).size)

        assertTrue(downloader.deleteDownloadedChapter("One Piece", chapter, root))
        assertFalse(downloader.isChapterDownloaded("One Piece", chapter, root))
    }

    @Test
    fun downloadPagesFailsGracefullyOnHttpError() = runBlocking {
        val http = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(403)
                    .message("Forbidden")
                    .body(ByteArray(0).toResponseBody("text/plain".toMediaType()))
                    .build()
            })
            .build()

        val downloader = ChapterDownloader(httpClient = http)
        val root = tempFolder.newFolder("downloads-err")
        val chapter = SeanimeChapterDetails(id = "ch-2", title = "Chapter 2", chapter = "2")
        val chapterDir = downloader.chapterDirectory(root, "One Piece", chapter)
        val pages = listOf(SeanimeChapterPage(url = "https://cdn.example/1.jpg", index = 0))

        val result = downloader.downloadPages(chapter, pages, chapterDir)
        assertFalse(result.isSuccess)
        assertTrue(result.error != null)
        assertFalse(downloader.isChapterDownloaded("One Piece", chapter, root))
    }
}
