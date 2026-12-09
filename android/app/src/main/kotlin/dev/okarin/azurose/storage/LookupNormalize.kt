package dev.okarin.azurose.storage

import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import uniffi.azurose_ffi.splitArtists

/**
 * Text normalization, matching/scoring heuristics, and safe HTTP helpers shared by the online
 * lyrics and cover art lookup providers (ported from Azurose Linux).
 */
internal object LookupNormalize {
    const val USER_AGENT = "Azurose/1.0.0 (Android; +https://github.com/Okarin2507/azurose-android)"

    /** Browser identity for public playlist pages (Spotify embed, YouTube Music innertube). */
    const val BROWSER_USER_AGENT =
        "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    const val DEFAULT_TIMEOUT_MS = 8_000
    const val REMOTE_TIMEOUT_MS = 15_000
    const val MAX_TEXT_BYTES = 2 * 1024 * 1024
    const val MAX_COVER_BYTES = 8 * 1024 * 1024
    const val MAX_THUMB_BYTES = 2 * 1024 * 1024

    /** Linux `lyrics_lookup::MIN_AUTO_SCORE`: the score a batch fetch accepts without asking. */
    const val MIN_AUTO_SCORE = 45

    /** Linux `lyrics_lookup::SYNCED_SCORE_BONUS`: synced LRC is worth this much over plain text. */
    const val SYNCED_SCORE_BONUS = 25

    private const val MAX_REDIRECTS = 3
    private const val MAX_DRAIN_BYTES = 64 * 1024

    private val GENERIC_ALBUMS = setOf(
        "unknown album",
        "unknown",
        "singles",
        "single",
        "misc",
        "various",
        "untitled",
        "no album",
        "music",
        "downloads",
        "download",
    )

    private val GENERIC_ARTISTS = setOf(
        "unknown artist",
        "unknown",
        "various artists",
        "various",
        "va",
        "v.a.",
        "v/a",
        "compilation",
    )

    private val ALBUM_NOISE_PATTERNS = listOf(
        Regex("""\s*[\(\[]\s*(?:\d{4}\s+)?(?:remaster(?:ed)?|deluxe|expanded|special|anniversary|collector'?s|bonus|explicit|clean|single|ep|version|edition|limited|standard|digital|hi-?res|flac|mp3|disc\s*\d+|cd\s*\d+|ost|original\s+soundtrack)[^\)\]]*[\)\]]""", RegexOption.IGNORE_CASE),
        Regex("""\s*[-–—]\s*(?:single|ep|remaster(?:ed)?(?:\s+\d{4})?|deluxe(?:\s+edition)?|disc\s*\d+|cd\s*\d+)$""", RegexOption.IGNORE_CASE),
    )

    private val ALLOWED_IMAGE_DOMAINS = listOf(
        "mzstatic.com",
        "dzcdn.net",
        "coverartarchive.org",
        "archive.org",
        "discogs.com",
        // Artist pictures only.
        "music.126.net",
        "theaudiodb.com",
        "fanart.tv",
    )

    private val MBID_REGEX = Regex(
        "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$",
    )

    /**
     * Monotonic per-service gate (Linux `wait_rate_limit`): wall-clock changes must never shorten
     * a pause, and a suspended device must not stall the next request for hours.
     */
    class RateLimiter {
        private val mutex = Mutex()
        private var lastMs = 0L

        suspend fun acquire(gapMs: Long) {
            mutex.withLock {
                val now = SystemClock.elapsedRealtime()
                val wait = (lastMs + gapMs) - now
                if (wait > 0L) delay(wait)
                lastMs = SystemClock.elapsedRealtime()
            }
        }
    }

    fun collapseSpaces(s: String): String =
        s.trim().replace(Regex("\\s+"), " ")

    fun isGenericAlbum(album: String): Boolean {
        val c = collapseSpaces(album).lowercase(Locale.ROOT)
        return c.isEmpty() || c in GENERIC_ALBUMS
    }

    fun isGenericArtist(artist: String): Boolean {
        val c = collapseSpaces(artist).lowercase(Locale.ROOT)
        return c.isEmpty() || c in GENERIC_ARTISTS
    }

    /**
     * The first artist of a multi-artist credit (Linux `split_artists`): `"Alice; Bob"` -> `"Alice"`,
     * `"B'z"` -> `"B'z"`. Falls back to the collapsed credit when nothing can be split.
     */
    fun primaryArtist(artist: String): String {
        val first = runCatching { splitArtists(artist).firstOrNull() }.getOrNull()
        return if (!first.isNullOrBlank()) collapseSpaces(first) else collapseSpaces(artist)
    }

    /** Strips edition/remaster/disc suffixes from an album title for broader search recall. */
    fun cleanAlbumTitle(album: String): String {
        var cur = collapseSpaces(album)
        for (re in ALBUM_NOISE_PATTERNS) {
            cur = re.replace(cur, "")
        }
        return collapseSpaces(cur).ifEmpty { collapseSpaces(album) }
    }

    /** Strips feat./remaster/live annotations from a song title for broader lyric search recall. */
    fun cleanTrackTitle(title: String): String {
        var cur = collapseSpaces(title)
        cur = cur.replace(
            Regex("""\s*[\(\[]\s*(?:feat\.?|ft\.?|featuring|remaster(?:ed)?|official|audio|lyric|ver\.?|version|tv\s*size|short\s*ver|live\b)[^\)\]]*[\)\]]""", RegexOption.IGNORE_CASE),
            "",
        )
        cur = cur.replace(
            Regex("""\s*[-–—]\s*(?:remaster(?:ed)?(?:\s+\d{4})?|single\s+version|radio\s+edit|live(?:\s+at\b.*)?)$""", RegexOption.IGNORE_CASE),
            "",
        )
        return collapseSpaces(cur).ifEmpty { collapseSpaces(title) }
    }

    /** True when [s] contains Han/Kanji, Hiragana, Katakana, or Hangul characters. */
    fun containsCjk(s: String): Boolean {
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            val isCjk = (cp in 0x3040..0x30FF) || // Hiragana & Katakana
                (cp in 0x31F0..0x31FF) || // Katakana Phonetic Extensions
                (cp in 0x3400..0x4DBF) || // CJK Unified Ideographs Ext A
                (cp in 0x4E00..0x9FFF) || // CJK Unified Ideographs
                (cp in 0xAC00..0xD7AF) || // Hangul Syllables
                (cp in 0xFF66..0xFF9F) // Halfwidth Katakana
            if (isCjk) return true
        }
        return false
    }

    /**
     * NFKC + lowercase + keep letters/digits/spaces for fuzzy comparison. Apostrophes are dropped
     * rather than turned into spaces, matching Linux `normalize_for_match` (so `B'z` -> `bz`).
     */
    fun normalizeForMatch(s: String): String {
        val nfkc = Normalizer.normalize(s, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        val out = StringBuilder(nfkc.length)
        var prevSpace = true
        for (ch in nfkc) {
            if (ch == '\'' || ch == '\u2018' || ch == '\u2019') continue
            if (ch.isLetterOrDigit()) {
                out.append(ch)
                prevSpace = false
            } else if (!prevSpace) {
                out.append(' ')
                prevSpace = true
            }
        }
        return out.toString().trim()
    }

    fun tokenSimilarity(a: String, b: String): Double {
        val na = normalizeForMatch(a)
        val nb = normalizeForMatch(b)
        if (na.isEmpty() || nb.isEmpty()) return 0.0
        if (na == nb) return 1.0
        if (na.contains(nb) || nb.contains(na)) {
            val ratio = minOf(na.length, nb.length).toDouble() / maxOf(na.length, nb.length).toDouble()
            return 0.72 + 0.25 * ratio
        }
        val ta = na.split(' ').filter { it.isNotEmpty() }.toSet()
        val tb = nb.split(' ').filter { it.isNotEmpty() }.toSet()
        if (ta.isEmpty() || tb.isEmpty()) return 0.0
        val inter = ta.intersect(tb).size.toDouble()
        val union = ta.union(tb).size.toDouble()
        val jaccard = inter / union
        val contain = inter / minOf(ta.size, tb.size).toDouble()
        return maxOf(jaccard, contain * 0.85)
    }

    /** Escapes Lucene special syntax characters for MusicBrainz queries. */
    fun escapeLucene(s: String): String {
        val specials = setOf('+', '-', '&', '|', '!', '(', ')', '{', '}', '[', ']', '^', '"', '~', '*', '?', ':', '\\', '/')
        val out = StringBuilder(s.length + 8)
        for (ch in s) {
            if (ch in specials) out.append('\\')
            out.append(ch)
        }
        return out.toString()
    }

    fun isValidMbid(mbid: String): Boolean = MBID_REGEX.matches(mbid.trim())

    /** Upgrades `http://` image URLs to `https://` without altering other schemes. */
    fun normalizeHttps(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("http://", ignoreCase = true)) {
            "https://" + trimmed.substring(7)
        } else {
            trimmed
        }
    }

    /** Strips control characters and surrounding whitespace from an API key / token. */
    fun sanitizeToken(raw: String): String =
        raw.filter { !it.isISOControl() }.trim()

    /** Strips Discogs trailing numeric disambiguation: `"Ado (3)"` -> `"Ado"`. */
    fun stripDiscogsDisambig(name: String): String =
        name.trim().replace(Regex("""\s*\(\d+\)\s*$"""), "").trim()

    /** Enforces HTTPS + trusted cover CDN domain allowlist (matching Linux `artwork_lookup`). */
    fun validateDownloadUrl(rawUrl: String): Boolean {
        val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
        if (!uri.scheme.equals("https", ignoreCase = true)) return false
        val host = uri.host?.lowercase(Locale.ROOT) ?: return false
        return ALLOWED_IMAGE_DOMAINS.any { domain ->
            host == domain || host.endsWith(".$domain")
        }
    }

    /**
     * Scores an online artwork candidate against the target album/artist/year.
     * Tolerates CJK vs romanized cross-script mismatches when the other field matches strongly.
     */
    fun scoreArtworkCandidate(
        queryAlbum: String,
        queryArtist: String,
        queryYear: Int,
        candAlbum: String,
        candArtist: String,
        candYear: String?,
        sourceBonus: Int = 0,
    ): Int {
        val qAlb = cleanAlbumTitle(queryAlbum)
        val cAlb = cleanAlbumTitle(candAlbum)
        val qArt = primaryArtist(queryArtist)
        val cArt = primaryArtist(candArtist)

        val albSim = maxOf(tokenSimilarity(queryAlbum, candAlbum), tokenSimilarity(qAlb, cAlb))
        val artSim = if (isGenericArtist(queryArtist)) {
            0.5
        } else {
            maxOf(tokenSimilarity(queryArtist, candArtist), tokenSimilarity(qArt, cArt))
        }

        // Cross-script CJK <-> Latin tolerance (e.g. Japanese artist tagged in romaji vs kanji on iTunes JP).
        val crossScriptArtist = !isGenericArtist(queryArtist) && (containsCjk(queryArtist) != containsCjk(candArtist))
        val crossScriptAlbum = containsCjk(queryAlbum) != containsCjk(candAlbum)

        var score = (albSim * 55.0).toInt() + (artSim * 35.0).toInt() + sourceBonus
        if (crossScriptArtist && albSim >= 0.85) {
            score += 22
        }
        if (crossScriptAlbum && artSim >= 0.85) {
            score += 18
        }

        // Year tie-breaker
        val parsedYear = candYear?.take(4)?.toIntOrNull()
        if (queryYear > 0 && parsedYear != null) {
            val diff = abs(queryYear - parsedYear)
            score += when {
                diff == 0 -> 8
                diff == 1 -> 4
                diff > 5 -> -6
                else -> 0
            }
        }
        return score.coerceIn(0, 120)
    }

    /**
     * Scores a lyrics candidate by title, artist, album, duration proximity, and synced LRC availability.
     */
    fun scoreLyricCandidate(
        queryTitle: String,
        queryArtist: String,
        queryAlbum: String,
        queryDurationSecs: Double,
        candTitle: String,
        candArtist: String,
        candAlbum: String?,
        candDurationSecs: Double?,
        synced: Boolean,
        sourceBonus: Int = 0,
    ): Int {
        val qTitleClean = cleanTrackTitle(queryTitle)
        val cTitleClean = cleanTrackTitle(candTitle)
        val titleSim = maxOf(tokenSimilarity(queryTitle, candTitle), tokenSimilarity(qTitleClean, cTitleClean))
        val artSim = if (isGenericArtist(queryArtist)) {
            0.5
        } else {
            maxOf(tokenSimilarity(queryArtist, candArtist), tokenSimilarity(primaryArtist(queryArtist), primaryArtist(candArtist)))
        }
        val albSim = if (!candAlbum.isNullOrBlank() && !isGenericAlbum(queryAlbum)) {
            tokenSimilarity(cleanAlbumTitle(queryAlbum), cleanAlbumTitle(candAlbum))
        } else {
            0.0
        }

        val crossScriptArtist = !isGenericArtist(queryArtist) && (containsCjk(queryArtist) != containsCjk(candArtist))
        var score = (titleSim * 52.0).toInt() + (artSim * 30.0).toInt() + (albSim * 10.0).toInt() + sourceBonus
        if (crossScriptArtist && titleSim >= 0.85) {
            score += 16
        }

        if (queryDurationSecs > 1.0 && candDurationSecs != null && candDurationSecs > 1.0) {
            val diff = abs(queryDurationSecs - candDurationSecs)
            score += when {
                diff <= 2.0 -> 14
                diff <= 5.0 -> 8
                diff <= 10.0 -> 2
                diff <= 20.0 -> -8
                else -> -22
            }
        }

        if (synced) score += SYNCED_SCORE_BONUS
        return score.coerceIn(0, 200)
    }

    fun urlEncode(s: String): String = URLEncoder.encode(s, "UTF-8")

    /** Outcome of a JSON API request, preserving HTTP status classes for multi-source retry logic. */
    sealed interface HttpTextResult {
        data class Ok(val text: String) : HttpTextResult
        data object NotFound : HttpTextResult
        data object Unauthorized : HttpTextResult
        data object Busy : HttpTextResult
        data object NetworkError : HttpTextResult
    }

    /** Internal outcome of one bounded request: bytes, a non-2xx status, or a transport failure. */
    private sealed interface HttpFetch {
        data class Ok(val bytes: ByteArray) : HttpFetch
        data class Status(val code: Int) : HttpFetch
        data object NetworkError : HttpFetch
    }

    /** Performs a bounded UTF-8 HTTP GET returning the status class (`404`, `401/403`, `429/503`, `200`). */
    suspend fun httpGetTextResult(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        maxBytes: Int = MAX_TEXT_BYTES,
        userAgent: String = USER_AGENT,
        accept: String = "application/json, */*",
    ): HttpTextResult = httpFetch(
        url = url,
        method = "GET",
        headers = headers,
        body = null,
        timeoutMs = timeoutMs,
        maxBytes = maxBytes,
        userAgent = userAgent,
        accept = accept,
        requireAllowedImageDomain = false,
    ).toTextResult()

    /**
     * Performs a bounded UTF-8 HTTP GET (follows up to 3 redirects, enforces [maxBytes]).
     * Returns `null` on non-2xx or network error.
     */
    suspend fun httpGetText(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        maxBytes: Int = MAX_TEXT_BYTES,
    ): String? {
        val bytes = httpGetBytes(
            url = url,
            headers = headers,
            timeoutMs = timeoutMs,
            maxBytes = maxBytes,
            requireAllowedImageDomain = false,
        ) ?: return null
        return bytes.toString(Charsets.UTF_8)
    }

    /** HTTPS JSON POST with a bounded response body (YouTube Music / YouTube innertube browse). */
    suspend fun httpPostJson(
        url: String,
        jsonBody: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = REMOTE_TIMEOUT_MS,
        maxBytes: Int = MAX_COVER_BYTES,
    ): HttpTextResult = httpFetch(
        url = url,
        method = "POST",
        headers = headers,
        body = jsonBody.toByteArray(Charsets.UTF_8),
        timeoutMs = timeoutMs,
        maxBytes = maxBytes,
        userAgent = BROWSER_USER_AGENT,
        accept = "application/json",
        requireAllowedImageDomain = false,
    ).toTextResult()

    private fun HttpFetch.toTextResult(): HttpTextResult = when (this) {
        is HttpFetch.Ok -> HttpTextResult.Ok(bytes.toString(Charsets.UTF_8))
        is HttpFetch.Status -> when (code) {
            404 -> HttpTextResult.NotFound
            401, 403 -> HttpTextResult.Unauthorized
            429, 503 -> HttpTextResult.Busy
            else -> HttpTextResult.NetworkError
        }
        HttpFetch.NetworkError -> HttpTextResult.NetworkError
    }

    private fun effectivePort(uri: URI): Int = when {
        uri.port != -1 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        uri.scheme.equals("http", ignoreCase = true) -> 80
        else -> -1
    }

    private fun sameOrigin(a: URI, b: URI): Boolean =
        a.scheme.equals(b.scheme, ignoreCase = true) &&
            a.host != null &&
            a.host.equals(b.host, ignoreCase = true) &&
            effectivePort(a) == effectivePort(b)

    /**
     * Performs a bounded HTTP GET with manual redirect following (so redirects are also checked
     * against [validateDownloadUrl] when [requireAllowedImageDomain] is true).
     */
    suspend fun httpGetBytes(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = DEFAULT_TIMEOUT_MS,
        maxBytes: Int = MAX_COVER_BYTES,
        requireAllowedImageDomain: Boolean = false,
    ): ByteArray? {
        val result = httpFetch(
            url = url,
            method = "GET",
            headers = headers,
            body = null,
            timeoutMs = timeoutMs,
            maxBytes = maxBytes,
            userAgent = USER_AGENT,
            accept = "*/*",
            requireAllowedImageDomain = requireAllowedImageDomain,
        )
        return (result as? HttpFetch.Ok)?.bytes
    }

    /**
     * The single bounded request implementation behind every helper: manual HTTPS-only redirects
     * (up to [MAX_REDIRECTS]), stream/body caps, and coroutine cancellation that tears down the
     * socket. Normal completion only closes the streams so Android's OkHttp-backed connection pool
     * can keep the TLS/TCP socket alive for the next request.
     */
    private suspend fun httpFetch(
        url: String,
        method: String,
        headers: Map<String, String>,
        body: ByteArray?,
        timeoutMs: Int,
        maxBytes: Int,
        userAgent: String,
        accept: String,
        requireAllowedImageDomain: Boolean,
    ): HttpFetch {
        var currentUrl = url
        var activeHeaders = headers
        var redirects = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val uri = runCatching { URI(currentUrl) }.getOrNull() ?: return HttpFetch.NetworkError
            if (!uri.scheme.equals("https", ignoreCase = true)) return HttpFetch.NetworkError
            if (requireAllowedImageDomain && !validateDownloadUrl(currentUrl)) return HttpFetch.NetworkError

            val conn = runCatching { URL(currentUrl).openConnection() as? HttpURLConnection }.getOrNull()
                ?: return HttpFetch.NetworkError
            var completed = false
            try {
                val hopResult = withCancellableConnection(conn) {
                    conn.requestMethod = method
                    conn.instanceFollowRedirects = false
                    conn.connectTimeout = timeoutMs
                    conn.readTimeout = timeoutMs
                    conn.setRequestProperty("User-Agent", userAgent)
                    conn.setRequestProperty("Accept", accept)
                    for ((k, v) in activeHeaders) conn.setRequestProperty(k, v)

                    if (body != null) {
                        conn.doOutput = true
                        if (activeHeaders.keys.none { it.equals("Content-Type", ignoreCase = true) }) {
                            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                        }
                        conn.outputStream.use { it.write(body) }
                    }

                    val code = conn.responseCode
                    if (code in 300..399) {
                        val loc = conn.getHeaderField("Location")?.trim()
                        closeResponse(conn)
                        completed = true
                        return@withCancellableConnection HopOutcome.Redirect(loc)
                    }
                    if (code !in 200..299) {
                        closeResponse(conn)
                        completed = true
                        return@withCancellableConnection HopOutcome.Done(HttpFetch.Status(code))
                    }

                    val contentLength = conn.contentLengthLong
                    if (contentLength > maxBytes) {
                        return@withCancellableConnection HopOutcome.Done(HttpFetch.NetworkError)
                    }
                    val bytes = conn.inputStream.use { readBounded(it, maxBytes, contentLength) }
                        ?: return@withCancellableConnection HopOutcome.Done(HttpFetch.NetworkError)
                    completed = true
                    HopOutcome.Done(HttpFetch.Ok(bytes))
                }
                when (hopResult) {
                    is HopOutcome.Done -> return hopResult.result
                    is HopOutcome.Redirect -> {
                        val loc = hopResult.location
                        if (loc.isNullOrEmpty()) return HttpFetch.NetworkError
                        val next = runCatching { uri.resolve(loc) }.getOrNull() ?: return HttpFetch.NetworkError
                        if (!next.scheme.equals("https", ignoreCase = true)) return HttpFetch.NetworkError
                        if (++redirects > MAX_REDIRECTS) return HttpFetch.NetworkError
                        if (!sameOrigin(uri, next)) {
                            activeHeaders = activeHeaders.filterKeys { !it.equals("Authorization", ignoreCase = true) }
                        }
                        currentUrl = next.toString()
                        continue
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // If disconnect() fired from cancellation, rethrow CancellationException instead of NetworkError.
                currentCoroutineContext().ensureActive()
                return HttpFetch.NetworkError
            } finally {
                // Aborted request (network error, oversized body, cancellation): drop the socket.
                if (!completed) runCatching { conn.disconnect() }
            }
        }
    }

    private sealed interface HopOutcome {
        data class Done(val result: HttpFetch) : HopOutcome
        data class Redirect(val location: String?) : HopOutcome
    }

    /**
     * Runs blocking [HttpURLConnection] I/O while a lightweight undispatched watcher waits on
     * cancellation: if the parent coroutine cancels while blocked in `responseCode` or stream
     * reads, `conn.disconnect()` runs immediately on the cancelling thread instead of waiting for
     * `readTimeout`. Normal completion flips [finished] first so the socket stays in the keep-alive
     * pool.
     */
    private suspend fun <T> withCancellableConnection(
        conn: HttpURLConnection,
        block: () -> T,
    ): T = coroutineScope {
        val finished = AtomicBoolean(false)
        val watcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                if (!finished.get()) runCatching { conn.disconnect() }
            }
        }
        try {
            block()
        } finally {
            finished.set(true)
            watcher.cancel()
        }
    }

    /** Reads at most [maxBytes], returning null when the response is larger. */
    private fun readBounded(input: InputStream, maxBytes: Int, contentLength: Long): ByteArray? {
        if (contentLength > maxBytes) return null
        val out = ByteArrayOutputStream(if (contentLength in 1..maxBytes) contentLength.toInt() else 16_384)
        val buf = ByteArray(8_192)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > maxBytes) return null
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** Drains a small redirect/error body so the connection returns to the pool (no disconnect). */
    private fun closeResponse(conn: HttpURLConnection) {
        val stream = runCatching { conn.errorStream ?: conn.inputStream }.getOrNull() ?: return
        runCatching {
            stream.use {
                val buf = ByteArray(2_048)
                var total = 0
                while (total < MAX_DRAIN_BYTES) {
                    val n = it.read(buf)
                    if (n <= 0) break
                    total += n
                }
            }
        }
    }

    /** Sniffs JPEG/PNG/WebP magic bytes and returns the matching extension, or `null` if invalid. */
    fun sniffImageExtension(bytes: ByteArray): String? {
        if (bytes.size < 12) return null
        if (bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()) {
            return "jpg"
        }
        if (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() && bytes[2] == 0x4E.toByte() && bytes[3] == 0x47.toByte()) {
            return "png"
        }
        if (bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte() && bytes[3] == 'F'.code.toByte() &&
            bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte() && bytes[10] == 'B'.code.toByte() && bytes[11] == 'P'.code.toByte()
        ) {
            return "webp"
        }
        return null
    }
}
