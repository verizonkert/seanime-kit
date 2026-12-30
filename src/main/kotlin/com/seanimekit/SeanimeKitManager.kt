package com.seanimekit

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import org.json.JSONArray
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages installation, discovery, updates, and caching of Seanime-compatible JS manga providers
 * under a caller-supplied [extensionsRoot] directory.
 *
 * @param urlFilter Optional URL policy applied to outgoing `fetch()` requests (and redirects)
 *                  made by extension scripts at runtime. Does not restrict host-initiated
 *                  marketplace/manifest downloads via [SeanimeRepoParser].
 */
class SeanimeKitManager(
    private val extensionsRoot: File,
    private val httpClient: OkHttpClient? = null,
    private val getPreference: ((extensionId: String, key: String) -> String?)? = null,
    private val setPreference: ((extensionId: String, key: String, value: String) -> Unit)? = null,
    private val urlFilter: ((String) -> Boolean)? = null,
    private val onPersistenceError: ((Throwable) -> Unit)? = null,
    private val browserBridge: SeanimeBrowserBridge? = null,
    private val isOffline: () -> Boolean = { false }
) : java.io.Closeable {
    private val manifestFile = "manifest.json"
    private val scriptFile = "provider.js"
    private val storeFile = "store.json"
    private val disabledFile = File(extensionsRoot, "disabled.json")
    private val fsLock = Any()
    private val activeTempDirs = ConcurrentHashMap.newKeySet<String>()

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
    }

    private val runtimeCache = ConcurrentHashMap<String, SeanimeJsRuntime>()
    private val sourceCache = ConcurrentHashMap<String, SeanimeSource>()
    private val animeSourceCache = ConcurrentHashMap<String, SeanimeAnimeSource>()
    private val torrentSourceCache = ConcurrentHashMap<String, SeanimeTorrentSource>()
    private val customSourceCache = ConcurrentHashMap<String, SeanimeCustomSource>()
    private val disabledIds: MutableSet<String> = Collections.synchronizedSet(loadDisabledIds())

    init {
        if (!extensionsRoot.exists()) {
            extensionsRoot.mkdirs()
        }
    }

    private fun loadDisabledIds(): MutableSet<String> {
        if (!disabledFile.exists()) return mutableSetOf()
        return runCatching {
            val arr = JSONArray(disabledFile.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }.toMutableSet()
        }.onFailure { err ->
            println("[SeanimeKitManager] Failed to load ${disabledFile.absolutePath}: ${err.message}")
            onPersistenceError?.invoke(err)
        }.getOrElse { mutableMapOf<String, Boolean>().keys.toMutableSet() }
    }

    private fun saveDisabledIds() {
        runCatching {
            if (!extensionsRoot.exists()) extensionsRoot.mkdirs()
            val arr = JSONArray()
            synchronized(disabledIds) {
                disabledIds.sorted().forEach { arr.put(it) }
            }
            val tmp = File(extensionsRoot, "${disabledFile.name}.tmp")
            tmp.writeText(arr.toString(), Charsets.UTF_8)
            try {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    disabledFile.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(
                    tmp.toPath(),
                    disabledFile.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING
                )
            }
        }.onFailure { err ->
            println("[SeanimeKitManager] Failed to save ${disabledFile.absolutePath}: ${err.message}")
            onPersistenceError?.invoke(err)
        }
    }

    /**
     * Installs (or updates) a Seanime extension from a [SeanimeManifest] and `provider.js` [scriptContent].
     */
    suspend fun installExtension(
        manifest: SeanimeManifest,
        scriptContent: String,
        preserveStore: Boolean = true
    ): InstalledSeanimeExtension = withContext(Dispatchers.IO) {
        require(manifest.id.isNotBlank()) { "Extension manifest.id must not be blank" }
        val safeId = manifest.id.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val extDir = File(extensionsRoot, safeId)

        val stamp = System.nanoTime()
        val stagingDir = File(extensionsRoot, ".staging-$safeId-$stamp")
        val backupDir = File(extensionsRoot, ".backup-$safeId-$stamp")
        activeTempDirs.add(stagingDir.name)
        activeTempDirs.add(backupDir.name)
        try {
            stagingDir.mkdirs()
            File(stagingDir, manifestFile).writeText(json.encodeToString(manifest), Charsets.UTF_8)
            File(stagingDir, scriptFile).writeText(scriptContent, Charsets.UTF_8)

            synchronized(fsLock) {
                val existingManifestFile = File(extDir, manifestFile)
                if (existingManifestFile.exists()) {
                    val existing = runCatching {
                        json.decodeFromString<SeanimeManifest>(existingManifestFile.readText(Charsets.UTF_8))
                    }.getOrNull()
                    if (existing != null && existing.id != manifest.id) {
                        throw IllegalStateException(
                            "Sanitized extension ID collision: '${manifest.id}' and '${existing.id}' both map to '$safeId'"
                        )
                    }
                }
                val hadExisting = extDir.exists()
                if (hadExisting) {
                    if (preserveStore) {
                        val existingStore = File(extDir, storeFile)
                        if (existingStore.exists()) {
                            existingStore.copyTo(File(stagingDir, storeFile), overwrite = true)
                        }
                    }
                    moveDir(extDir, backupDir)
                }
                try {
                    moveDir(stagingDir, extDir)
                } catch (t: Throwable) {
                    if (hadExisting && backupDir.exists() && !extDir.exists()) {
                        runCatching { moveDir(backupDir, extDir) }
                    }
                    throw t
                }
                if (backupDir.exists()) {
                    backupDir.deleteRecursively()
                }
            }
        } finally {
            stagingDir.deleteRecursively()
            activeTempDirs.remove(stagingDir.name)
            activeTempDirs.remove(backupDir.name)
        }

        unloadExtension(manifest.id)
        InstalledSeanimeExtension(
            manifest = manifest,
            scriptContent = scriptContent,
            directoryPath = extDir.absolutePath
        )
    }

    private fun moveDir(source: File, target: File) {
        try {
            java.nio.file.Files.move(
                source.toPath(),
                target.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            java.nio.file.Files.move(source.toPath(), target.toPath())
        }
    }

    /**
     * Downloads and installs a Seanime provider (`manga-provider`, `onlinestream-provider`,
     * `anime-torrent-provider`, or `custom-source`) from a [SeanimeRemoteExtension].
     * Rejects unsupported types such as desktop UI `plugin`.
     */
    suspend fun installFromRemote(
        remote: SeanimeRemoteExtension
    ): InstalledSeanimeExtension = withContext(Dispatchers.IO) {
        require(remote.type.lowercase() in SeanimeRepoParser.SUPPORTED_TYPES) {
            "Unsupported extension type '${remote.type}' (supported: ${SeanimeRepoParser.SUPPORTED_TYPES.joinToString()})"
        }
        if (remote.payloadInline == null && remote.payloadUri == null && remote.manifestUri.isNotBlank()) {
            return@withContext installFromManifestUrl(remote.manifestUri)
        }
        val resolvedRemote = if (remote.userConfig == null && remote.manifestUri.isNotBlank()) {
            val fullManifest = runCatching {
                SeanimeRepoParser.httpGetSuspend(remote.manifestUri)
                    ?.let { SeanimeRepoParser.parseMarketplace(it, SeanimeRepoParser.SUPPORTED_TYPES).firstOrNull() }
            }.getOrNull()
            if (fullManifest != null) {
                remote.copy(
                    userConfig = fullManifest.userConfig ?: remote.userConfig,
                    permissions = fullManifest.permissions.ifEmpty { remote.permissions },
                    semverConstraint = fullManifest.semverConstraint ?: remote.semverConstraint
                )
            } else {
                remote
            }
        } else {
            remote
        }
        val script = resolvedRemote.payloadInline
            ?: resolvedRemote.payloadUri?.let { SeanimeRepoParser.httpGetSuspend(it) }
            ?: error("Missing payloadURI and inline payload for '${resolvedRemote.id}'")

        installExtension(resolvedRemote.toManifest(), script)
    }

    /**
     * Fetches a remote `manifest.json` URL, verifies it is a supported provider type,
     * downloads its `payloadURI`, and installs it locally.
     */
    suspend fun installFromManifestUrl(manifestUrl: String): InstalledSeanimeExtension =
        withContext(Dispatchers.IO) {
            val raw = SeanimeRepoParser.httpGetSuspend(manifestUrl)
                ?: error("Failed to download manifest from $manifestUrl")
            val remote = SeanimeRepoParser.parseMarketplace(raw, SeanimeRepoParser.SUPPORTED_TYPES).firstOrNull()
                ?: error("No supported provider found at $manifestUrl")
            installFromRemote(remote)
        }

    fun uninstallExtension(id: String): Boolean {
        unloadExtension(id)
        disabledIds.remove(id)
        saveDisabledIds()
        val safeId = id.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return synchronized(fsLock) {
            val extDir = File(extensionsRoot, safeId)
            if (extDir.exists()) extDir.deleteRecursively() else false
        }
    }

    fun enableExtension(id: String) {
        if (disabledIds.remove(id)) {
            saveDisabledIds()
        }
    }

    fun disableExtension(id: String) {
        if (disabledIds.add(id)) {
            saveDisabledIds()
        }
        unloadExtension(id)
    }

    fun isEnabled(id: String): Boolean = !disabledIds.contains(id)

    fun listEnabled(): List<InstalledSeanimeExtension> =
        listInstalled().filter { isEnabled(it.manifest.id) }

    fun listDisabled(): List<InstalledSeanimeExtension> =
        listInstalled().filter { !isEnabled(it.manifest.id) }

    /**
     * Unloads a single extension's cached source and disposes its pooled QuickJS runtime.
     */
    fun unloadExtension(id: String) {
        sourceCache.remove(id)
        animeSourceCache.remove(id)
        torrentSourceCache.remove(id)
        customSourceCache.remove(id)
        runtimeCache.remove(id)?.close()
    }

    /**
     * Disposes all pooled QuickJS runtimes and clears all source caches.
     */
    fun unloadAll() {
        sourceCache.clear()
        animeSourceCache.clear()
        torrentSourceCache.clear()
        customSourceCache.clear()
        val runtimes = runtimeCache.values.toList()
        runtimeCache.clear()
        runtimes.forEach { runCatching { it.close() } }
    }

    /**
     * Unloads and reloads a single extension from disk by [id].
     */
    fun reloadExtension(id: String): InstalledSeanimeExtension? {
        unloadExtension(id)
        return listInstalled().firstOrNull { it.manifest.id.equals(id, ignoreCase = true) }
    }

    /**
     * Validates an installed extension's type, payload, and required `userConfig` fields.
     * Returns `null` if valid, or a [SeanimeInvalidExtension] describing the problem.
     */
    fun validateExtension(installed: InstalledSeanimeExtension): SeanimeInvalidExtension? {
        val m = installed.manifest
        if (m.extensionType() == SeanimeExtensionType.UNKNOWN) {
            return SeanimeInvalidExtension(
                id = m.id,
                directoryPath = installed.directoryPath,
                reason = SeanimeInvalidReason.UNSUPPORTED_TYPE,
                message = "Unsupported extension type '${m.type}'",
                manifest = m
            )
        }
        if (installed.scriptContent.isBlank()) {
            return SeanimeInvalidExtension(
                id = m.id,
                directoryPath = installed.directoryPath,
                reason = SeanimeInvalidReason.INVALID_PAYLOAD,
                message = "provider.js is empty",
                manifest = m
            )
        }
        val uc = m.userConfig
        if (uc != null && uc.requiresConfig) {
            val missingFields = uc.fields.filter { field ->
                val saved = getPreference?.invoke(m.id, field.name)
                val value = saved ?: field.default
                value.isNullOrBlank()
            }
            if (missingFields.isNotEmpty()) {
                return SeanimeInvalidExtension(
                    id = m.id,
                    directoryPath = installed.directoryPath,
                    reason = SeanimeInvalidReason.USER_CONFIG_REQUIRED,
                    message = "Missing required userConfig field(s): ${missingFields.joinToString { it.name }}",
                    manifest = m
                )
            }
        }
        return null
    }

    /**
     * Scans [extensionsRoot] and returns diagnostics for any broken or unconfigured extensions.
     */
    fun listInvalidExtensions(): List<SeanimeInvalidExtension> {
        recoverStagingArtifacts()
        val dirs = extensionsRoot.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") } ?: return emptyList()
        val invalid = mutableListOf<SeanimeInvalidExtension>()
        for (dir in dirs) {
            val mFile = File(dir, manifestFile)
            val sFile = File(dir, scriptFile)
            if (!mFile.exists()) {
                invalid.add(
                    SeanimeInvalidExtension(
                        id = dir.name,
                        directoryPath = dir.absolutePath,
                        reason = SeanimeInvalidReason.INVALID_MANIFEST,
                        message = "Missing manifest.json"
                    )
                )
                continue
            }
            val manifest = runCatching {
                json.decodeFromString<SeanimeManifest>(mFile.readText(Charsets.UTF_8))
            }.getOrElse { err ->
                invalid.add(
                    SeanimeInvalidExtension(
                        id = dir.name,
                        directoryPath = dir.absolutePath,
                        reason = SeanimeInvalidReason.INVALID_MANIFEST,
                        message = "Invalid manifest.json: ${err.message}"
                    )
                )
                continue
            }
            if (!sFile.exists()) {
                invalid.add(
                    SeanimeInvalidExtension(
                        id = manifest.id,
                        directoryPath = dir.absolutePath,
                        reason = SeanimeInvalidReason.MISSING_PAYLOAD,
                        message = "Missing provider.js",
                        manifest = manifest
                    )
                )
                continue
            }
            val script = sFile.readText(Charsets.UTF_8)
            val installed = InstalledSeanimeExtension(manifest, script, dir.absolutePath)
            validateExtension(installed)?.let(invalid::add)
        }
        return invalid
    }

    fun listInstalled(): List<InstalledSeanimeExtension> {
        recoverStagingArtifacts()
        val dirs = extensionsRoot.listFiles()?.filter { it.isDirectory && !it.name.startsWith(".") } ?: return emptyList()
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

    private fun recoverStagingArtifacts() {
        synchronized(fsLock) {
            val children = extensionsRoot.listFiles() ?: return
            for (dir in children) {
                if (!dir.isDirectory || dir.name in activeTempDirs) continue
                when {
                    dir.name.startsWith(".staging-") -> dir.deleteRecursively()
                    dir.name.startsWith(".backup-") -> {
                        val safeId = dir.name.removePrefix(".backup-").substringBeforeLast('-')
                        val targetDir = File(extensionsRoot, safeId)
                        if (safeId.isNotBlank() && !targetDir.exists()) {
                            runCatching { moveDir(dir, targetDir) }
                        } else {
                            dir.deleteRecursively()
                        }
                    }
                }
            }
        }
    }

    override fun close() {
        unloadAll()
    }

    /**
     * Checks [repoUrl] (a Seanime Marketplace JSON) for newer versions of any installed extensions.
     */
    suspend fun checkForUpdates(
        repoUrl: String,
        allowedTypes: Set<String> = SeanimeRepoParser.SUPPORTED_TYPES
    ): List<SeanimeExtensionUpdate> {
        val installed = listInstalled()
        if (installed.isEmpty()) return emptyList()
        val remoteById = mutableMapOf<String, SeanimeRemoteExtension>()
        for (item in SeanimeRepoParser.fetchExtensionsOrThrow(repoUrl, allowedTypes)) {
            val existing = remoteById[item.id]
            if (existing == null || isNewerVersion(item.version, existing.version)) {
                remoteById[item.id] = item
            }
        }
        return installed.mapNotNull { ext ->
            val remote = remoteById[ext.manifest.id] ?: return@mapNotNull null
            if (isNewerVersion(remote.version, ext.manifest.version)) {
                SeanimeExtensionUpdate(ext, remote)
            } else {
                null
            }
        }
    }

    /**
     * Downloads and applies a [SeanimeExtensionUpdate].
     */
    suspend fun updateExtension(update: SeanimeExtensionUpdate): InstalledSeanimeExtension =
        installFromRemote(update.remote)

    fun getOrLoadSource(installed: InstalledSeanimeExtension): SeanimeSource {
        return sourceCache.getOrPut(installed.manifest.id) {
            SeanimeSource(installed.manifest, buildRuntime(installed))
        }
    }

    fun getOrLoadAnimeSource(installed: InstalledSeanimeExtension): SeanimeAnimeSource {
        return animeSourceCache.getOrPut(installed.manifest.id) {
            SeanimeAnimeSource(installed.manifest, buildRuntime(installed))
        }
    }

    fun getOrLoadTorrentSource(installed: InstalledSeanimeExtension): SeanimeTorrentSource {
        return torrentSourceCache.getOrPut(installed.manifest.id) {
            SeanimeTorrentSource(installed.manifest, buildRuntime(installed))
        }
    }

    fun getOrLoadCustomSource(installed: InstalledSeanimeExtension): SeanimeCustomSource {
        return customSourceCache.getOrPut(installed.manifest.id) {
            SeanimeCustomSource(installed.manifest, buildRuntime(installed))
        }
    }

    private fun buildRuntime(installed: InstalledSeanimeExtension): SeanimeJsRuntime {
        return runtimeCache.getOrPut(installed.manifest.id) {
            val isTs = installed.manifest.scriptLanguage.equals("typescript", ignoreCase = true)
            val store = FileKeyValueStore(File(installed.directoryPath, storeFile), onPersistenceError)
            val prefGetter: (String) -> String? = { key ->
                getPreference?.invoke(installed.manifest.id, key)
                    ?: installed.manifest.userConfig?.fields
                        ?.firstOrNull { it.name.equals(key, ignoreCase = true) }
                        ?.default
            }
            val prefSetter: (String, String) -> Unit = { key, value ->
                setPreference?.invoke(installed.manifest.id, key, value)
            }
            if (httpClient != null) {
                SeanimeJsRuntime(
                    scriptContent = installed.scriptContent,
                    httpClient = httpClient,
                    isTypeScript = isTs,
                    store = store,
                    getPreference = prefGetter,
                    setPreference = prefSetter,
                    urlFilter = urlFilter,
                    browserBridge = browserBridge,
                    isOffline = isOffline
                )
            } else {
                SeanimeJsRuntime(
                    scriptContent = installed.scriptContent,
                    isTypeScript = isTs,
                    store = store,
                    getPreference = prefGetter,
                    setPreference = prefSetter,
                    urlFilter = urlFilter,
                    browserBridge = browserBridge,
                    isOffline = isOffline
                )
            }
        }
    }

    companion object {
        /**
         * Returns true if [candidate] is semantically newer than [current] (e.g. `1.0.0` > `1.0.0-beta`).
         */
        fun isNewerVersion(candidate: String, current: String): Boolean =
            compareSemVer(candidate, current) > 0
    }
}
