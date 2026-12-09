package dev.okarin.azurose

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.okarin.azurose.storage.ArtworkProviders
import dev.okarin.azurose.storage.ListenArtCache
import dev.okarin.azurose.storage.ListenImportFiles
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.azurose_ffi.ListenImportFile
import uniffi.azurose_ffi.ListenSourceDto
import uniffi.azurose_ffi.ListensInfoDto
import uniffi.azurose_ffi.RecapPeriodDto
import uniffi.azurose_ffi.RecapSummaryDto
import uniffi.azurose_ffi.SettingsSnapshot

/** Which part of the Stats screen is shown. */
enum class StatsSection(val label: String) {
    Overview("Overview"),
    Tracks("Tracks"),
    Artists("Artists"),
    Albums("Albums"),
    History("History"),
}

/** State of an import / export / clear on the Stats screen. */
sealed interface ListensTaskUi {
    data object Idle : ListensTaskUi
    data class Busy(val message: String) : ListensTaskUi
    data class Done(val message: String, val details: List<String> = emptyList()) : ListensTaskUi
    data class Failed(val message: String) : ListensTaskUi
}

/** A recap on screen: the monthly card or the yearly story, with its summary once computed. */
data class RecapUi(val period: RecapPeriodDto, val summary: RecapSummaryDto?, val auto: Boolean) {
    val isStory: Boolean get() = period is RecapPeriodDto.Year
}

/**
 * Listening history, the Stats screen and the recaps. Every engine call is one coarse FFI call on
 * [Dispatchers.IO]; the summary of the selected period is kept across rotation.
 */
class StatsViewModel(app: Application) : AndroidViewModel(app) {
    private val engine = (app as AzuroseApp).engine

    private val _period = MutableStateFlow<RecapPeriodDto>(RecapPeriodDto.Last4Weeks)
    val period: StateFlow<RecapPeriodDto> = _period

    private val _section = MutableStateFlow(StatsSection.Overview)
    val section: StateFlow<StatsSection> = _section

    private val _summary = MutableStateFlow<RecapSummaryDto?>(null)
    val summary: StateFlow<RecapSummaryDto?> = _summary

    private val _info = MutableStateFlow<ListensInfoDto?>(null)
    val info: StateFlow<ListensInfoDto?> = _info

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading

    private val _task = MutableStateFlow<ListensTaskUi>(ListensTaskUi.Idle)
    val task: StateFlow<ListensTaskUi> = _task

    private val _recap = MutableStateFlow<RecapUi?>(null)
    val recap: StateFlow<RecapUi?> = _recap

    /** Covers of history items that are not in the library. */
    val art = ListenArtCache(File(app.filesDir, "listen_art"), viewModelScope)
    val artPaths: StateFlow<Map<String, String>> get() = art.paths

    /** `[year, month]` of today, local calendar (from Rust, like the period bounds). */
    private val _today = MutableStateFlow(
        java.util.Calendar.getInstance().let { it.get(java.util.Calendar.YEAR) to (it.get(java.util.Calendar.MONTH) + 1) },
    )
    val today: StateFlow<Pair<Int, Int>> = _today

    private val loadLock = Mutex()
    private var loadedRevision = ULong.MAX_VALUE
    private var loadedPeriod: RecapPeriodDto? = null
    private var taskJob: Job? = null
    /** A due recap is announced once per process; the user can still open it from Stats. */
    private var announced: RecapPeriodDto? = null

    init {
        art.warmUp()
    }

    fun setPeriod(p: RecapPeriodDto) {
        if (_period.value == p) return
        _period.value = p
        refresh()
    }

    fun setSection(s: StatsSection) {
        _section.value = s
    }

    /** Re-reads the history info and recomputes the summary when the period or history changed. */
    fun refresh(force: Boolean = false) {
        viewModelScope.launch {
            loadLock.withLock {
                try {
                    val period = _period.value
                    val (info, day) = withContext(Dispatchers.IO) {
                        engine.listensInfo() to engine.listensToday().takeIf { it.size == 2 }?.let { it[0] to it[1] }
                    }
                    if (day != null) _today.value = day
                    _info.value = info
                    if (!force && info.revision == loadedRevision && period == loadedPeriod && _summary.value != null) return@withLock
                    _loading.value = true
                    val s = withContext(Dispatchers.IO) { engine.listensRecap(period) }
                    loadedRevision = info.revision
                    loadedPeriod = period
                    // The period may have changed meanwhile; the next refresh shows that one.
                    if (_period.value == period) _summary.value = s
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    _task.value = ListensTaskUi.Failed(e.message ?: "Could not load listening stats")
                } finally {
                    _loading.value = false
                }
            }
        }
    }

    /** Looks up covers for the given history items that are neither in the library nor cached. */
    fun requestArt(items: List<ListenArtCache.Request>, settings: SettingsSnapshot?) {
        val s = settings ?: return
        art.request(items, ArtworkProviders(s.artworkItunes, s.artworkDeezer, s.artworkMusicbrainz))
    }

    // ---- data tools ---------------------------------------------------------------------------

    fun import(uris: List<Uri>) {
        if (uris.isEmpty() || taskJob?.isActive == true) return
        _task.value = ListensTaskUi.Busy("Reading files…")
        val app = getApplication<Application>()
        taskJob = viewModelScope.launch {
            val dir = File(app.cacheDir, "listen-import")
            try {
                val staged = withContext(Dispatchers.IO) { ListenImportFiles.stage(app, uris, dir) }
                if (staged.files.isEmpty()) {
                    val why = staged.errors.firstOrNull()?.let { "${it.first}: ${it.second}" } ?: "No history files found"
                    _task.value = ListensTaskUi.Failed(why)
                    return@launch
                }
                _task.value = ListensTaskUi.Busy("Importing ${staged.files.size} ${if (staged.files.size == 1) "file" else "files"}…")
                val r = withContext(Dispatchers.IO) {
                    engine.listensImport(staged.files.map { ListenImportFile(it.label, it.file.absolutePath) })
                }
                val fromArchive = staged.files.filter { it.fromArchive }.mapTo(HashSet()) { it.label }
                val details = ArrayList<String>()
                staged.errors.forEach { (name, why) -> details += "$name · $why" }
                var otherArchiveFiles = 0
                for (f in r.files) {
                    when {
                        f.format != null -> details += "${f.name} · ${f.format} · ${f.listens} listens" +
                            if (f.skipped > 0u) ", ${f.skipped} skipped" else ""
                        // Archives hold many unrelated JSON files (account data, playlists).
                        f.name in fromArchive -> otherArchiveFiles++
                        else -> details += "${f.name} · ${f.error ?: "not recognised"}"
                    }
                }
                if (otherArchiveFiles > 0) details += "$otherArchiveFiles other files in the archive skipped"
                _task.value = when {
                    r.discarded -> ListensTaskUi.Failed("Import discarded: the history was cleared meanwhile")
                    r.files.none { it.format != null } -> ListensTaskUi.Failed("No listening history recognised")
                    else -> ListensTaskUi.Done(
                        "Imported · ${r.added} added, ${r.duplicates} duplicates, ${r.matched} matched to the library",
                        details,
                    )
                }
                refresh()
                checkRecapDue()
            } catch (e: CancellationException) {
                _task.value = ListensTaskUi.Idle
                throw e
            } catch (e: Exception) {
                _task.value = ListensTaskUi.Failed(e.message ?: "Import failed")
            } finally {
                withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) { dir.deleteRecursively() }
            }
        }
    }

    fun export(uri: Uri, csv: Boolean) {
        if (taskJob?.isActive == true) return
        _task.value = ListensTaskUi.Busy("Exporting…")
        val app = getApplication<Application>()
        taskJob = viewModelScope.launch {
            val tmp = File(app.cacheDir, "listens-export.tmp")
            try {
                val n = withContext(Dispatchers.IO) {
                    val count = engine.listensExport(tmp.absolutePath, csv)
                    app.contentResolver.openOutputStream(uri, "wt")?.use { out ->
                        tmp.inputStream().use { it.copyTo(out) }
                    } ?: error("Could not write the file")
                    count
                }
                _task.value = ListensTaskUi.Done("Exported · $n listens")
            } catch (e: CancellationException) {
                _task.value = ListensTaskUi.Idle
                throw e
            } catch (e: Exception) {
                _task.value = ListensTaskUi.Failed(e.message ?: "Export failed")
            } finally {
                withContext(Dispatchers.IO + kotlinx.coroutines.NonCancellable) { tmp.delete() }
            }
        }
    }

    /** Deletes the whole history (`null`) or what was imported from [source]. */
    fun clear(source: ListenSourceDto?) {
        if (taskJob?.isActive == true) return
        _task.value = ListensTaskUi.Busy("Clearing…")
        taskJob = viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) { engine.listensClear(source) }
                _task.value = ListensTaskUi.Done(
                    if (source == null) "History cleared" else "Removed listens from ${sourceLabel(source)}",
                )
                announced = null
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _task.value = ListensTaskUi.Failed(e.message ?: "Could not clear the history")
            }
        }
    }

    fun dismissTask() {
        if (_task.value !is ListensTaskUi.Busy) _task.value = ListensTaskUi.Idle
    }

    // ---- recaps -------------------------------------------------------------------------------

    /** Opens the recap that is due, if any (app start / resume). Each one is announced once. */
    fun checkRecapDue() {
        if (_recap.value != null) return
        viewModelScope.launch {
            val due = runCatching { withContext(Dispatchers.IO) { engine.listensRecapDue() } }.getOrNull() ?: return@launch
            if (due == announced || _recap.value != null) return@launch
            announced = due
            openRecap(due, auto = true)
        }
    }

    fun openRecap(period: RecapPeriodDto, auto: Boolean = false) {
        _recap.value = RecapUi(period, null, auto)
        viewModelScope.launch {
            val s = runCatching { withContext(Dispatchers.IO) { engine.listensRecap(period) } }.getOrNull()
            if (_recap.value?.period == period) {
                if (s == null) _recap.value = null else _recap.value = RecapUi(period, s, auto)
            }
        }
    }

    /** Closes the recap; a finished month/year is then not offered again. */
    fun closeRecap() {
        val r = _recap.value ?: return
        _recap.value = null
        viewModelScope.launch(Dispatchers.IO) { runCatching { engine.listensMarkRecapSeen(r.period) } }
    }

    companion object {
        fun sourceLabel(s: ListenSourceDto): String = when (s) {
            ListenSourceDto.LOCAL -> "Azurose"
            ListenSourceDto.SPOTIFY -> "Spotify"
            ListenSourceDto.APPLE_MUSIC -> "Apple Music"
            ListenSourceDto.LAST_FM -> "Last.fm"
            ListenSourceDto.LISTEN_BRAINZ -> "ListenBrainz"
            ListenSourceDto.YOU_TUBE_MUSIC -> "YouTube Music"
        }
    }
}
