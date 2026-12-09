package dev.okarin.azurose.storage

import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * Covers for listening-history items that are not in the library (Spotify / Last.fm imports,
 * deleted files), the Android counterpart of the desktop `listen_art`.
 *
 * Looked up with the enabled online artwork providers ([OnlineArtworkLookup]) by artist + album
 * (or title when the album is unknown), only for items the Stats screen or a recap shows. Small
 * thumbnails are kept in `filesDir/listen_art/` (`l_<hash>.<ext>`); misses are remembered for
 * [MISS_TTL_MS] in `misses.json` so a missing cover is not asked for on every visit.
 */
class ListenArtCache(private val dir: File, private val scope: CoroutineScope) {
    data class Request(val artist: String, val album: String, val title: String)

    private val _paths = MutableStateFlow<Map<String, String>>(emptyMap())
    /** [fileStem] of an item's key -> absolute file path of its cover (read with [pathFor]). */
    val paths: StateFlow<Map<String, String>> = _paths

    private val lock = Mutex()
    private val queued = LinkedHashMap<String, Request>()
    private val seen = HashSet<String>()
    private var misses: MutableMap<String, Long>? = null
    private var indexed = false
    private var running = false

    /** Queues lookups for [requests] (already-known or recently missed keys are skipped). */
    fun request(requests: List<Request>, providers: ArtworkProviders) {
        if (requests.isEmpty() || !(providers.itunes || providers.deezer || providers.musicbrainz)) return
        scope.launch(Dispatchers.IO) {
            val start = lock.withLock {
                indexDisk()
                val missed = loadMisses()
                val now = System.currentTimeMillis()
                for (r in requests) {
                    val k = key(r.artist, r.album, r.title)
                    if (k.isEmpty() || fileStem(k) in _paths.value || !seen.add(k)) continue
                    if ((missed[k] ?: 0L) > now - MISS_TTL_MS) continue
                    if (LookupNormalize.isGenericArtist(r.artist) && r.album.isBlank()) continue
                    queued[k] = r
                }
                if (running || queued.isEmpty()) false else true.also { running = true }
            }
            if (start) drain(providers)
        }
    }

    private suspend fun drain(providers: ArtworkProviders) {
        while (true) {
            val (k, r) = lock.withLock {
                val first = queued.entries.firstOrNull()
                if (first == null) {
                    running = false
                    saveMisses()
                    return
                }
                queued.remove(first.key)
                first.key to first.value
            }
            val path = runCatching { fetch(k, r, providers) }.getOrNull()
            lock.withLock {
                if (path != null) {
                    _paths.update { it + (fileStem(k) to path) }
                } else {
                    loadMisses()[k] = System.currentTimeMillis()
                }
            }
        }
    }

    private suspend fun fetch(k: String, r: Request, providers: ArtworkProviders): String? {
        val album = r.album.takeUnless { LookupNormalize.isGenericAlbum(it) }.orEmpty()
        val query = ArtworkQuery(album = album, artist = r.artist, trackTitle = if (album.isEmpty()) r.title else "", providers = providers)
        val best = OnlineArtworkLookup.searchAll(query).filter { it.score >= MIN_SCORE }.take(2)
        for (c in best) {
            val bytes = OnlineArtworkLookup.downloadThumbnailBytes(c.thumbUrl) ?: continue
            val ext = LookupNormalize.sniffImageExtension(bytes) ?: continue
            dir.mkdirs()
            val out = File(dir, "${fileStem(k)}.$ext")
            val tmp = File(dir, "${out.name}.tmp")
            tmp.writeBytes(bytes)
            if (tmp.renameTo(out)) return out.absolutePath
            tmp.delete()
        }
        return null
    }

    /** Publishes covers already on disk (once per process). Caller holds [lock]. */
    private fun indexDisk() {
        if (indexed) return
        indexed = true
        val files = dir.listFiles { f -> f.isFile && f.name.startsWith("l_") && !f.name.endsWith(".tmp") } ?: return
        if (files.isEmpty()) return
        val onDisk = files.associate { it.name.substringBeforeLast('.') to it.absolutePath }
        _paths.update { onDisk + it }
    }

    /** Publishes the covers already on disk without looking anything up. */
    fun warmUp() {
        scope.launch(Dispatchers.IO) { lock.withLock { indexDisk() } }
    }

    private fun loadMisses(): MutableMap<String, Long> {
        misses?.let { return it }
        val out = HashMap<String, Long>()
        runCatching {
            val obj = JSONObject(File(dir, MISSES_FILE).readText())
            for (k in obj.keys()) out[k] = obj.optLong(k)
        }
        val cutoff = System.currentTimeMillis() - MISS_TTL_MS
        out.entries.removeAll { it.value < cutoff }
        misses = out
        return out
    }

    private fun saveMisses() {
        val m = misses ?: return
        runCatching {
            dir.mkdirs()
            val obj = JSONObject()
            m.forEach { (k, v) -> obj.put(k, v) }
            val tmp = File(dir, "$MISSES_FILE.tmp")
            tmp.writeText(obj.toString())
            tmp.renameTo(File(dir, MISSES_FILE))
        }
    }

    companion object {
        private const val MISSES_FILE = "misses.json"
        private const val MIN_SCORE = 45
        const val MISS_TTL_MS = 14L * 24 * 3600 * 1000

        /** Stable lookup key: normalized artist plus album (or title when there is no album). */
        fun key(artist: String, album: String, title: String): String {
            val a = LookupNormalize.normalizeForMatch(artist)
            val what = if (album.isNotBlank() && !LookupNormalize.isGenericAlbum(album)) {
                "a:" + LookupNormalize.normalizeForMatch(album)
            } else {
                "t:" + LookupNormalize.normalizeForMatch(title)
            }
            return if (a.isEmpty() && what.length <= 2) "" else "$a|$what"
        }

        /** The cover of an item in [paths] (a snapshot of [ListenArtCache.paths]). */
        fun pathFor(paths: Map<String, String>, artist: String, album: String, title: String): String? {
            val k = key(artist, album, title)
            return if (k.isEmpty()) null else paths[fileStem(k)]
        }

        fun fileStem(key: String): String {
            val digest = MessageDigest.getInstance("SHA-1").digest(key.toByteArray())
            return "l_" + digest.take(12).joinToString("") { "%02x".format(it) }
        }
    }
}
