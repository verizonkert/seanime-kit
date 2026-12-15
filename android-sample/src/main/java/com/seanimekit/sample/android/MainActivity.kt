package com.seanimekit.sample.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.compose.SubcomposeAsyncImage
import coil.request.ImageRequest
import com.seanimekit.SeanimeChapterDetails
import com.seanimekit.SeanimeChapterPage
import com.seanimekit.SeanimeKitManager
import com.seanimekit.SeanimeMangaDetails
import com.seanimekit.SeanimeRemoteExtension
import com.seanimekit.SeanimeRepoParser
import com.seanimekit.SeanimeSearchResult
import com.seanimekit.SeanimeSource
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import java.io.File

private const val MARKETPLACE_URL =
    "https://raw.githubusercontent.com/Bas1874/Seanime-Marketplace/refs/heads/main/Marketplace/Main.json"

private val BgDark = Color(0xFF0D0F14)
private val SurfaceDark = Color(0xFF161A23)
private val SurfaceElevated = Color(0xFF1E2432)
private val AccentViolet = Color(0xFF7C5CFF)
private val TextMuted = Color(0xFF9AA3B2)

private val AppColorScheme = darkColorScheme(
    primary = AccentViolet,
    onPrimary = Color.White,
    background = BgDark,
    surface = SurfaceDark,
    surfaceVariant = SurfaceElevated,
    onBackground = Color(0xFFF3F4F6),
    onSurface = Color(0xFFF3F4F6),
    onSurfaceVariant = TextMuted
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val manager = SeanimeKitManager(File(filesDir, "extensions/seanime"))
        val imageLoader = ImageLoader.Builder(this)
            .okHttpClient {
                OkHttpClient.Builder()
                    .addInterceptor { chain ->
                        val orig = chain.request()
                        val builder = orig.newBuilder()
                        if (orig.header("User-Agent") == null) {
                            builder.header(
                                "User-Agent",
                                "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"
                            )
                        }
                        if (orig.header("Referer") == null) {
                            val host = orig.url.host
                            val referer = if (host.endsWith("mangadex.org")) {
                                "https://mangadex.org/"
                            } else {
                                "${orig.url.scheme}://$host/"
                            }
                            builder.header("Referer", referer)
                        }
                        chain.proceed(builder.build())
                    }
                    .build()
            }
            .build()
        setContent {
            MaterialTheme(colorScheme = AppColorScheme) {
                SeanimeKitTestApp(manager, imageLoader)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun SeanimeKitTestApp(manager: SeanimeKitManager, imageLoader: ImageLoader) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()

    var repoUrl by remember { mutableStateOf(MARKETPLACE_URL) }
    var showRepoDialog by remember { mutableStateOf(false) }
    var repoInput by remember { mutableStateOf(MARKETPLACE_URL) }
    var showSourcePicker by remember { mutableStateOf(false) }
    var sourceFilter by remember { mutableStateOf("") }

    var extensions by remember { mutableStateOf<List<SeanimeRemoteExtension>>(emptyList()) }
    var selectedExt by remember { mutableStateOf<SeanimeRemoteExtension?>(null) }
    var activeSource by remember { mutableStateOf<SeanimeSource?>(null) }
    var query by remember { mutableStateOf("Solo Leveling") }
    var searchResults by remember { mutableStateOf<List<SeanimeSearchResult>>(emptyList()) }
    var hasSearched by remember { mutableStateOf(false) }

    var selectedManga by remember { mutableStateOf<SeanimeMangaDetails?>(null) }
    var chapters by remember { mutableStateOf<List<SeanimeChapterDetails>>(emptyList()) }
    var sortDescending by remember { mutableStateOf(true) }
    var expandDesc by remember { mutableStateOf(false) }
    var selectedChapter by remember { mutableStateOf<SeanimeChapterDetails?>(null) }
    var pages by remember { mutableStateOf<List<SeanimeChapterPage>>(emptyList()) }

    var loading by remember { mutableStateOf(false) }
    var errorTitle by remember { mutableStateOf<String?>(null) }
    var errorDetails by remember { mutableStateOf<String?>(null) }

    fun setError(title: String, throwable: Throwable) {
        errorTitle = title
        val msg = throwable.message?.trim().orEmpty().ifBlank { throwable::class.simpleName ?: "Unknown error" }
        errorDetails = msg
    }

    fun clearError() {
        errorTitle = null
        errorDetails = null
    }

    fun loadMarketplace(url: String) {
        val clean = url.trim()
        if (clean.isBlank()) return
        scope.launch {
            loading = true
            clearError()
            runCatching {
                SeanimeRepoParser.fetchMangaExtensions(clean)
            }.onSuccess { list ->
                repoUrl = clean
                extensions = list
                selectedExt = list.firstOrNull { it.id == "mangadex" } ?: list.firstOrNull()
                searchResults = emptyList()
                hasSearched = false
                if (list.isEmpty()) {
                    errorTitle = "No manga-provider extensions found"
                    errorDetails = "URL returned 0 entries with type=\"manga-provider\":\n$clean"
                }
            }.onFailure {
                setError("Marketplace Load Failed", it)
            }
            loading = false
        }
    }

    fun runSearch() {
        val ext = selectedExt ?: return
        keyboard?.hide()
        scope.launch {
            loading = true
            clearError()
            runCatching {
                val installed = manager.installFromRemote(ext)
                val src = manager.getOrLoadSource(installed)
                activeSource = src
                src.search(query)
            }.onSuccess {
                searchResults = it
                hasSearched = true
            }.onFailure {
                setError("${ext.name} search failed", it)
            }
            loading = false
        }
    }

    BackHandler(enabled = selectedChapter != null || selectedManga != null) {
        when {
            selectedChapter != null -> {
                selectedChapter = null
                pages = emptyList()
                clearError()
            }
            selectedManga != null -> {
                selectedManga = null
                chapters = emptyList()
                expandDesc = false
                clearError()
            }
        }
    }

    LaunchedEffect(Unit) {
        loadMarketplace(repoUrl)
    }

    if (showRepoDialog) {
        AlertDialog(
            onDismissRequest = { showRepoDialog = false },
            containerColor = SurfaceDark,
            title = { Text("Marketplace / Manifest JSON", fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Text(
                        "Paste any Seanime Marketplace JSON or single manifest.json URL (only manga-provider entries are loaded).",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextMuted
                    )
                    Spacer(Modifier.height(10.dp))
                    OutlinedTextField(
                        value = repoInput,
                        onValueChange = { repoInput = it },
                        label = { Text("JSON URL") },
                        singleLine = false,
                        maxLines = 4,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Spacer(Modifier.height(6.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { repoInput = "" }) { Text("Clear") }
                        TextButton(onClick = { repoInput = MARKETPLACE_URL }) { Text("Default") }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    showRepoDialog = false
                    loadMarketplace(repoInput)
                }) { Text("Load") }
            },
            dismissButton = {
                TextButton(onClick = { showRepoDialog = false }) { Text("Cancel") }
            }
        )
    }

    if (showSourcePicker) {
        ModalBottomSheet(
            onDismissRequest = { showSourcePicker = false },
            containerColor = SurfaceDark
        ) {
            Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(
                    "Select Manga Source (${extensions.size})",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = sourceFilter,
                    onValueChange = { sourceFilter = it },
                    placeholder = { Text("Filter sources by name or language...") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    trailingIcon = {
                        if (sourceFilter.isNotEmpty()) {
                            IconButton(onClick = { sourceFilter = "" }) {
                                Icon(Icons.Default.Close, contentDescription = "Clear")
                            }
                        }
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(10.dp))
                val filtered = remember(extensions, sourceFilter) {
                    val q = sourceFilter.trim().lowercase()
                    if (q.isEmpty()) extensions
                    else extensions.filter {
                        it.name.lowercase().contains(q) || it.lang.lowercase().contains(q) || it.id.lowercase().contains(q)
                    }
                }
                LazyColumn(
                    modifier = Modifier.height(420.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    items(filtered) { ext ->
                        val isSelected = selectedExt?.id == ext.id
                        Surface(
                            color = if (isSelected) AccentViolet.copy(alpha = 0.2f) else SurfaceElevated,
                            shape = RoundedCornerShape(12.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .border(
                                    width = if (isSelected) 1.dp else 0.dp,
                                    color = if (isSelected) AccentViolet else Color.Transparent,
                                    shape = RoundedCornerShape(12.dp)
                                )
                                .clickable {
                                    selectedExt = ext
                                    searchResults = emptyList()
                                    hasSearched = false
                                    clearError()
                                    showSourcePicker = false
                                }
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                SourceAvatar(ext, imageLoader)
                                Spacer(Modifier.width(12.dp))
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(ext.name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        "${ext.lang.uppercase()} • ${ext.scriptLanguage.uppercase()} • v${ext.version}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = TextMuted
                                    )
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    Scaffold(
        containerColor = BgDark,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = BgDark),
                navigationIcon = {
                    if (selectedChapter != null || selectedManga != null) {
                        IconButton(onClick = {
                            if (selectedChapter != null) {
                                selectedChapter = null
                                pages = emptyList()
                            } else {
                                selectedManga = null
                                chapters = emptyList()
                                expandDesc = false
                            }
                            clearError()
                        }) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    }
                },
                title = {
                    when {
                        selectedChapter != null -> Column {
                            Text(
                                selectedChapter!!.title.ifBlank { "Chapter ${selectedChapter!!.chapter}" },
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "${pages.size} pages",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextMuted
                            )
                        }
                        selectedManga != null -> Text(
                            selectedManga!!.title ?: "Manga Details",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        else -> Column {
                            Text("SeanimeKit", fontWeight = FontWeight.Bold, fontSize = 20.sp)
                            Text(
                                "${extensions.size} manga sources loaded",
                                style = MaterialTheme.typography.labelSmall,
                                color = TextMuted
                            )
                        }
                    }
                },
                actions = {
                    if (selectedChapter == null && selectedManga == null) {
                        TextButton(onClick = {
                            repoInput = repoUrl
                            showRepoDialog = true
                        }) { Text("Repo JSON", color = AccentViolet) }
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (loading) {
                LinearProgressIndicator(
                    color = AccentViolet,
                    modifier = Modifier.fillMaxWidth()
                )
            }

            if (errorTitle != null) {
                Box(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                    ErrorBanner(
                        title = errorTitle!!,
                        details = errorDetails.orEmpty(),
                        onCopy = {
                            clipboard.setText(AnnotatedString("${errorTitle}: ${errorDetails.orEmpty()}"))
                        },
                        onDismiss = { clearError() }
                    )
                }
            }

            when {
                selectedChapter != null -> {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(bottom = 24.dp)
                    ) {
                        items(pages) { page ->
                            SubcomposeAsyncImage(
                                model = ImageRequest.Builder(context)
                                    .data(page.url)
                                    .apply { page.headers.forEach { (k, v) -> addHeader(k, v) } }
                                    .build(),
                                imageLoader = imageLoader,
                                contentDescription = "Page ${page.index + 1}",
                                contentScale = ContentScale.FillWidth,
                                modifier = Modifier.fillMaxWidth(),
                                loading = {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(260.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        CircularProgressIndicator(color = AccentViolet)
                                    }
                                },
                                error = {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(120.dp)
                                            .background(SurfaceDark),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text("Failed to load page ${page.index + 1}", color = TextMuted)
                                    }
                                }
                            )
                        }
                    }
                }

                selectedManga != null -> {
                    val d = selectedManga!!
                    val displayedChapters = remember(chapters, sortDescending) {
                        if (sortDescending) chapters.reversed() else chapters
                    }
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(14.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        item {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .background(SurfaceDark)
                            ) {
                                if (!d.image.isNullOrBlank()) {
                                    AsyncImage(
                                        model = d.image,
                                        imageLoader = imageLoader,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier
                                            .matchParentSize()
                                            .alpha(0.18f)
                                    )
                                }
                                Row(
                                    modifier = Modifier.padding(14.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    if (!d.image.isNullOrBlank()) {
                                        AsyncImage(
                                            model = d.image,
                                            imageLoader = imageLoader,
                                            contentDescription = d.title,
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier
                                                .size(104.dp, 150.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                        )
                                        Spacer(Modifier.width(14.dp))
                                    }
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = d.title ?: "",
                                            style = MaterialTheme.typography.titleLarge,
                                            fontWeight = FontWeight.Bold,
                                            maxLines = 3,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Spacer(Modifier.height(6.dp))
                                        Text(
                                            text = d.author ?: "Unknown Author",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = TextMuted
                                        )
                                        if (!d.artist.isNullOrBlank() && d.artist != d.author) {
                                            Text(
                                                text = "Art: ${d.artist}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = TextMuted
                                            )
                                        }
                                        Spacer(Modifier.height(8.dp))
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp)
                                        ) {
                                            StatusBadge(d.parsedStatus().name)
                                            if (d.rating != null) {
                                                Surface(
                                                    color = Color(0xFF2B2214),
                                                    shape = RoundedCornerShape(8.dp)
                                                ) {
                                                    Row(
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                                        verticalAlignment = Alignment.CenterVertically
                                                    ) {
                                                        Icon(
                                                            Icons.Default.Star,
                                                            contentDescription = null,
                                                            tint = Color(0xFFFFC107),
                                                            modifier = Modifier.size(14.dp)
                                                        )
                                                        Spacer(Modifier.width(3.dp))
                                                        Text("${d.rating}", fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Color(0xFFFFD54F))
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        if (d.genres.isNotEmpty()) {
                            item {
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(d.genres) { genre ->
                                        Surface(
                                            color = SurfaceElevated,
                                            shape = RoundedCornerShape(20.dp)
                                        ) {
                                            Text(
                                                text = genre,
                                                style = MaterialTheme.typography.labelSmall,
                                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (!d.description.isNullOrBlank()) {
                            item {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(SurfaceDark)
                                        .clickable { expandDesc = !expandDesc }
                                        .padding(12.dp)
                                ) {
                                    Text(
                                        text = d.description!!,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TextMuted,
                                        maxLines = if (expandDesc) Int.MAX_VALUE else 3,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        text = if (expandDesc) "Show less" else "Read more",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = AccentViolet,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }

                        item {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Chapters (${chapters.size})",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold
                                )
                                TextButton(onClick = { sortDescending = !sortDescending }) {
                                    Text(if (sortDescending) "Newest first" else "Oldest first", color = AccentViolet)
                                }
                            }
                        }

                        items(displayedChapters) { ch ->
                            Surface(
                                color = SurfaceDark,
                                shape = RoundedCornerShape(12.dp),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val src = activeSource ?: return@clickable
                                        scope.launch {
                                            loading = true
                                            clearError()
                                            runCatching { src.getPages(ch.id) }
                                                .onSuccess {
                                                    selectedChapter = ch
                                                    pages = it
                                                }
                                                .onFailure { setError("Failed to load pages", it) }
                                            loading = false
                                        }
                                    }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 14.dp, vertical = 12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = ch.title.ifBlank { "Chapter ${ch.chapter}" },
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        if (!ch.scanlator.isNullOrBlank()) {
                                            Text(
                                                text = ch.scanlator!!,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = TextMuted,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                    if (!ch.language.isNullOrBlank()) {
                                        Spacer(Modifier.width(8.dp))
                                        Surface(
                                            color = AccentViolet.copy(alpha = 0.16f),
                                            shape = RoundedCornerShape(6.dp)
                                        ) {
                                            Text(
                                                text = ch.language!!.uppercase(),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = AccentViolet,
                                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                else -> {
                    Column(modifier = Modifier.padding(horizontal = 12.dp)) {
                        // Selected source selector bar + quick browse button
                        Surface(
                            color = SurfaceDark,
                            shape = RoundedCornerShape(14.dp),
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = extensions.isNotEmpty()) { showSourcePicker = true }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (selectedExt != null) {
                                    SourceAvatar(selectedExt!!, imageLoader)
                                    Spacer(Modifier.width(10.dp))
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            selectedExt!!.name,
                                            fontWeight = FontWeight.SemiBold,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            "${selectedExt!!.lang.uppercase()} • ${selectedExt!!.scriptLanguage.uppercase()}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = TextMuted
                                        )
                                    }
                                } else {
                                    Text("Select a source...", modifier = Modifier.weight(1f), color = TextMuted)
                                }
                                Icon(Icons.Default.KeyboardArrowDown, contentDescription = "Pick source", tint = TextMuted)
                            }
                        }

                        Spacer(Modifier.height(10.dp))

                        // Search bar
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = query,
                                onValueChange = { query = it },
                                placeholder = { Text("Search manga title...") },
                                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                                trailingIcon = {
                                    if (query.isNotEmpty()) {
                                        IconButton(onClick = { query = "" }) {
                                            Icon(Icons.Default.Close, contentDescription = "Clear")
                                        }
                                    }
                                },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                                keyboardActions = KeyboardActions(onSearch = { runSearch() }),
                                shape = RoundedCornerShape(14.dp),
                                colors = OutlinedTextFieldDefaults.colors(
                                    focusedContainerColor = SurfaceDark,
                                    unfocusedContainerColor = SurfaceDark,
                                    focusedBorderColor = AccentViolet,
                                    unfocusedBorderColor = SurfaceElevated
                                ),
                                modifier = Modifier.weight(1f)
                            )
                            Spacer(Modifier.width(8.dp))
                            Button(
                                enabled = !loading && selectedExt != null,
                                onClick = { runSearch() },
                                shape = RoundedCornerShape(14.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = AccentViolet),
                                modifier = Modifier.height(54.dp)
                            ) {
                                Text("Go", fontWeight = FontWeight.Bold)
                            }
                        }

                        Spacer(Modifier.height(12.dp))

                        if (hasSearched && searchResults.isEmpty() && !loading && errorTitle == null) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 32.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    "No results in ${activeSource?.manifest?.name ?: "source"}.",
                                    color = TextMuted
                                )
                            }
                        }

                        LazyVerticalGrid(
                            columns = GridCells.Fixed(2),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                            contentPadding = PaddingValues(bottom = 16.dp),
                            modifier = Modifier.fillMaxSize()
                        ) {
                            items(searchResults) { item ->
                                Card(
                                    shape = RoundedCornerShape(12.dp),
                                    colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            val src = activeSource ?: return@clickable
                                            scope.launch {
                                                loading = true
                                                clearError()
                                                runCatching {
                                                    val details = src.getMangaDetails(item.id, enrichWithAniList = true)
                                                    val chaps = src.getChapters(item.id)
                                                    details to chaps
                                                }.onSuccess { (details, chaps) ->
                                                    selectedManga = details
                                                    chapters = chaps
                                                }.onFailure {
                                                    setError("Failed to load details", it)
                                                }
                                                loading = false
                                            }
                                        }
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .aspectRatio(0.7f)
                                    ) {
                                        if (!item.image.isNullOrBlank()) {
                                            AsyncImage(
                                                model = ImageRequest.Builder(context)
                                                    .data(item.image)
                                                    .apply { item.imageHeaders.forEach { (k, v) -> addHeader(k, v) } }
                                                    .build(),
                                                imageLoader = imageLoader,
                                                contentDescription = item.title,
                                                contentScale = ContentScale.Crop,
                                                modifier = Modifier.fillMaxSize()
                                            )
                                        } else {
                                            Box(
                                                modifier = Modifier
                                                    .fillMaxSize()
                                                    .background(SurfaceElevated),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Text("No Cover", color = TextMuted, style = MaterialTheme.typography.labelSmall)
                                            }
                                        }

                                        Box(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .align(Alignment.BottomCenter)
                                                .background(
                                                    Brush.verticalGradient(
                                                        listOf(Color.Transparent, Color(0xE60D0F14))
                                                    )
                                                )
                                                .padding(10.dp)
                                        ) {
                                            Text(
                                                text = item.title,
                                                color = Color.White,
                                                fontWeight = FontWeight.SemiBold,
                                                fontSize = 13.sp,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SourceAvatar(ext: SeanimeRemoteExtension, imageLoader: ImageLoader) {
    if (!ext.iconUrl.isNullOrBlank()) {
        AsyncImage(
            model = ext.iconUrl,
            imageLoader = imageLoader,
            contentDescription = ext.name,
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(SurfaceElevated)
        )
    } else {
        Box(
            modifier = Modifier
                .size(36.dp)
                .clip(CircleShape)
                .background(AccentViolet.copy(alpha = 0.25f)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = ext.name.take(1).uppercase(),
                fontWeight = FontWeight.Bold,
                color = AccentViolet
            )
        }
    }
}

@Composable
private fun StatusBadge(status: String) {
    val bg = when (status) {
        "ONGOING" -> Color(0xFF163326)
        "COMPLETED" -> Color(0xFF1B2B4B)
        else -> SurfaceElevated
    }
    val fg = when (status) {
        "ONGOING" -> Color(0xFF4ADE80)
        "COMPLETED" -> Color(0xFF60A5FA)
        else -> TextMuted
    }
    Surface(color = bg, shape = RoundedCornerShape(8.dp)) {
        Text(
            text = status,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = fg,
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
        )
    }
}

@Composable
private fun ErrorBanner(
    title: String,
    details: String,
    onCopy: () -> Unit,
    onDismiss: () -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = Color(0xFF2D161A)),
        shape = RoundedCornerShape(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .border(1.dp, Color(0xFF7F2A33), RoundedCornerShape(12.dp))
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFFFF8A93),
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = onCopy) { Text("Copy", color = Color(0xFFFFB4AB)) }
                TextButton(onClick = onDismiss) { Text("Dismiss", color = Color(0xFFFFB4AB)) }
            }
            if (details.isNotBlank()) {
                Surface(
                    color = Color(0xFF1A0D10),
                    shape = RoundedCornerShape(8.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = details,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                        color = Color(0xFFFFDAD6),
                        modifier = Modifier.padding(8.dp),
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
