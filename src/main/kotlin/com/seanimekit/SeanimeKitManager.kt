package com.seanimekit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages installation, discovery, and caching of Seanime-compatible JS manga providers
 * under a caller-supplied [extensionsRoot] directory.
 */
class SeanimeKitManager(
    private val extensionsRoot: File
) {
    private val manifestFile = "manifest.json"
    private val scriptFile = "provider.js"

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val sourceCache = ConcurrentHashMap<String, SeanimeSource>()

    init {
        if (!extensionsRoot.exists()) {
            extensionsRoot.mkdirs()
        }
    }

    /**
     * Installs (or updates) a Seanime extension from a [SeanimeManifest] and `provider.js` [scriptContent].
     */
    suspend fun installExtension(
        manifest: SeanimeManifest,
        scriptContent: String
    ): InstalledSeanimeExtension = withContext(Dispatchers.IO) {
        val safeId = manifest.id.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val extDir = File(extensionsRoot, safeId).apply { mkdirs() }

        File(extDir, manifestFile).writeText(json.encodeToString(manifest), Charsets.UTF_8)
        File(extDir, scriptFile).writeText(scriptContent, Charsets.UTF_8)

        sourceCache.remove(manifest.id)
        InstalledSeanimeExtension(
            manifest = manifest,
            scriptContent = scriptContent,
            directoryPath = extDir.absolutePath
        )
    }

    /**
     * Downloads and installs a Seanime `manga-provider` from a [SeanimeRemoteExtension]
     * parsed by [SeanimeRepoParser]. Rejects non-manga extensions.
     */
    suspend fun installFromRemote(
        remote: SeanimeRemoteExtension
    ): InstalledSeanimeExtension = withContext(Dispatchers.IO) {
        require(remote.type.equals(SeanimeRepoParser.MANGA_PROVIDER_TYPE, ignoreCase = true)) {
            "Only manga-provider extensions are supported (got '${remote.type}')"
        }
        val script = remote.payloadInline
            ?: remote.payloadUri?.let { SeanimeRepoParser.httpGet(it) }
            ?: error("Missing payloadURI and inline payload for '${remote.id}'")

        installExtension(remote.toManifest(), script)
    }

    /**
     * Fetches a remote `manifest.json` URL, verifies it is a `manga-provider`, downloads its
     * `payloadURI`, and installs it locally.
     */
    suspend fun installFromManifestUrl(manifestUrl: String): InstalledSeanimeExtension =
        withContext(Dispatchers.IO) {
            val raw = SeanimeRepoParser.httpGet(manifestUrl)
                ?: error("Failed to download manifest from $manifestUrl")
            val remote = SeanimeRepoParser.parseMarketplace(raw).firstOrNull()
                ?: error("No manga-provider found at $manifestUrl (non-manga extensions are ignored)")
            installFromRemote(remote)
        }

    fun uninstallExtension(id: String): Boolean {
        sourceCache.remove(id)
        val safeId = id.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val extDir = File(extensionsRoot, safeId)
        return if (extDir.exists()) extDir.deleteRecursively() else false
    }

    fun listInstalled(): List<InstalledSeanimeExtension> {
        val dirs = extensionsRoot.listFiles()?.filter { it.isDirectory } ?: return emptyList()
        return dirs.mapNotNull { dir ->
            val mFile = File(dir, manifestFile)
            val sFile = File(dir, scriptFile)
            if (!mFile.exists() || !sFile.exists()) return@mapNotNull null

            runCatching {
                val manifest = json.decodeFromString<SeanimeManifest>(mFile.readText(Charsets.UTF_8))
                val script = sFile.readText(Charsets.UTF_8)
                InstalledSeanimeExtension(
                    manifest = manifest,
                    scriptContent = script,
                    directoryPath = dir.absolutePath
                )
            }.getOrNull()
        }
    }

    fun getOrLoadSource(installed: InstalledSeanimeExtension): SeanimeSource {
        return sourceCache.getOrPut(installed.manifest.id) {
            val isTs = installed.manifest.scriptLanguage.equals("typescript", ignoreCase = true)
            val runtime = SeanimeJsRuntime(installed.scriptContent, isTypeScript = isTs)
            SeanimeSource(installed.manifest, runtime)
        }
    }
}
