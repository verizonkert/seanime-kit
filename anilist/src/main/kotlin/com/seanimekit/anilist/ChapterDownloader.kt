package com.seanimekit.anilist

import com.seanimekit.SeanimeChapterDetails
import com.seanimekit.SeanimeChapterPage
import com.seanimekit.SeanimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Progress snapshot for a single chapter download.
 */
data class ChapterDownloadProgress(
    val chapter: SeanimeChapterDetails,
    val completedPages: Int,
    val totalPages: Int
)

/**
 * Result of downloading a single chapter.
 */
data class ChapterDownloadResult(
    val chapter: SeanimeChapterDetails,
    val directory: File,
    val pageFiles: List<File>,
    val skippedExisting: Boolean = false,
    val error: Throwable? = null
) {
    val isSuccess: Boolean get() = error == null && pageFiles.isNotEmpty()
}

/**
 * Progress snapshot for a bulk (multi-chapter) download.
 */
data class BulkDownloadProgress(
    val completedChapters: Int,
    val totalChapters: Int,
    val currentChapter: SeanimeChapterDetails,
    val currentChapterPagesDone: Int,
    val currentChapterPagesTotal: Int
)

/**
 * Summary result of a bulk chapter download.
 */
data class BulkDownloadResult(
    val results: List<ChapterDownloadResult>
) {
    val succeededCount: Int get() = results.count { it.isSuccess }
    val failedCount: Int get() = results.count { !it.isSuccess }
}

/**
 * Headless chapter downloader for [SeanimeSource] supporting single-chapter
 * and concurrent bulk-chapter downloads, forwarding required image headers.
 */
class ChapterDownloader(
    private val httpClient: OkHttpClient = defaultHttpClient
) {
    /**
     * Downloads a single [chapter] of [mangaTitle] into [destinationDir].
     *
     * Pages are saved as zero-padded image files (`001.jpg`, `002.png`, etc.) inside
     * `<destinationDir>/<mangaTitle>/<chapterDir>/` with a `chapter.json` marker.
     */
    suspend fun downloadChapter(
        source: SeanimeSource,
        mangaTitle: String,
        chapter: SeanimeChapterDetails,
        destinationDir: File,
        overwrite: Boolean = false,
        onProgress: ((ChapterDownloadProgress) -> Unit)? = null
    ): ChapterDownloadResult = withContext(Dispatchers.IO) {
        val chapterDir = chapterDirectory(destinationDir, mangaTitle, chapter)
        if (!overwrite && isChapterDownloaded(mangaTitle, chapter, destinationDir)) {
            val existing = getDownloadedPageFiles(mangaTitle, chapter, destinationDir)
            onProgress?.invoke(ChapterDownloadProgress(chapter, existing.size, existing.size))
            return@withContext ChapterDownloadResult(
                chapter = chapter,
                directory = chapterDir,
                pageFiles = existing,
                skippedExisting = true
            )
        }

        val pages = try {
            source.getPages(chapter.id)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            return@withContext ChapterDownloadResult(
                chapter = chapter,
                directory = chapterDir,
                pageFiles = emptyList(),
                error = t
            )
        }

        downloadPages(
            chapter = chapter,
            pages = pages,
            chapterDir = chapterDir,
            overwrite = overwrite,
            onProgress = onProgress
        )
    }

    /**
     * Downloads multiple [chapters] in bulk with bounded [concurrency] (clamped to `1..4`).
     */
    suspend fun downloadChapters(
        source: SeanimeSource,
        mangaTitle: String,
        chapters: List<SeanimeChapterDetails>,
        destinationDir: File,
        concurrency: Int = 2,
        overwrite: Boolean = false,
        onProgress: ((BulkDownloadProgress) -> Unit)? = null
    ): BulkDownloadResult = coroutineScope {
        if (chapters.isEmpty()) return@coroutineScope BulkDownloadResult(emptyList())

        val semaphore = Semaphore(concurrency.coerceIn(1, 4))
        val completedCount = AtomicInteger(0)
        val total = chapters.size

        val deferred = chapters.map { chapter ->
            async {
                semaphore.withPermit {
                    val result = downloadChapter(
                        source = source,
                        mangaTitle = mangaTitle,
                        chapter = chapter,
                        destinationDir = destinationDir,
                        overwrite = overwrite
                    ) { chProg ->
                        onProgress?.invoke(
                            BulkDownloadProgress(
                                completedChapters = completedCount.get(),
                                totalChapters = total,
                                currentChapter = chapter,
                                currentChapterPagesDone = chProg.completedPages,
                                currentChapterPagesTotal = chProg.totalPages
                            )
                        )
                    }
                    val done = completedCount.incrementAndGet()
                    onProgress?.invoke(
                        BulkDownloadProgress(
                            completedChapters = done,
                            totalChapters = total,
                            currentChapter = chapter,
                            currentChapterPagesDone = result.pageFiles.size,
                            currentChapterPagesTotal = result.pageFiles.size
                        )
                    )
                    result
                }
            }
        }
        BulkDownloadResult(deferred.awaitAll())
    }

    internal suspend fun downloadPages(
        chapter: SeanimeChapterDetails,
        pages: List<SeanimeChapterPage>,
        chapterDir: File,
        overwrite: Boolean = false,
        onProgress: ((ChapterDownloadProgress) -> Unit)? = null
    ): ChapterDownloadResult = withContext(Dispatchers.IO) {
        if (pages.isEmpty()) {
            return@withContext ChapterDownloadResult(
                chapter = chapter,
                directory = chapterDir,
                pageFiles = emptyList(),
                error = IllegalStateException("No pages returned for chapter '${chapter.id}'")
            )
        }

        if (overwrite && chapterDir.exists()) {
            chapterDir.deleteRecursively()
        }
        chapterDir.mkdirs()

        val savedFiles = mutableListOf<File>()
        val total = pages.size
        val ordered = pages.sortedBy { it.index }

        for ((idx, page) in ordered.withIndex()) {
            val file = try {
                downloadSinglePage(page, idx + 1, chapterDir)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                return@withContext ChapterDownloadResult(
                    chapter = chapter,
                    directory = chapterDir,
                    pageFiles = savedFiles,
                    error = t
                )
            }
            savedFiles.add(file)
            onProgress?.invoke(ChapterDownloadProgress(chapter, idx + 1, total))
        }

        val marker = JSONObject()
            .put("id", chapter.id)
            .put("title", chapter.title.orEmpty())
            .put("chapter", chapter.chapter.orEmpty())
            .put("pageCount", savedFiles.size)
        val markerTmp = File(chapterDir, "chapter.json.tmp")
        val markerFile = File(chapterDir, "chapter.json")
        markerTmp.writeText(marker.toString())
        if (markerFile.exists()) markerFile.delete()
        markerTmp.renameTo(markerFile)

        ChapterDownloadResult(
            chapter = chapter,
            directory = chapterDir,
            pageFiles = savedFiles
        )
    }

    /**
     * Returns `true` if [chapter] has a completed `chapter.json` marker and all expected page files.
     */
    fun isChapterDownloaded(
        mangaTitle: String,
        chapter: SeanimeChapterDetails,
        destinationDir: File
    ): Boolean {
        val dir = chapterDirectory(destinationDir, mangaTitle, chapter)
        val marker = File(dir, "chapter.json")
        if (!marker.isFile) return false
        val expectedCount = runCatching {
            JSONObject(marker.readText()).optInt("pageCount", -1)
        }.getOrDefault(-1)
        if (expectedCount <= 0) return false
        return getDownloadedPageFiles(mangaTitle, chapter, destinationDir).size == expectedCount
    }

    /**
     * Returns sorted downloaded image files for [chapter], or an empty list if none exist.
     */
    fun getDownloadedPageFiles(
        mangaTitle: String,
        chapter: SeanimeChapterDetails,
        destinationDir: File
    ): List<File> {
        val dir = chapterDirectory(destinationDir, mangaTitle, chapter)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter { it.isFile && it.name != "chapter.json" && !it.name.endsWith(".tmp") }
            ?.sortedBy { it.name }
            ?: emptyList()
    }

    /**
     * Deletes a downloaded [chapter] directory from [destinationDir].
     */
    fun deleteDownloadedChapter(
        mangaTitle: String,
        chapter: SeanimeChapterDetails,
        destinationDir: File
    ): Boolean {
        val dir = chapterDirectory(destinationDir, mangaTitle, chapter)
        return !dir.exists() || dir.deleteRecursively()
    }

    fun chapterDirectory(
        destinationDir: File,
        mangaTitle: String,
        chapter: SeanimeChapterDetails
    ): File {
        val mangaFolder = sanitizeSegment(mangaTitle.ifBlank { "manga" })
        val chapterLabel = chapter.chapter?.takeIf { it.isNotBlank() }?.let { "ch_$it" }
            ?: chapter.title?.takeIf { it.isNotBlank() }
            ?: chapter.id
        val chapterFolder = sanitizeSegment(chapterLabel)
        return File(File(destinationDir, mangaFolder), chapterFolder)
    }

    private suspend fun downloadSinglePage(
        page: SeanimeChapterPage,
        oneBasedIndex: Int,
        chapterDir: File
    ): File {
        val reqBuilder = Request.Builder().url(page.url)
        page.headers.forEach { (k, v) -> reqBuilder.header(k, v) }
        val request = reqBuilder.build()

        return awaitBytes(httpClient.newCall(request)) { contentType, bytes ->
            val ext = inferExtension(page.url, contentType)
            val fileName = "%03d.%s".format(oneBasedIndex, ext)
            val tmpFile = File(chapterDir, "$fileName.tmp")
            val targetFile = File(chapterDir, fileName)
            tmpFile.writeBytes(bytes)
            if (targetFile.exists()) targetFile.delete()
            if (!tmpFile.renameTo(targetFile)) {
                tmpFile.copyTo(targetFile, overwrite = true)
                tmpFile.delete()
            }
            targetFile
        }
    }

    private suspend fun <T> awaitBytes(
        call: Call,
        transform: (contentType: String?, bytes: ByteArray) -> T
    ): T = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                response.use { resp ->
                    if (!resp.isSuccessful) {
                        if (cont.isActive) {
                            cont.resumeWithException(IOException("HTTP ${resp.code} downloading ${call.request().url}"))
                        }
                        return
                    }
                    val bytes = resp.body?.bytes()
                    if (bytes == null) {
                        if (cont.isActive) cont.resumeWithException(IOException("Empty response body"))
                        return
                    }
                    val result = transform(resp.header("Content-Type"), bytes)
                    if (cont.isActive) cont.resume(result)
                }
            }
        })
    }

    private fun inferExtension(url: String, contentType: String?): String {
        val ct = contentType?.lowercase().orEmpty()
        return when {
            ct.contains("png") -> "png"
            ct.contains("webp") -> "webp"
            ct.contains("gif") -> "gif"
            ct.contains("avif") -> "avif"
            ct.contains("jpeg") || ct.contains("jpg") -> "jpg"
            else -> {
                val path = url.substringBefore('?').substringBefore('#')
                val ext = path.substringAfterLast('.', "").lowercase()
                if (ext in setOf("jpg", "jpeg", "png", "webp", "gif", "avif")) ext else "jpg"
            }
        }
    }

    private fun sanitizeSegment(raw: String): String {
        return raw.trim()
            .replace(Regex("[\\\\/:*?\"<>|]+"), "_")
            .replace(Regex("\\s+"), "_")
            .take(80)
            .ifBlank { "item" }
    }

    companion object {
        private val defaultHttpClient by lazy { OkHttpClient() }
    }
}
