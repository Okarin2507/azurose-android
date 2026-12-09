package dev.okarin.azurose.storage

import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import uniffi.azurose_ffi.ArtistInfo
import uniffi.azurose_ffi.artistPictureRecentMisses
import uniffi.azurose_ffi.artistPictureState
import uniffi.azurose_ffi.artistPictureStates
import uniffi.azurose_ffi.clearArtistPictureMisses
import uniffi.azurose_ffi.clearArtistPictures
import uniffi.azurose_ffi.recordArtistPictureMisses
import uniffi.azurose_ffi.removeCustomArtistPicture
import uniffi.azurose_ffi.saveArtistPicture
import uniffi.azurose_ffi.saveCustomArtistPicture

/**
 * Fetches and caches artist pictures from the enabled services (mirrors Linux `artist_art.rs`):
 * - Checks disk via the batched [artistPictureStates] off the UI thread.
 * - Skips artists with a recent miss ([artistPictureRecentMisses], 30-day retry) and records new
 *   misses in batches (`recordArtistPictureMisses`, one `misses.json` write for up to 16 artists).
 * - Runs up to [WORKERS] concurrent coroutines draining a shared queue where on-screen and
 *   currently opened artists are moved to the front.
 * - Three consecutive network errors stop the queue until [retryFailed] is called (e.g. tapping
 *   the Artists tab again or enabling a service).
 * - Widening the enabled sources or entering a new key clears misses, bumps [epoch], and re-queries
 *   every known artist that still has no picture.
 * - User-customized pictures (`c_*.jpg`) are never overwritten by an auto-fetch, a source change or
 *   [refreshAll].
 */
class ArtistPictureManager(private val scope: CoroutineScope) {
    private data class JobItem(val key: String, val name: String)

    private data class PendingPath(val path: String, val clearEpoch: Long)

    private val lock = Any()
    private val knownArtists = LinkedHashMap<String, String>()
    private val checkedKeys = HashSet<String>()
    private val diskCheckedKeys = HashSet<String>()
    private val queue = ArrayDeque<JobItem>()
    private val queuedKeys = HashSet<String>()
    private val inFlightKeys = HashSet<String>()
    private val retryJobs = LinkedHashMap<String, String>()
    private var activeWorkers = 0

    private val epoch = AtomicLong(0L)

    /** Never call a fetched picture "current" after a [refreshAll] that started before it finished. */
    private var clearEpoch = 0L

    private var currentSources = ArtistSources()
    private var initializedSources = false

    private val _paths = MutableStateFlow<Map<String, String>>(emptyMap())
    /** Resolved `pictureKey -> absolute file path` for artists whose picture is on disk. */
    val paths: StateFlow<Map<String, String>> = _paths

    private val _customKeys = MutableStateFlow<Set<String>>(emptySet())
    /** Keys whose picture the user picked (`c_*.jpg`); never overwritten by auto-fetching. */
    val customKeys: StateFlow<Set<String>> = _customKeys

    /** Monotonic per-key sequence for explicit custom set/reset so concurrent disk probes never overwrite them. */
    private var customSeq = 0L
    private val customKeySeq = HashMap<String, Long>()

    /** Picture publications wait for quiescence so a bulk load copies the map once, not per artist. */
    private val pendingPaths = LinkedHashMap<String, PendingPath>()
    private var pathsFlushScheduled = false

    /** Misses collected before one `misses.json` write; the epoch drops results from widened sources. */
    private val pendingMisses = LinkedHashMap<String, Long>()
    private var missFlushScheduled = false
    private val missWriteMutex = Mutex()

    /**
     * Applies updated artist-picture sources from Settings synchronously (so a fast second update
     * can never overwrite a newer one), then — only when the new sources widen what can be
     * queried — clears misses and re-enqueues every known non-custom artist without a picture.
     */
    fun updateSources(sources: ArtistSources) {
        val widened = synchronized(lock) {
            val prev = currentSources
            val wasInit = initializedSources
            currentSources = sources
            initializedSources = true
            when {
                !wasInit -> false
                sources.widens(prev) -> {
                    epoch.incrementAndGet()
                    pendingMisses.clear()
                    retryJobs.clear()
                    true
                }
                !sources.anyReady() -> {
                    drainQueueToRetryLocked()
                    false
                }
                else -> false
            }
        }
        if (!widened) return
        scope.launch(Dispatchers.IO) {
            missWriteMutex.withLock { runCatching { clearArtistPictureMisses() } }
            synchronized(lock) {
                val customs = _customKeys.value
                val found = _paths.value.keys
                for ((key, name) in knownArtists) {
                    if (LookupNormalize.isGenericArtist(name)) continue
                    if (key in customs || key in found) continue
                    if (key !in queuedKeys && key !in inFlightKeys) {
                        queue.addLast(JobItem(key, name))
                        queuedKeys += key
                    }
                }
            }
            startWorkersIfNeeded()
        }
    }

    /** Ensures disk check + background fetch for [artists], prioritizing [prioritizeKeys] first. */
    fun ensureArtists(
        artists: List<ArtistInfo>,
        sources: ArtistSources,
        prioritizeKeys: List<String> = emptyList(),
    ) {
        if (artists.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            val unchecked = synchronized(lock) {
                if (!initializedSources) {
                    currentSources = sources
                    initializedSources = true
                }
                val out = ArrayList<JobItem>()
                for (a in artists) {
                    knownArtists[a.pictureKey] = a.name
                    if (checkedKeys.add(a.pictureKey)) {
                        out += JobItem(a.pictureKey, a.name)
                    }
                }
                out
            }
            if (unchecked.isNotEmpty()) {
                checkAndEnqueue(unchecked)
            }
            if (prioritizeKeys.isNotEmpty()) {
                prioritizeNow(prioritizeKeys)
            }
            startWorkersIfNeeded()
        }
    }

    /** Ensures a single artist (e.g. an opened artist detail page) is checked and fetched first. */
    fun ensureArtist(key: String, name: String, sources: ArtistSources) {
        scope.launch(Dispatchers.IO) {
            val needCheck = synchronized(lock) {
                if (!initializedSources) {
                    currentSources = sources
                    initializedSources = true
                }
                knownArtists[key] = name
                checkedKeys.add(key)
            }
            if (needCheck) {
                checkAndEnqueue(listOf(JobItem(key, name)))
            } else {
                synchronized(lock) {
                    val waiting = retryJobs.remove(key)
                    if (waiting != null && currentSources.anyReady() && key !in queuedKeys && key !in inFlightKeys) {
                        queue.addFirst(JobItem(key, waiting))
                        queuedKeys += key
                    }
                }
            }
            prioritizeNow(listOf(key))
            startWorkersIfNeeded()
        }
    }

    /** Moves [keys] to the front of the pending queue in order (visible rows go first). */
    fun prioritize(keys: List<String>) {
        if (keys.isEmpty()) return
        scope.launch(Dispatchers.IO) {
            prioritizeNow(keys)
        }
    }

    /** Moves any previously failed / deferred jobs back into the queue and restarts workers. */
    fun retryFailed(sources: ArtistSources) {
        scope.launch(Dispatchers.IO) {
            val ready = synchronized(lock) {
                if (!initializedSources) {
                    currentSources = sources
                    initializedSources = true
                }
                if (!currentSources.anyReady()) {
                    false
                } else {
                    for ((key, name) in retryJobs) {
                        if (key !in queuedKeys && key !in inFlightKeys && key !in _paths.value && key !in _customKeys.value) {
                            queue.addLast(JobItem(key, name))
                            queuedKeys += key
                        }
                    }
                    retryJobs.clear()
                    true
                }
            }
            if (ready) startWorkersIfNeeded()
        }
    }

    /**
     * Clears every auto-fetched picture and re-enqueues all known artists (Linux
     * `refresh_artist_pictures`): custom pictures, their paths and their custom flags survive.
     */
    fun refreshAll() {
        synchronized(lock) {
            epoch.incrementAndGet()
            clearEpoch = epoch.get()
            val customs = _customKeys.value
            _paths.value = _paths.value.filterKeys { it in customs }
            checkedKeys.retainAll(customs)
            diskCheckedKeys.clear()
            queuedKeys.clear()
            queue.clear()
            retryJobs.clear()
            pendingPaths.clear()
            pendingMisses.clear()
        }
        scope.launch(Dispatchers.IO) {
            missWriteMutex.withLock { runCatching { clearArtistPictures() } }
            synchronized(lock) {
                // Bump again after disk removal so any worker that was in-flight across the clear
                // cannot publish a path whose file was just deleted.
                epoch.incrementAndGet()
                clearEpoch = epoch.get()
                val customs = _customKeys.value
                _paths.value = _paths.value.filterKeys { it in customs }
                pendingPaths.clear()
                checkedKeys.retainAll(customs)
                diskCheckedKeys.clear()
                queuedKeys.clear()
                queue.clear()
                retryJobs.clear()
                for ((key, name) in knownArtists) {
                    if (LookupNormalize.isGenericArtist(name)) continue
                    if (key in customs) continue
                    if (key in inFlightKeys) continue
                    queue.addLast(JobItem(key, name))
                    queuedKeys += key
                    checkedKeys += key
                }
            }
            startWorkersIfNeeded()
        }
    }

    /** Stores a user-picked picture immediately and drops any pending auto-fetch for that artist. */
    suspend fun setCustomPicture(key: String, bytes: ByteArray): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val saved = saveCustomArtistPicture(key, bytes)
            synchronized(lock) {
                customKeySeq[key] = ++customSeq
                _customKeys.value = _customKeys.value + key
                pendingMisses.remove(key)
                retryJobs.remove(key)
                queue.removeAll { it.key == key }
                queuedKeys.remove(key)
                pendingPaths.remove(key)
                val updated = HashMap<String, String>(_paths.value)
                updated[key] = saved.path
                _paths.value = updated
            }
            saved.path
        }
    }

    /**
     * Removes the user's picture: publishes the auto-fetched one when it still exists, otherwise
     * removes the path and queues a fresh lookup.
     */
    suspend fun resetCustomPicture(key: String, artistName: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            removeCustomArtistPicture(key)
            val state = runCatching { artistPictureState(key) }.getOrNull()
            val autoPath = state?.path?.takeIf { !state.isCustom && File(it).isFile }
            val queued = synchronized(lock) {
                customKeySeq[key] = ++customSeq
                _customKeys.value = _customKeys.value - key
                knownArtists[key] = artistName
                pendingPaths.remove(key)
                if (autoPath != null) {
                    val updated = HashMap<String, String>(_paths.value)
                    updated[key] = autoPath
                    _paths.value = updated
                    checkedKeys += key
                    diskCheckedKeys += key
                    false
                } else {
                    val updated = HashMap<String, String>(_paths.value)
                    updated.remove(key)
                    _paths.value = updated
                    checkedKeys += key
                    if (currentSources.anyReady()) {
                        if (key !in queuedKeys) {
                            queue.addFirst(JobItem(key, artistName))
                            queuedKeys += key
                        }
                        true
                    } else {
                        retryJobs[key] = artistName
                        false
                    }
                }
            }
            if (queued) startWorkersIfNeeded()
        }
    }

    /** Drops session state for artists no longer in the library (called on library generation changes). */
    fun pruneKnownArtists(activeKeys: Set<String>) {
        synchronized(lock) {
            val stale = knownArtists.keys.filter { it !in activeKeys }
            if (stale.isEmpty()) return
            for (key in stale) {
                knownArtists.remove(key)
                checkedKeys.remove(key)
                diskCheckedKeys.remove(key)
                retryJobs.remove(key)
                queuedKeys.remove(key)
                pendingPaths.remove(key)
            }
            queue.removeAll { it.key !in activeKeys }
            val customs = _customKeys.value
            val stalePaths = _paths.value.keys.filter { it !in activeKeys && it !in customs }
            if (stalePaths.isNotEmpty()) {
                _paths.value = _paths.value.filterKeys { it in activeKeys || it in customs }
            }
        }
    }

    private suspend fun checkAndEnqueue(jobs: List<JobItem>) {
        val checkClearEpoch = synchronized(lock) { clearEpoch }
        val (found, missing) = readStates(jobs)
        if (found.isNotEmpty()) {
            publishPaths(found, checkClearEpoch)
        }
        if (missing.isEmpty()) {
            synchronized(lock) { jobs.forEach { diskCheckedKeys += it.key } }
            return
        }

        val checkEpoch = epoch.get()
        val recentMisses = runCatching {
            artistPictureRecentMisses(missing.map { it.key }).toHashSet()
        }.getOrDefault(emptySet())

        synchronized(lock) {
            jobs.forEach { diskCheckedKeys += it.key }
            val widenedSince = epoch.get() != checkEpoch
            val ready = currentSources.anyReady()
            for (job in missing) {
                if (!widenedSince && job.key in recentMisses) continue
                if (!ready) {
                    retryJobs[job.key] = job.name
                } else if (job.key !in queuedKeys && job.key !in inFlightKeys) {
                    queue.addLast(job)
                    queuedKeys += job.key
                }
            }
        }
    }

    /**
     * Disk state for a whole batch (one FFI call per `ensureArtists`, not one per artist). Also
     * refreshes [customKeys] from what is actually on disk.
     */
    private fun readStates(jobs: List<JobItem>): Pair<Map<String, String>, List<JobItem>> {
        val startCustomSeq = synchronized(lock) { customSeq }
        val states = runCatching { artistPictureStates(jobs.map { it.key }) }.getOrNull()
        if (states == null || states.size != jobs.size) {
            return emptyMap<String, String>() to jobs
        }
        val found = HashMap<String, String>()
        val missing = ArrayList<JobItem>()
        val addCustom = ArrayList<String>()
        val removeCustom = ArrayList<String>()
        for (i in jobs.indices) {
            val job = jobs[i]
            val state = states[i]
            val path = state.path
            if (path != null && File(path).isFile) {
                found[job.key] = path
                if (state.isCustom) addCustom += job.key else removeCustom += job.key
            } else {
                removeCustom += job.key
                if (!LookupNormalize.isGenericArtist(job.name)) missing += job
            }
        }
        synchronized(lock) {
            val customs = HashSet<String>(_customKeys.value)
            var changed = false
            for (k in addCustom) {
                if ((customKeySeq[k] ?: 0L) <= startCustomSeq && customs.add(k)) changed = true
            }
            for (k in removeCustom) {
                if ((customKeySeq[k] ?: 0L) <= startCustomSeq && customs.remove(k)) changed = true
            }
            if (changed) _customKeys.value = customs
        }
        return found to missing
    }

    private suspend fun prioritizeNow(keys: List<String>) {
        val wanted = keys.toHashSet()
        synchronized(lock) {
            if (queue.isEmpty()) return
            val front = ArrayList<JobItem>()
            val rest = ArrayList<JobItem>()
            for (job in queue) {
                if (job.key in wanted) front += job else rest += job
            }
            if (front.isEmpty()) return
            queue.clear()
            val byKey = front.associateBy { it.key }
            for (k in keys) {
                byKey[k]?.let { queue.addLast(it) }
            }
            for (job in rest) queue.addLast(job)
        }
    }

    private suspend fun startWorkersIfNeeded() {
        val toStart = synchronized(lock) {
            if (!currentSources.anyReady()) return
            val need = minOf(WORKERS, queue.size) - activeWorkers
            if (need <= 0) 0 else {
                activeWorkers += need
                need
            }
        }
        repeat(toStart) {
            scope.launch(Dispatchers.IO) { runWorker() }
        }
    }

    private suspend fun runWorker() {
        var consecutiveErrors = 0
        var lastEpoch = epoch.get()
        try {
            while (true) {
                val dequeued = synchronized(lock) {
                    if (!currentSources.anyReady()) {
                        drainQueueToRetryLocked()
                        null
                    } else {
                        queue.removeFirstOrNull()?.let { item ->
                            queuedKeys.remove(item.key)
                            inFlightKeys += item.key
                            Triple(item, epoch.get(), clearEpoch)
                        }
                    }
                }
                if (dequeued == null) {
                    // The batch is done: write any collected misses in one file update.
                    flushMisses()
                    return
                }
                val (job, startedEpoch, startedClearEpoch) = dequeued
                if (startedEpoch != lastEpoch) {
                    consecutiveErrors = 0
                    lastEpoch = startedEpoch
                }

                var finishedPath: String? = null
                var recordMiss = false
                var failedTransient = false
                var unavailable = false

                try {
                    when (val res = ArtistPictureLookup.fetchArtistPicture(job.name, currentSourcesSnapshot())) {
                        is ArtistPictureResult.Found -> {
                            val skip = synchronized(lock) {
                                job.key in _customKeys.value || clearEpoch != startedClearEpoch
                            }
                            if (!skip) {
                                val saved = savePictureBytes(job.key, res.bytes)
                                if (saved != null) {
                                    val stillCurrent = synchronized(lock) {
                                        job.key !in _customKeys.value && clearEpoch == startedClearEpoch
                                    }
                                    if (stillCurrent) finishedPath = saved
                                } else {
                                    recordMiss = true
                                }
                            }
                        }
                        ArtistPictureResult.NotFound -> recordMiss = true
                        ArtistPictureResult.Unavailable -> unavailable = true
                        ArtistPictureResult.Transient -> failedTransient = true
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failedTransient = true
                }

                val nowEpoch = epoch.get()
                val nowClearEpoch = synchronized(lock) { clearEpoch }
                val staleEpoch = nowEpoch != startedEpoch
                val clearedMidFetch = nowClearEpoch != startedClearEpoch
                if (staleEpoch || clearedMidFetch) {
                    // Sources widened or the cache was cleared mid-fetch: no stale miss, and a
                    // picture from before the clear must not reappear.
                    consecutiveErrors = 0
                    lastEpoch = nowEpoch
                    synchronized(lock) {
                        inFlightKeys.remove(job.key)
                        if (clearedMidFetch) {
                            if (job.key !in queuedKeys && job.key !in _paths.value && job.key !in _customKeys.value) {
                                queue.addLast(JobItem(job.key, job.name))
                                queuedKeys += job.key
                            }
                        } else if (finishedPath == null &&
                            job.key !in queuedKeys &&
                            job.key !in _paths.value &&
                            job.key !in _customKeys.value
                        ) {
                            queue.addLast(JobItem(job.key, job.name))
                            queuedKeys += job.key
                        }
                    }
                    if (!clearedMidFetch && finishedPath != null) {
                        publishPaths(mapOf(job.key to finishedPath), startedClearEpoch)
                    }
                    continue
                }

                consecutiveErrors = when {
                    finishedPath != null || recordMiss -> 0
                    unavailable -> MAX_ERRORS_IN_A_ROW
                    failedTransient -> consecutiveErrors + 1
                    else -> consecutiveErrors
                }

                synchronized(lock) {
                    inFlightKeys.remove(job.key)
                    if (failedTransient || unavailable) {
                        retryJobs[job.key] = job.name
                    }
                    if (consecutiveErrors >= MAX_ERRORS_IN_A_ROW) {
                        drainQueueToRetryLocked()
                    }
                }

                if (finishedPath != null) {
                    publishPaths(mapOf(job.key to finishedPath), startedClearEpoch)
                } else if (recordMiss) {
                    queueMiss(job.key, startedEpoch)
                }

                if (consecutiveErrors >= MAX_ERRORS_IN_A_ROW) {
                    flushMisses()
                    return
                }
            }
        } finally {
            synchronized(lock) { activeWorkers = (activeWorkers - 1).coerceAtLeast(0) }
        }
    }

    private fun currentSourcesSnapshot(): ArtistSources = synchronized(lock) { currentSources }

    private fun drainQueueToRetryLocked() {
        while (queue.isNotEmpty()) {
            val item = queue.removeFirst()
            queuedKeys.remove(item.key)
            retryJobs[item.key] = item.name
        }
    }

    private suspend fun savePictureBytes(key: String, bytes: ByteArray): String? = withContext(Dispatchers.IO) {
        runCatching { saveArtistPicture(key, bytes) }.getOrNull()
    }

    // ---- batched, coalesced state publications ------------------------------------------------

    /** Queues picture paths and publishes them together after [PATH_FLUSH_DEBOUNCE_MS]. */
    private fun publishPaths(additions: Map<String, String>, clearEpochAtStart: Long) {
        if (additions.isEmpty()) return
        synchronized(lock) {
            val customs = _customKeys.value
            for ((key, path) in additions) {
                if (key in customs) continue
                pendingPaths[key] = PendingPath(path, clearEpochAtStart)
            }
        }
        schedulePathsFlush()
    }

    private fun schedulePathsFlush() {
        synchronized(lock) {
            if (pathsFlushScheduled) return
            pathsFlushScheduled = true
        }
        scope.launch(Dispatchers.IO) {
            delay(PATH_FLUSH_DEBOUNCE_MS)
            while (true) {
                val batch: Map<String, String>
                synchronized(lock) {
                    if (pendingPaths.isEmpty()) {
                        pathsFlushScheduled = false
                        return@launch
                    }
                    val nowClear = clearEpoch
                    val customs = _customKeys.value
                    val selected = LinkedHashMap<String, String>()
                    val iterator = pendingPaths.entries.iterator()
                    while (iterator.hasNext()) {
                        val entry = iterator.next()
                        iterator.remove()
                        if (entry.value.clearEpoch == nowClear && entry.key !in customs) {
                            selected[entry.key] = entry.value.path
                        }
                    }
                    batch = selected
                }
                if (batch.isEmpty()) continue
                synchronized(lock) {
                    val current = _paths.value
                    val updated = HashMap<String, String>(current.size + batch.size)
                    updated.putAll(current)
                    updated.putAll(batch)
                    _paths.value = updated
                }
            }
        }
    }

    private fun queueMiss(key: String, missEpoch: Long) {
        val flushNow = synchronized(lock) {
            pendingMisses[key] = missEpoch
            pendingMisses.size >= MISS_BATCH
        }
        if (flushNow) {
            scope.launch(Dispatchers.IO) { flushMisses() }
        } else {
            scheduleMissFlush()
        }
    }

    private fun scheduleMissFlush() {
        synchronized(lock) {
            if (missFlushScheduled) return
            missFlushScheduled = true
        }
        scope.launch(Dispatchers.IO) {
            delay(MISS_FLUSH_DEBOUNCE_MS)
            while (true) {
                synchronized(lock) {
                    missFlushScheduled = false
                    if (pendingMisses.isEmpty()) return@launch
                }
                flushMisses()
            }
        }
    }

    /** One `misses.json` write for every miss collected in the current source epoch. */
    private suspend fun flushMisses() {
        missWriteMutex.withLock {
            val keys = synchronized(lock) {
                val nowEpoch = epoch.get()
                val out = pendingMisses.filterValues { it == nowEpoch }.keys.toList()
                pendingMisses.clear()
                out
            }
            if (keys.isEmpty()) return@withLock
            withContext(Dispatchers.IO) {
                runCatching { recordArtistPictureMisses(keys) }
            }
        }
    }

    private companion object {
        const val WORKERS = 2
        const val MAX_ERRORS_IN_A_ROW = 3
        const val MISS_BATCH = 16
        const val PATH_FLUSH_DEBOUNCE_MS = 120L
        const val MISS_FLUSH_DEBOUNCE_MS = 2_000L
    }
}
