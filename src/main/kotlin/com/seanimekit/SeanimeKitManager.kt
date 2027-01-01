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
    private val rollbackDirName = ".rollback"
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
                    val existingScript = File(extDir, scriptFile)
                    if (existingManifestFile.isFile && existingScript.isFile) {
                        val rbDir = File(stagingDir, rollbackDirName)
                        rbDir.mkdirs()
                        existingManifestFile.copyTo(File(rbDir, manifestFile), overwrite = true)
                        existingScript.copyTo(File(rbDir, scriptFile), overwrite = true)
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
        remote: SeanimeRemoteExtension,
        preserveStore: Boolean = true
    ): InstalledSeanimeExtension = withContext(Dispatchers.IO) {
        val (resolvedRemote, script) = resolveRemoteBundle(remote)
        installExtension(resolvedRemote.toManifest(), script, preserveStore = preserveStore)
    }

    private suspend fun resolveRemoteBundle(
        remote: SeanimeRemoteExtension
    ): Pair<SeanimeRemoteExtension, String> {
        require(remote.type.lowercase() in SeanimeRepoParser.SUPPORTED_TYPES) {
            "Unsupported extension type '${remote.type}' (supported: ${SeanimeRepoParser.SUPPORTED_TYPES.joinToString()})"
        }
        var current = remote
        if (current.payloadInline == null && current.payloadUri == null && current.manifestUri.isNotBlank()) {
            val raw = SeanimeRepoParser.httpGetSuspend(current.manifestUri)
                ?: error("Failed to download manifest from ${current.manifestUri}")
            current = SeanimeRepoParser.parseMarketplace(raw, SeanimeRepoParser.SUPPORTED_TYPES).firstOrNull()
                ?: error("No supported provider found at ${current.manifestUri}")
        }
        val resolvedRemote = if (current.userConfig == null && current.manifestUri.isNotBlank()) {
            val fullManifest = runCatching {
                SeanimeRepoParser.httpGetSuspend(current.manifestUri)
                    ?.let { SeanimeRepoParser.parseMarketplace(it, SeanimeRepoParser.SUPPORTED_TYPES).firstOrNull() }
            }.getOrNull()
            if (fullManifest != null) {
                current.copy(
                    userConfig = fullManifest.userConfig ?: current.userConfig,
                    permissions = fullManifest.permissions.ifEmpty { current.permissions },
                    semverConstraint = fullManifest.semverConstraint ?: current.semverConstraint
                )
            } else {
                current
            }
        } else {
            current
        }
        val script = resolvedRemote.payloadInline
            ?: resolvedRemote.payloadUri?.let { SeanimeRepoParser.httpGetSuspend(it) }
            ?: error("Missing payloadURI and inline payload for '${resolvedRemote.id}'")
        return resolvedRemote to script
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
     * Returns `true` if a previous version of extension [id] is saved on disk for rollback.
     */
    fun canRollback(id: String): Boolean {
        val safeId = id.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val rbDir = File(File(extensionsRoot, safeId), rollbackDirName)
        return File(rbDir, manifestFile).isFile && File(rbDir, scriptFile).isFile
    }

    /**
     * Restores the previously installed version of extension [id] (swapping current and previous
     * bundles so rollback is reversible).
     */
    suspend fun rollback(id: String, preserveStore: Boolean = true): InstalledSeanimeExtension {
        val safeId = id.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val extDir = File(extensionsRoot, safeId)
        val rbDir = File(extDir, rollbackDirName)
        val rbManifestFile = File(rbDir, manifestFile)
        val rbScriptFile = File(rbDir, scriptFile)
        require(rbManifestFile.isFile && rbScriptFile.isFile) {
            "No previous version available to roll back '$id'"
        }

        val targetManifest = json.decodeFromString<SeanimeManifest>(rbManifestFile.readText(Charsets.UTF_8))
        val targetScript = rbScriptFile.readText(Charsets.UTF_8)
        return installExtension(targetManifest, targetScript, preserveStore = preserveStore)
    }

    /**
     * Checks [repoUrl] (a Seanime Marketplace JSON) for newer versions of all installed extensions.
     *
     * When [checkPayloadHash] is `true`, extensions with the same version are also checked by
     * comparing SHA-256 hashes of the local `provider.js` and remote payload.
     * When [appVersion] is provided, remote entries with an incompatible `semverConstraint` are skipped.
     */
    suspend fun checkForUpdates(
        repoUrl: String,
        allowedTypes: Set<String> = SeanimeRepoParser.SUPPORTED_TYPES,
        checkPayloadHash: Boolean = false,
        appVersion: String? = null,
        forceRefresh: Boolean = false
    ): List<SeanimeExtensionUpdate> = checkForUpdates(
        repoUrls = listOf(repoUrl),
        installedExtensions = listInstalled(),
        allowedTypes = allowedTypes,
        checkPayloadHash = checkPayloadHash,
        appVersion = appVersion,
        forceRefresh = forceRefresh
    )

    /**
     * Checks [repoUrl] for updates against an explicit list of [installedExtensions],
     * comparing SemVer versions and (when [checkPayloadHash] is `true`) payload SHA-256 hashes.
     */
    suspend fun checkForUpdates(
        repoUrl: String,
        installedExtensions: List<InstalledSeanimeExtension>,
        allowedTypes: Set<String> = SeanimeRepoParser.SUPPORTED_TYPES,
        checkPayloadHash: Boolean = false,
        appVersion: String? = null,
        forceRefresh: Boolean = false
    ): List<SeanimeExtensionUpdate> = checkForUpdates(
        repoUrls = listOf(repoUrl),
        installedExtensions = installedExtensions,
        allowedTypes = allowedTypes,
        checkPayloadHash = checkPayloadHash,
        appVersion = appVersion,
        forceRefresh = forceRefresh
    )

    /**
     * Checks multiple [repoUrls] for updates against [installedExtensions], picking the highest
     * compatible version per extension ID across all reachable repositories.
     */
    suspend fun checkForUpdates(
        repoUrls: List<String>,
        installedExtensions: List<InstalledSeanimeExtension> = listInstalled(),
        allowedTypes: Set<String> = SeanimeRepoParser.SUPPORTED_TYPES,
        checkPayloadHash: Boolean = false,
        appVersion: String? = null,
        forceRefresh: Boolean = false
    ): List<SeanimeExtensionUpdate> {
        if (installedExtensions.isEmpty() || repoUrls.isEmpty()) return emptyList()

        val remoteById = mutableMapOf<String, Pair<String, SeanimeRemoteExtension>>()
        var succeededRepos = 0
        var lastError: Throwable? = null

        for (url in repoUrls) {
            val items = try {
                SeanimeRepoParser.fetchExtensionsOrThrow(url, allowedTypes, forceRefresh = forceRefresh)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                lastError = t
                if (repoUrls.size == 1) throw t
                continue
            }
            succeededRepos++
            for (item in items) {
                if (appVersion != null && !isSemverCompatible(appVersion, item.semverConstraint)) {
                    continue
                }
                val existing = remoteById[item.id]?.second
                if (existing == null || isNewerVersion(item.version, existing.version)) {
                    remoteById[item.id] = url to item
                }
            }
        }
        if (succeededRepos == 0 && lastError != null) {
            throw lastError
        }

        val updates = mutableListOf<SeanimeExtensionUpdate>()
        for (ext in installedExtensions) {
            val (sourceRepoUrl, remote) = remoteById[ext.manifest.id] ?: continue
            val compatible = appVersion == null || isSemverCompatible(appVersion, remote.semverConstraint)
            val breaking = isMajorBump(remote.version, ext.manifest.version)
            if (isNewerVersion(remote.version, ext.manifest.version)) {
                updates.add(
                    SeanimeExtensionUpdate(
                        installed = ext,
                        remote = remote,
                        reason = SeanimeUpdateReason.NEWER_VERSION,
                        repoUrl = sourceRepoUrl,
                        isCompatible = compatible,
                        isBreakingChange = breaking
                    )
                )
            } else if (checkPayloadHash && !isNewerVersion(ext.manifest.version, remote.version)) {
                val bundle = runCatching { resolveRemoteBundle(remote) }.getOrNull() ?: continue
                val (resolvedRemote, remoteScript) = bundle
                val localHash = sha256Hex(ext.scriptContent)
                val remoteHash = sha256Hex(remoteScript)
                if (localHash != remoteHash) {
                    updates.add(
                        SeanimeExtensionUpdate(
                            installed = ext,
                            remote = resolvedRemote,
                            reason = SeanimeUpdateReason.CONTENT_CHANGED,
                            remoteHash = remoteHash,
                            repoUrl = sourceRepoUrl,
                            isCompatible = compatible,
                            isBreakingChange = breaking,
                            prefetchedScript = remoteScript
                        )
                    )
                }
            }
        }
        return updates
    }

    /**
     * Downloads and applies a [SeanimeExtensionUpdate], replacing the cached bundle on disk,
     * preserving `$store` data when [preserveStore] is `true`, and evicting the old runtime.
     */
    suspend fun updateExtension(
        update: SeanimeExtensionUpdate,
        preserveStore: Boolean = true
    ): InstalledSeanimeExtension {
        val prefetched = update.prefetchedScript
        return if (prefetched != null) {
            installExtension(update.remote.toManifest(), prefetched, preserveStore = preserveStore)
        } else {
            installFromRemote(update.remote, preserveStore = preserveStore)
        }
    }

    /**
     * Applies [updates] and returns per-item [SeanimeUpdateResult.Success] / [SeanimeUpdateResult.Failure]
     * outcomes without aborting the batch if a single extension fails.
     *
     * Set [includeBreaking] to `false` to skip updates flagged with `isBreakingChange = true`.
     */
    suspend fun updateExtensions(
        updates: List<SeanimeExtensionUpdate>,
        preserveStore: Boolean = true,
        includeBreaking: Boolean = true
    ): List<SeanimeUpdateResult> {
        val results = mutableListOf<SeanimeUpdateResult>()
        for (update in updates) {
            if (!includeBreaking && update.isBreakingChange) continue
            try {
                val installed = updateExtension(update, preserveStore = preserveStore)
                results.add(SeanimeUpdateResult.Success(update, installed))
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                results.add(SeanimeUpdateResult.Failure(update, t))
            }
        }
        return results
    }

    /**
     * Checks [repoUrl] for updates and applies every available update in one call,
     * returning the updated [InstalledSeanimeExtension] bundles.
     */
    suspend fun updateAll(
        repoUrl: String,
        allowedTypes: Set<String> = SeanimeRepoParser.SUPPORTED_TYPES,
        checkPayloadHash: Boolean = false,
        preserveStore: Boolean = true,
        appVersion: String? = null,
        includeBreaking: Boolean = true,
        forceRefresh: Boolean = false
    ): List<InstalledSeanimeExtension> {
        val updates = checkForUpdates(
            repoUrl = repoUrl,
            allowedTypes = allowedTypes,
            checkPayloadHash = checkPayloadHash,
            appVersion = appVersion,
            forceRefresh = forceRefresh
        ).filter { includeBreaking || !it.isBreakingChange }
        return updates.map { updateExtension(it, preserveStore = preserveStore) }
    }

    /**
     * Checks [repoUrls] for updates and applies each one, returning per-item
     * [SeanimeUpdateResult.Success] / [SeanimeUpdateResult.Failure] results.
     */
    suspend fun updateAllWithResults(
        repoUrls: List<String>,
        allowedTypes: Set<String> = SeanimeRepoParser.SUPPORTED_TYPES,
        checkPayloadHash: Boolean = false,
        preserveStore: Boolean = true,
        appVersion: String? = null,
        includeBreaking: Boolean = true,
        forceRefresh: Boolean = false
    ): List<SeanimeUpdateResult> {
        val updates = checkForUpdates(
            repoUrls = repoUrls,
            allowedTypes = allowedTypes,
            checkPayloadHash = checkPayloadHash,
            appVersion = appVersion,
            forceRefresh = forceRefresh
        )
        return updateExtensions(updates, preserveStore = preserveStore, includeBreaking = includeBreaking)
    }

    suspend fun updateAllWithResults(
        repoUrl: String,
        allowedTypes: Set<String> = SeanimeRepoParser.SUPPORTED_TYPES,
        checkPayloadHash: Boolean = false,
        preserveStore: Boolean = true,
        appVersion: String? = null,
        includeBreaking: Boolean = true,
        forceRefresh: Boolean = false
    ): List<SeanimeUpdateResult> = updateAllWithResults(
        repoUrls = listOf(repoUrl),
        allowedTypes = allowedTypes,
        checkPayloadHash = checkPayloadHash,
        preserveStore = preserveStore,
        appVersion = appVersion,
        includeBreaking = includeBreaking,
        forceRefresh = forceRefresh
    )

    private fun isMajorBump(remoteVersion: String, localVersion: String): Boolean {
        val r = parseSemverCore(remoteVersion) ?: return false
        val l = parseSemverCore(localVersion) ?: return false
        return r.first > l.first
    }

    internal fun isSemverCompatible(appVersion: String, constraint: String?): Boolean {
        val raw = constraint?.trim().orEmpty()
        if (raw.isEmpty() || raw == "*") return true
        val app = parseSemverCore(appVersion) ?: return true

        val clauses = raw.split(Regex("[,\\s]+")).filter { it.isNotBlank() }
        for (clause in clauses) {
            val ok = when {
                clause.startsWith(">=") -> parseSemverCore(clause.drop(2))?.let { compareCore(app, it) >= 0 } ?: true
                clause.startsWith("<=") -> parseSemverCore(clause.drop(2))?.let { compareCore(app, it) <= 0 } ?: true
                clause.startsWith(">") -> parseSemverCore(clause.drop(1))?.let { compareCore(app, it) > 0 } ?: true
                clause.startsWith("<") -> parseSemverCore(clause.drop(1))?.let { compareCore(app, it) < 0 } ?: true
                clause.startsWith("^") -> parseSemverCore(clause.drop(1))?.let { min ->
                    compareCore(app, min) >= 0 && app.first == min.first
                } ?: true
                clause.startsWith("~") -> parseSemverCore(clause.drop(1))?.let { min ->
                    compareCore(app, min) >= 0 && app.first == min.first && app.second == min.second
                } ?: true
                clause.startsWith("=") -> parseSemverCore(clause.drop(1))?.let { compareCore(app, it) == 0 } ?: true
                else -> parseSemverCore(clause)?.let { compareCore(app, it) == 0 } ?: true
            }
            if (!ok) return false
        }
        return true
    }

    private fun parseSemverCore(v: String): Triple<Int, Int, Int>? {
        val clean = v.trim().removePrefix("v").removePrefix("V").substringBefore("-").substringBefore("+")
        val parts = clean.split(".")
        if (parts.isEmpty()) return null
        val major = parts.getOrNull(0)?.toIntOrNull() ?: return null
        val minor = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val patch = parts.getOrNull(2)?.toIntOrNull() ?: 0
        return Triple(major, minor, patch)
    }

    private fun compareCore(a: Triple<Int, Int, Int>, b: Triple<Int, Int, Int>): Int {
        if (a.first != b.first) return a.first.compareTo(b.first)
        if (a.second != b.second) return a.second.compareTo(b.second)
        return a.third.compareTo(b.third)
    }

    private fun sha256Hex(text: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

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
