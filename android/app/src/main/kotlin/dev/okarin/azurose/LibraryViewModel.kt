package dev.okarin.azurose

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.okarin.azurose.media.PlaybackHub
import dev.okarin.azurose.storage.BackupArchive
import dev.okarin.azurose.ui.theme.CoverColors
import dev.okarin.azurose.ui.theme.colorOfRgb
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import dev.okarin.azurose.media.PlaybackClient
import dev.okarin.azurose.storage.ArtistPictureManager
import dev.okarin.azurose.storage.ArtistSources
import dev.okarin.azurose.storage.ArtworkProviders
import dev.okarin.azurose.storage.ArtworkQuery
import dev.okarin.azurose.storage.ContentResolverOpener
import dev.okarin.azurose.storage.LibraryScanner
import dev.okarin.azurose.storage.LyricQuery
import dev.okarin.azurose.storage.LyricsProviders
import dev.okarin.azurose.storage.OnlineArtworkLookup
import dev.okarin.azurose.storage.OnlineLyricsLookup
import dev.okarin.azurose.storage.ReplayGainScanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.LinkedHashMap
import java.util.concurrent.atomic.AtomicBoolean
import uniffi.azurose_ffi.ArtistInfo
import uniffi.azurose_ffi.ArtistLinkInfo
import uniffi.azurose_ffi.ArtistPictureSettingsInput
import uniffi.azurose_ffi.BackupBundleDto
import uniffi.azurose_ffi.BackupPreviewDto
import uniffi.azurose_ffi.LibrarySnapshot
import uniffi.azurose_ffi.AzuroseEngine
import uniffi.azurose_ffi.ScanSummary
import uniffi.azurose_ffi.SettingsSnapshot
import uniffi.azurose_ffi.fanartProjectKey

/** The per-detail hero tint type (same accent/glow/vivid triple as the app theme). */
typealias CoverPalette = CoverColors

sealed interface ScanUi {
    data object Idle : ScanUi
    data class Running(val phase: String, val scanned: UInt, val total: UInt) : ScanUi
    data class Done(val summary: ScanSummary) : ScanUi
    data class Failed(val message: String) : ScanUi
}

sealed interface BackupUi {
    data object Idle : BackupUi
    data object Busy : BackupUi
    data class Done(val message: String) : BackupUi
    data class Failed(val message: String) : BackupUi
}

sealed interface FetchUi {
    data object Idle : FetchUi
    data class Running(
        val kind: String,
        val done: Int,
        val total: Int,
        val found: Int,
        val detail: String = "",
    ) : FetchUi
    data class Done(val kind: String, val message: String) : FetchUi
    data class Failed(val kind: String, val message: String) : FetchUi
}

data class PendingBackupImport(
    val uri: Uri,
    val bundle: BackupBundleDto,
    val preview: BackupPreviewDto,
)

class LibraryViewModel(app: Application) : AndroidViewModel(app) {
    private val engine = (app as AzuroseApp).engine
    private val scanner = LibraryScanner(app, engine)
    private val artistPictureManager = ArtistPictureManager(viewModelScope)

    /** Transport and queue commands to the media service (also binds, and so starts, it). */
    val playback = PlaybackClient(app).also { it.connect() }

    /** Resolved `pictureKey -> absolute file path` for artist portraits cached on disk. */
    val artistPictures: StateFlow<Map<String, String>> = artistPictureManager.paths

    /** Artist picture keys the user picked themselves (`c_*.jpg`); auto-fetch never overwrites them. */
    val artistCustomPictureKeys: StateFlow<Set<String>> = artistPictureManager.customKeys

    /** Compile-time fanart.tv project key baked in release builds (empty when absent). */
    val builtinFanartKey: String = runCatching { fanartProjectKey() }.getOrDefault("")

    private val _library = MutableStateFlow<LibrarySnapshot?>(null)
    val library: StateFlow<LibrarySnapshot?> = _library

    /** Bumped every time the whole library snapshot is (re)read; UI can key derived state off it. */
    private val _libraryRevision = MutableStateFlow(0L)
    val libraryRevision: StateFlow<Long> = _libraryRevision

    private val _scan = MutableStateFlow<ScanUi>(ScanUi.Idle)
    val scan: StateFlow<ScanUi> = _scan

    private val _backupUi = MutableStateFlow<BackupUi>(BackupUi.Idle)
    val backupUi: StateFlow<BackupUi> = _backupUi

    private val _fetchUi = MutableStateFlow<FetchUi>(FetchUi.Idle)
    val fetchUi: StateFlow<FetchUi> = _fetchUi

    private val _pendingReplace = MutableStateFlow<PendingBackupImport?>(null)
    val pendingReplace: StateFlow<PendingBackupImport?> = _pendingReplace

    private val _collectionsRefreshTick = MutableStateFlow(0)
    val collectionsRefreshTick: StateFlow<Int> = _collectionsRefreshTick

    private val _settings = MutableStateFlow<SettingsSnapshot?>(null)
    val settings: StateFlow<SettingsSnapshot?> = _settings

    private var scanJob: Job? = null
    private var backupJob: Job? = null
    private var fetchJob: Job? = null

    /**
     * Cover colors for the whole UI: the playing cover's palette, or the default seed. Material 3
     * generates its dynamic color scheme from them.
     */
    private val _accent = MutableStateFlow(CoverColors())
    val accent: StateFlow<CoverColors> = _accent

    /**
     * Bounded LRU of cover palettes (main-thread writes are just cache hits). Resolution of a new
     * cover happens on IO; invalidation is posted to IO so a scan never stalls a frame.
     */
    private val paletteLock = Any()
    private val paletteCache = object : LinkedHashMap<String, CoverPalette>(PALETTE_CACHE_SIZE, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CoverPalette>): Boolean =
            size > PALETTE_CACHE_SIZE
    }

    private val _artistPictureNotice = MutableStateFlow<String?>(null)

    /** One-shot failure notice for a user-picked / reset artist picture (null when none). */
    val artistPictureNotice: StateFlow<String?> = _artistPictureNotice

    /**
     * Settings and library writes run one at a time, each followed by its own refresh, so a slow
     * earlier write can never publish a snapshot over a newer one. A [Mutex] is not reentrant:
     * nothing that takes this lock may be called while holding it ([reloadNow] does not).
     */
    private val stateLock = Mutex()

    init {
        reload()
        // Finished results are one-shot notices: they clear themselves, so navigating back to a
        // screen never shows a stale "DONE" again.
        autoClear(_scan, SCAN_RESULT_MS, ScanUi.Idle) { it is ScanUi.Done || it is ScanUi.Failed }
        autoClear(_fetchUi, NOTICE_MS, FetchUi.Idle) { it is FetchUi.Done || it is FetchUi.Failed }
        autoClear(_backupUi, NOTICE_MS, BackupUi.Idle) { it is BackupUi.Done || it is BackupUi.Failed }
        autoClear(_artistPictureNotice, NOTICE_MS, null) { it != null }
        if (startupSweepDone.compareAndSet(false, true)) {
            viewModelScope.launch(Dispatchers.IO) {
                val res = runCatching { engine.deduplicateAndSweepCovers() }.getOrNull()
                if (res != null && (res.migratedAlbums > 0u || res.migratedPlaylists > 0u)) {
                    runCatching { stateLock.withLock { reloadNow() } }
                    if (res.migratedPlaylists > 0u) _collectionsRefreshTick.value += 1
                }
            }
        }
        // Dynamic Cover Accent: recompute only when the track's cover or the setting changes.
        viewModelScope.launch {
            combine(PlaybackHub.state, _settings) { state, settings ->
                val cover = state?.current?.let { it.fullPath ?: it.thumbPath }
                if (settings?.accentFromCover == false) null else cover
            }.distinctUntilChanged().collect { cover ->
                _accent.value = if (cover == null) CoverColors() else withContext(Dispatchers.IO) {
                    paletteFor(cover)
                }
            }
        }
    }

    /** Re-reads settings and the sorted library snapshot (cheap: one FFI call each). */
    fun reload() {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    // A cover that was rewritten keeps its path: its cached palette would be stale.
                    synchronized(paletteLock) { paletteCache.clear() }
                    stateLock.withLock { reloadNow() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportFailure(e, "Could not load the library")
            }
        }
    }

    /** Cached cover tint, resolved on IO and evicted least-recently-used after 64 covers. */
    private fun paletteFor(coverPath: String): CoverPalette {
        synchronized(paletteLock) { paletteCache[coverPath] }?.let { return it }
        val p = uniffi.azurose_ffi.coverPalette(coverPath)
        val colors = CoverColors(colorOfRgb(p.accent.toLong()), colorOfRgb(p.glow.toLong()), p.vivid)
        synchronized(paletteLock) { paletteCache[coverPath] = colors }
        return colors
    }

    /** Palette for a detail screen's hero tint (null when the item has no cover or it is unreadable). */
    suspend fun detailPalette(coverPath: String?): CoverPalette? {
        if (coverPath.isNullOrBlank()) return null
        return withContext(Dispatchers.IO) {
            try {
                paletteFor(coverPath)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }
        }
    }

    /** Shows a failed background write, unless a scan is running (its own state wins). */
    private fun reportFailure(e: Throwable, fallback: String) {
        if (_scan.value !is ScanUi.Running) _scan.value = ScanUi.Failed(e.message ?: fallback)
    }

    fun rescan() = startScan(beforeScan = null)

    fun resyncCovers() = startScan(resyncCovers = true, beforeScan = null)

    /** Saves the picked tree first, then scans: the scan must see the new folder. */
    fun addTreeAndRescan(uri: String) = startScan { engine.addSafTree(uri) }

    fun removeTreeAndRescan(uri: String) = startScan {
        engine.removeSafTree(uri)
        // The folder is gone from the library: give the persisted grant back to the system.
        runCatching {
            getApplication<Application>().contentResolver.releasePersistableUriPermission(
                Uri.parse(uri),
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
    }

    fun reportError(message: String) {
        _scan.value = ScanUi.Failed(message)
    }

    fun setSort(sort: String) = mutateLibrary("Could not change the sort order") { engine.setLibrarySort(sort) }

    fun setView(view: String) = mutateLibrary("Could not change the view") { engine.setLibraryView(view) }

    fun setAccentFromCover(enabled: Boolean) =
        mutateSettings("Could not save the setting") { engine.setAccentFromCover(enabled) }

    /** `ColorSchemes.SYSTEM`, `DARK`, or `LIGHT`. */
    fun setColorScheme(scheme: String) = mutateSettings("Could not save the color scheme") { engine.setColorScheme(scheme) }

    fun setUseMediaStore(enabled: Boolean) =
        mutateSettings("Could not save the setting") { engine.setUseMediaStore(enabled) }

    fun setScanOnStartup(enabled: Boolean) =
        mutateSettings("Could not save the setting") { engine.setScanOnStartup(enabled) }

    /** Turns listening-history recording (and the Stats tab) on or off; the history itself is kept. */
    fun setListeningStats(enabled: Boolean) =
        mutateSettings("Could not save the setting") { engine.setListeningStats(enabled) }

    fun setRecapPopups(enabled: Boolean) =
        mutateSettings("Could not save the setting") { engine.setRecapPopups(enabled) }

    fun setAutoReplayGain(enabled: Boolean) {
        val wasEnabled = _settings.value?.autoReplayGain == true
        viewModelScope.launch(Dispatchers.IO) {
            try {
                stateLock.withLock {
                    engine.setAutoReplayGain(enabled)
                    reloadSettingsNow()
                }
                if (!wasEnabled && enabled) {
                    // `fetchJob` is main-thread state: start the scan from there.
                    withContext(Dispatchers.Main) { scanReplayGain(forceAll = false, silentIfUpToDate = true) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportFailure(e, "Could not save the setting")
            }
        }
    }

    fun setArtworkSources(itunes: Boolean, deezer: Boolean, musicbrainz: Boolean) =
        mutateSettings("Could not save artwork sources") { engine.setArtworkSources(itunes, deezer, musicbrainz) }

    /** Saves multi-source artist picture toggles & keys; source widening is propagated at once. */
    fun setArtistPictureSettings(input: ArtistPictureSettingsInput) =
        mutateSettings("Could not save artist picture settings") { engine.setArtistPictureSettings(input) }

    /** Enables/disables the four online lyrics providers in one settings write. */
    fun setLyricsProviders(lrclib: Boolean, netease: Boolean, kugou: Boolean, ovh: Boolean) =
        mutateSettings("Could not save lyrics providers") {
            engine.setLyricsProviders(lrclib, netease, kugou, ovh)
        }

    /** Current artist picture source config resolved from settings + built-in fanart key. */
    fun currentArtistSources(s: SettingsSnapshot? = _settings.value): ArtistSources =
        if (s != null) ArtistSources.fromSettings(s, builtinFanartKey)
        else ArtistSources(fanartProjectKey = builtinFanartKey)

    /** Checks disk and fetches missing portraits for [artists] across enabled sources. */
    fun ensureArtistPictures(artists: List<ArtistInfo>, prioritizeKeys: List<String> = emptyList()) {
        artistPictureManager.ensureArtists(artists, currentArtistSources(), prioritizeKeys)
    }

    /** Ensures the portrait of a single opened artist is checked and prioritized first. */
    fun ensureArtistPicture(pictureKey: String, name: String) {
        artistPictureManager.ensureArtist(pictureKey, name, currentArtistSources())
    }

    /** Moves currently visible artist cards to the front of the fetch queue. */
    fun prioritizeArtistPictures(keys: List<String>) = artistPictureManager.prioritize(keys)

    /** Retries artist picture jobs that previously hit network errors. */
    fun retryArtistPictures() {
        artistPictureManager.retryFailed(currentArtistSources())
    }

    /** Drops every auto-fetched artist picture and starts a fresh lookup for all known artists. */
    fun refreshArtistPictures() = artistPictureManager.refreshAll()

    /** Stores [uri]'s image as the artist's custom picture (20 MiB cap, decoded/cropped by Rust). */
    fun setCustomArtistPicture(key: String, uri: Uri) {
        viewModelScope.launch {
            try {
                val bytes = withContext(Dispatchers.IO) { readPickedImage(uri, MAX_ARTIST_PICTURE_BYTES) }
                artistPictureManager.setCustomPicture(key, bytes)
                    .onFailure { reportArtistPictureFailure(it, "Could not set artist picture") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportArtistPictureFailure(e, "Could not set artist picture")
            }
        }
    }

    /** Removes the artist's custom picture: falls back to the auto-fetched one or fetches a fresh one. */
    fun resetCustomArtistPicture(key: String, artistName: String) {
        viewModelScope.launch {
            artistPictureManager.resetCustomPicture(key, artistName)
                .onFailure { reportArtistPictureFailure(it, "Could not reset artist picture") }
        }
    }

    /** Clears a shown custom-picture failure notice. */
    fun dismissArtistPictureNotice() {
        _artistPictureNotice.value = null
    }

    /** Every track id of the artist, across albums, in artist-page order (one FFI call). */
    suspend fun getArtistTrackIds(name: String): List<String> = withContext(Dispatchers.IO) {
        engine.getArtistTrackIds(name)
    }

    /** The artist page to open for a track (album credit first, then track credit), if any. */
    suspend fun resolveArtistForTrack(trackId: String): ArtistLinkInfo? = withContext(Dispatchers.IO) {
        engine.resolveArtistForTrack(trackId)
    }

    /** One serialized settings-only write: no library reload and no list re-sort. */
    private fun mutateSettings(failure: String, write: (AzuroseEngine) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                stateLock.withLock {
                    write(engine)
                    reloadSettingsNow()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportFailure(e, failure)
            }
        }
    }

    /** One serialized write that changes the library, followed by a full snapshot reload. */
    private fun mutateLibrary(failure: String, write: (AzuroseEngine) -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                stateLock.withLock {
                    write(engine)
                    reloadNow()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportFailure(e, failure)
            }
        }
    }

    private fun reportArtistPictureFailure(e: Throwable, fallback: String) {
        _artistPictureNotice.value = e.message?.takeIf { it.isNotBlank() } ?: fallback
    }

    private fun readPickedImage(uri: Uri, maxBytes: Int): ByteArray {
        val stream = getApplication<Application>().contentResolver.openInputStream(uri)
            ?: error("Could not open the selected image")
        return stream.use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                total += n
                if (total > maxBytes) error("Image is larger than 20 MB")
                out.write(buf, 0, n)
            }
            out.toByteArray()
        }
    }

    /** Removes whole albums, then refreshes the grid and the play queue. [onDone] gets the count. */
    fun deleteAlbums(keys: List<String>, onDone: (Int) -> Unit = {}) {
        viewModelScope.launch {
            val removed = try {
                withContext(Dispatchers.IO) {
                    stateLock.withLock { engine.deleteAlbums(keys).toInt().also { reloadNow() } }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportFailure(e, "Could not remove the albums")
                0
            }
            playback.syncLibrary()
            onDone(removed)
        }
    }

    /** Re-reads settings and library; the caller holds [stateLock] (or is a lone writer). */
    private fun reloadNow() {
        val s = engine.loadSettings()
        _settings.value = s
        artistPictureManager.updateSources(ArtistSources.fromSettings(s, builtinFanartKey))
        val snapshot = engine.loadLibrarySnapshot(s.librarySort)
        _library.value = snapshot
        _libraryRevision.value += 1
        artistPictureManager.pruneKnownArtists(snapshot.artists.mapTo(HashSet()) { it.pictureKey })
    }

    /** Re-reads only settings (and propagates artist source changes); no library list re-sort. */
    private fun reloadSettingsNow() {
        val s = engine.loadSettings()
        _settings.value = s
        artistPictureManager.updateSources(ArtistSources.fromSettings(s, builtinFanartKey))
    }

    /** Stops the running scan: cancels the coroutine (during the Kotlin-side walk) and the Rust scan. */
    fun cancelScan() {
        scanJob?.cancel()
        engine.cancelScan()
    }

    private fun startScan(resyncCovers: Boolean = false, beforeScan: (() -> Unit)?) {
        if (scanJob?.isActive == true) return
        _scan.value = ScanUi.Running("discovering", 0u, 0u)
        scanJob = viewModelScope.launch {
            _scan.value = try {
                if (beforeScan != null) withContext(Dispatchers.IO) { stateLock.withLock { beforeScan() } }
                val summary = scanner.scan(resyncCovers = resyncCovers) { e ->
                    _scan.value = ScanUi.Running(e.phase, e.scanned, e.total)
                }
                ScanUi.Done(summary)
            } catch (e: CancellationException) {
                _scan.value = ScanUi.Idle
                throw e
            } catch (e: Exception) {
                ScanUi.Failed(e.message ?: "Scan failed")
            }
            reload()
            _collectionsRefreshTick.value += 1 // post-scan remap may update saved favorites/playlists
            playback.syncLibrary() // vanished tracks leave the play queue
            if (_scan.value is ScanUi.Done && _settings.value?.autoReplayGain == true) {
                scanReplayGain(forceAll = false, silentIfUpToDate = true)
            }
        }
    }

    /** Exports collections, stats, settings and playlist covers into [uri] inside `viewModelScope`. */
    fun exportBackup(uri: Uri) {
        if (backupJob?.isActive == true) return
        _backupUi.value = BackupUi.Busy
        backupJob = viewModelScope.launch {
            _backupUi.value = try {
                val coverCount = withContext(Dispatchers.IO) {
                    val bundle = engine.exportBackup()
                    // "wt": a plain "w" may leave the tail of a larger file it overwrites (a corrupt ZIP).
                    getApplication<Application>().contentResolver.openOutputStream(uri, "wt")?.use {
                        BackupArchive.writeZip(it, bundle)
                    } ?: error("Could not write the backup file")
                    bundle.playlistCovers.size
                }
                val coverWord = if (coverCount == 1) "cover file" else "cover files"
                BackupUi.Done(
                    if (coverCount > 0) "Exported backup ZIP ($coverCount $coverWord)" else "Exported backup ZIP",
                )
            } catch (e: CancellationException) {
                _backupUi.value = BackupUi.Idle
                throw e
            } catch (e: Exception) {
                BackupUi.Failed(e.message?.takeIf { it.isNotBlank() } ?: "Export failed")
            }
        }
    }

    /**
     * Reads and inspects a backup ZIP before confirming a destructive Replace import, surfacing
     * counts and single-playlist export warnings without re-reading the document twice.
     */
    fun inspectBackupForReplace(uri: Uri) {
        if (backupJob?.isActive == true) return
        _backupUi.value = BackupUi.Busy
        backupJob = viewModelScope.launch {
            try {
                val pending = withContext(Dispatchers.IO) {
                    val bundle = readBackupZip(uri)
                    val preview = engine.inspectBackupBundle(bundle)
                    PendingBackupImport(uri, bundle, preview)
                }
                _backupUi.value = BackupUi.Idle
                _pendingReplace.value = pending
            } catch (e: CancellationException) {
                _backupUi.value = BackupUi.Idle
                throw e
            } catch (e: Exception) {
                _backupUi.value = BackupUi.Failed(e.message?.takeIf { it.isNotBlank() } ?: "Import failed")
            }
        }
    }

    fun dismissPendingReplace() {
        _pendingReplace.value = null
    }

    fun confirmPendingImport(replace: Boolean, sourceRoot: String?) {
        val pending = _pendingReplace.value ?: return
        _pendingReplace.value = null
        applyBackupBundle(replace, sourceRoot) { pending.bundle }
    }

    /**
     * Imports a backup ZIP inside `viewModelScope`, refreshing library, collections and playback
     * even if the user rotates or switches tabs mid-operation.
     */
    fun importBackup(uri: Uri, replace: Boolean, sourceRoot: String?) =
        applyBackupBundle(replace, sourceRoot) { withContext(Dispatchers.IO) { readBackupZip(uri) } }

    /** Runs one import job: [bundle] supplies the archive, then it is applied and everything refreshed. */
    private fun applyBackupBundle(replace: Boolean, sourceRoot: String?, bundle: suspend () -> BackupBundleDto) {
        if (backupJob?.isActive == true) return
        _backupUi.value = BackupUi.Busy
        val rootHint = sourceRoot?.trim()?.ifEmpty { null }
        backupJob = viewModelScope.launch {
            try {
                applyBundleSuspend(bundle(), replace, rootHint)
            } catch (e: CancellationException) {
                _backupUi.value = BackupUi.Idle
                throw e
            } catch (e: Exception) {
                _backupUi.value = BackupUi.Failed(e.message?.takeIf { it.isNotBlank() } ?: "Import failed")
            }
        }
    }

    private fun readBackupZip(uri: Uri): BackupBundleDto = BackupArchive.readZip {
        getApplication<Application>().contentResolver.openInputStream(uri)
            ?: error("Could not open the selected archive")
    }

    private suspend fun applyBundleSuspend(bundle: BackupBundleDto, replace: Boolean, rootHint: String?) {
        val r = withContext(Dispatchers.IO) {
            stateLock.withLock { engine.importBackup(bundle, replace, rootHint) }
        }
        withContext(Dispatchers.IO) { stateLock.withLock { reloadNow() } }
        _collectionsRefreshTick.value += 1
        playback.refreshFx()
        playback.syncLibrary()
        _backupUi.value = BackupUi.Done(
            "Imported · ${r.playlistCount} playlists · ${r.likedCount} liked · ${r.statsTrackCount} stats · " +
                (if (r.listensInBackup > 0u) "${r.listensAdded} new listens · " else "") +
                "${r.tracksRemapped} remapped, ${r.tracksExact} exact, ${r.tracksUnmatched} unmatched",
        )
    }

    // ---- online metadata fetch & EBU R128 ReplayGain scanner ----------------------------------

    fun cancelFetch() {
        fetchJob?.cancel()
        fetchJob = null
        if (_fetchUi.value is FetchUi.Running) _fetchUi.value = FetchUi.Idle
    }

    /** Batch-fetches lyrics from the enabled providers for tracks lacking lyrics. */
    fun fetchMissingLyrics() {
        if (fetchJob?.isActive == true) return
        val providers = _settings.value?.let { LyricsProviders.fromSettings(it) } ?: LyricsProviders()
        if (!providers.anyEnabled) {
            _fetchUi.value = FetchUi.Failed("Lyrics", "Enable at least one lyrics provider in Settings")
            return
        }
        val app = getApplication<Application>()
        _fetchUi.value = FetchUi.Running("Lyrics", 0, 0, 0, "Inspecting library…")
        fetchJob = viewModelScope.launch {
            try {
                val allTracks = withContext(Dispatchers.IO) { engine.allTracks() }
                val opener = ContentResolverOpener(app.contentResolver)
                val missing = withContext(Dispatchers.IO) {
                    allTracks.filter { t ->
                        ensureActive()
                        runCatching { engine.lyrics(t.id, opener)?.lines?.isNotEmpty() == true }.getOrDefault(false).not()
                    }
                }
                if (missing.isEmpty()) {
                    _fetchUi.value = FetchUi.Done("Lyrics", "All ${allTracks.size} tracks already have lyrics")
                    return@launch
                }
                var found = 0
                for ((idx, track) in missing.withIndex()) {
                    ensureActive()
                    _fetchUi.value = FetchUi.Running("Lyrics", idx, missing.size, found, track.title)
                    val best = OnlineLyricsLookup.fetchBest(LyricQuery.fromTrack(track), providers)
                    if (best != null) {
                        val saved = withContext(Dispatchers.IO) {
                            runCatching { engine.saveTrackLyrics(track.id, best.text) != null }.getOrDefault(false)
                        }
                        if (saved) found++
                    }
                }
                _fetchUi.value = FetchUi.Done("Lyrics", "Lyrics · $found/${missing.size} fetched and cached")
            } catch (e: CancellationException) {
                _fetchUi.value = FetchUi.Idle
                throw e
            } catch (e: Exception) {
                _fetchUi.value = FetchUi.Failed("Lyrics", e.message?.takeIf { it.isNotBlank() } ?: "Lyrics fetch failed")
            }
        }
    }

    /** Batch-fetches covers from iTunes / Deezer / MusicBrainz for albums missing artwork. */
    fun fetchMissingCovers() {
        if (fetchJob?.isActive == true) return
        val app = getApplication<Application>()
        _fetchUi.value = FetchUi.Running("Covers", 0, 0, 0, "Inspecting albums…")
        fetchJob = viewModelScope.launch {
            try {
                val missingAlbums = withContext(Dispatchers.IO) {
                    engine.loadLibrarySnapshot("album").albums.filter { it.thumbPath == null && it.fullPath == null }
                }
                if (missingAlbums.isEmpty()) {
                    _fetchUi.value = FetchUi.Done("Covers", "All albums already have covers")
                    return@launch
                }
                val s = _settings.value
                val providers = ArtworkProviders(
                    itunes = s?.artworkItunes ?: true,
                    deezer = s?.artworkDeezer ?: true,
                    musicbrainz = s?.artworkMusicbrainz ?: true,
                )
                var found = 0
                for ((idx, album) in missingAlbums.withIndex()) {
                    ensureActive()
                    _fetchUi.value = FetchUi.Running("Covers", idx, missingAlbums.size, found, album.name)
                    val firstTitle = withContext(Dispatchers.IO) {
                        runCatching { engine.getAlbumDetail(album.key)?.tracks?.firstOrNull()?.title }.getOrNull().orEmpty()
                    }
                    val file = OnlineArtworkLookup.fetchBestToFile(
                        ArtworkQuery(
                            album = album.name,
                            artist = album.artist,
                            trackTitle = firstTitle,
                            year = album.year,
                            providers = providers,
                        ),
                        app.cacheDir,
                    )
                    if (file != null) {
                        val applied = withContext(Dispatchers.IO) {
                            try {
                                stateLock.withLock {
                                    engine.applyAlbumCover(album.key, file.absolutePath) != null
                                }
                            } finally {
                                file.delete()
                            }
                        }
                        if (applied) found++
                    }
                }
                if (found > 0) reload()
                _fetchUi.value = FetchUi.Done("Covers", "Covers · $found/${missingAlbums.size} albums updated")
            } catch (e: CancellationException) {
                _fetchUi.value = FetchUi.Idle
                throw e
            } catch (e: Exception) {
                _fetchUi.value = FetchUi.Failed("Covers", e.message?.takeIf { it.isNotBlank() } ?: "Cover fetch failed")
            }
        }
    }

    /**
     * Scans tracks with our in-process EBU R128 analyzer (`-18.0 LUFS` ReplayGain 2.0) and saves
     * per-track + pooled album gain/peak directly into `library.json`.
     */
    fun scanReplayGain(forceAll: Boolean = false, silentIfUpToDate: Boolean = false) {
        if (fetchJob?.isActive == true) return
        val app = getApplication<Application>()
        if (!silentIfUpToDate) {
            _fetchUi.value = FetchUi.Running("ReplayGain", 0, 0, 0, "Collecting tracks…")
        }
        fetchJob = viewModelScope.launch {
            try {
                val allTracks = withContext(Dispatchers.IO) { engine.allTracks() }
                val targets = if (forceAll) {
                    allTracks
                } else {
                    allTracks.filter { it.replayGainTrackDb == null || it.replayGainAlbumDb == null }
                }
                if (targets.isEmpty()) {
                    if (!silentIfUpToDate) {
                        _fetchUi.value = FetchUi.Done("ReplayGain", "All ${allTracks.size} tracks already have ReplayGain")
                    }
                    return@launch
                }
                val rgScanner = ReplayGainScanner(app, engine)
                val summary = rgScanner.scanTracks(targets) { done, total, current ->
                    _fetchUi.value = FetchUi.Running("ReplayGain", done, total, done, current)
                }
                reload()
                playback.syncLibrary()
                playback.refreshFx()
                val skippedText = if (summary.skipped > 0) " (${summary.skipped} skipped)" else ""
                _fetchUi.value = FetchUi.Done(
                    "ReplayGain",
                    "ReplayGain · ${summary.scanned} tracks · ${summary.albums} albums$skippedText",
                )
            } catch (e: CancellationException) {
                _fetchUi.value = FetchUi.Idle
                throw e
            } catch (e: Exception) {
                _fetchUi.value = FetchUi.Failed("ReplayGain", e.message?.takeIf { it.isNotBlank() } ?: "ReplayGain scan failed")
            }
        }
    }

    /** Scans EBU R128 ReplayGain for a single album (called from AlbumDetailScreen). */
    fun scanAlbumReplayGain(albumKey: String, onDone: (String) -> Unit = {}) {
        if (fetchJob?.isActive == true) {
            onDone("Another fetch or scan task is already running")
            return
        }
        val app = getApplication<Application>()
        _fetchUi.value = FetchUi.Running("ReplayGain", 0, 0, 0, albumKey)
        fetchJob = viewModelScope.launch {
            try {
                val tracks = withContext(Dispatchers.IO) {
                    engine.getAlbumDetail(albumKey)?.tracks.orEmpty()
                }
                if (tracks.isEmpty()) {
                    _fetchUi.value = FetchUi.Idle
                    onDone("No tracks to scan")
                    return@launch
                }
                val rgScanner = ReplayGainScanner(app, engine)
                val summary = rgScanner.scanTracks(tracks) { done, total, current ->
                    _fetchUi.value = FetchUi.Running("ReplayGain", done, total, done, current)
                }
                reload()
                playback.syncLibrary()
                playback.refreshFx()
                val notice = "ReplayGain scanned (${summary.scanned}/${tracks.size} tracks)"
                _fetchUi.value = FetchUi.Done("ReplayGain", notice)
                onDone(notice)
            } catch (e: CancellationException) {
                _fetchUi.value = FetchUi.Idle
                throw e
            } catch (e: Exception) {
                val notice = e.message?.takeIf { it.isNotBlank() } ?: "ReplayGain scan failed"
                _fetchUi.value = FetchUi.Failed("ReplayGain", notice)
                onDone(notice)
            }
        }
    }

    // ---- audio settings (the service re-reads them on REFRESH_FX) -----------------------------

    fun setPeq(
        enabled: Boolean,
        preampDb: Double,
        autoPreamp: Boolean,
        activeProfile: String,
        bands: List<uniffi.azurose_ffi.PeqBandDto>,
    ) = changeAudio {
        engine.setPeq(enabled, preampDb, autoPreamp, activeProfile, bands)
    }

    fun saveAndApplyPeqProfile(
        name: String,
        profilePreampDb: Double,
        enabled: Boolean,
        activePreampDb: Double,
        autoPreamp: Boolean,
        bands: List<uniffi.azurose_ffi.PeqBandDto>,
        onError: ((String) -> Unit)? = null,
    ) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                stateLock.withLock {
                    engine.savePeqProfile(name, profilePreampDb, bands)
                    engine.setPeq(enabled, activePreampDb, autoPreamp, name, bands)
                    reloadSettingsNow()
                }
                playback.refreshFx()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: "Could not save PEQ profile"
                withContext(Dispatchers.Main) { onError?.invoke(msg) }
                reportFailure(e, msg)
            }
        }
    }

    fun deletePeqProfile(name: String) = changeAudio {
        engine.deletePeqProfile(name)
    }

    fun setReplayGain(mode: String) = changeAudio { engine.setReplayGain(mode) }

    fun setCrossfadeSeconds(seconds: Int) = changeAudio { engine.setCrossfadeSeconds(seconds) }

    fun setUsbBitPerfect(enabled: Boolean) = changeAudio { engine.setUsbBitPerfect(enabled) }

    fun setUsbDsdMode(mode: String) = changeAudio { engine.setUsbDsdMode(mode) }

    fun setUsbWarmupMs(ms: Int) = changeAudio { engine.setUsbWarmupMs(ms) }

    fun setUsbKeepAlive(enabled: Boolean) = changeAudio { engine.setUsbKeepAlive(enabled) }

    private fun changeAudio(write: () -> Unit) {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                stateLock.withLock {
                    write()
                    reloadSettingsNow()
                }
                playback.refreshFx()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportFailure(e, "Could not save the audio setting")
            }
        }
    }

    override fun onCleared() {
        playback.release()
        engine.cancelScan()
    }

    private fun <T> autoClear(flow: MutableStateFlow<T>, afterMs: Long, idle: T, finished: (T) -> Boolean) {
        viewModelScope.launch {
            flow.collectLatest { state ->
                if (finished(state)) {
                    delay(afterMs)
                    flow.compareAndSet(state, idle)
                }
            }
        }
    }

    /** Hides the last scan's result now (the user closed it). A running scan is left alone. */
    fun dismissScanResult() {
        val s = _scan.value
        if (s is ScanUi.Done || s is ScanUi.Failed) _scan.compareAndSet(s, ScanUi.Idle)
    }

    companion object {
        private val startupSweepDone = AtomicBoolean(false)
        private val startupScanClaimed = AtomicBoolean(false)

        /** True exactly once per process: "scan on startup" means app start, not every new Activity. */
        fun claimStartupScan(): Boolean = startupScanClaimed.compareAndSet(false, true)

        private const val SCAN_RESULT_MS = 10_000L
        private const val NOTICE_MS = 5_000L
        private const val PALETTE_CACHE_SIZE = 64
        private const val MAX_ARTIST_PICTURE_BYTES = 20 * 1024 * 1024
    }
}
