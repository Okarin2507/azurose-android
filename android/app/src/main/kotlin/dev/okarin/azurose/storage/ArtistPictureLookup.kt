package dev.okarin.azurose.storage

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import uniffi.azurose_ffi.SettingsSnapshot
import uniffi.azurose_ffi.splitArtists

/** TheAudioDB's free shared key, used when the user has none of their own. */
const val THEAUDIODB_FREE_KEY: String = "123"

/** Result of [ArtistPictureLookup.fetchArtistPicture] (mirrors Linux `ArtistPicture`). */
sealed interface ArtistPictureResult {
    class Found(val bytes: ByteArray) : ArtistPictureResult
    data object NotFound : ArtistPictureResult
    data object Unavailable : ArtistPictureResult
    data object Transient : ArtistPictureResult
}

/** Which services may be asked for artist pictures (Settings → Artist pictures; mirrors Linux `ArtistSources`). */
data class ArtistSources(
    val deezer: Boolean = true,
    val netease: Boolean = true,
    val theaudiodb: Boolean = true,
    val theaudiodbKey: String = "",
    val fanart: Boolean = true,
    val fanartKey: String = "",
    val fanartProjectKey: String = "",
    val discogs: Boolean = false,
    val discogsToken: String = "",
) {
    /** `(key, isOwnKey)` for TheAudioDB, or null when off. */
    fun theaudiodbConfig(): Pair<String, Boolean>? {
        if (!theaudiodb) return null
        val own = cleanKey(theaudiodbKey)
        return if (own != null) own to true else THEAUDIODB_FREE_KEY to false
    }

    /** `(apiKey, optionalClientKey)` for fanart.tv, or null when off / no key. */
    fun fanartConfig(): Pair<String, String?>? {
        if (!fanart) return null
        val personal = cleanKey(fanartKey)
        val project = cleanKey(fanartProjectKey)
        return when {
            project != null -> project to personal
            personal != null -> personal to null
            else -> null
        }
    }

    /** Validated Discogs Personal Access Token, or null when off / invalid. */
    fun discogsConfig(): String? {
        if (!discogs) return null
        val token = LookupNormalize.sanitizeToken(discogsToken)
        return if (token.isNotEmpty() && token.all { it.code in 0x21..0x7E }) token else null
    }

    val hasBuiltinFanartKey: Boolean get() = cleanKey(fanartProjectKey) != null
    val theaudiodbOwnKey: Boolean get() = theaudiodbConfig()?.second == true
    val fanartReady: Boolean get() = fanartConfig() != null
    val fanartHasPersonalKey: Boolean get() = cleanKey(fanartKey) != null
    val discogsReady: Boolean get() = discogsConfig() != null

    /** Whether at least one enabled service is ready to be queried. */
    fun anyReady(): Boolean =
        deezer || netease || theaudiodb || fanartReady || discogsReady

    /**
     * Whether `this` can ask a service [prev] could not: a service turned on, or a key/token that
     * is new or changed. Turning a service off or clearing a key never widens.
     */
    fun widens(prev: ArtistSources): Boolean {
        val nowAdb = theaudiodbConfig()
        val prevAdb = prev.theaudiodbConfig()
        val adbWidened = when {
            nowAdb != null && prevAdb == null -> true
            nowAdb != null && prevAdb != null && nowAdb.second -> nowAdb.first != prevAdb.first
            else -> false
        }
        val nowFan = fanartConfig()
        val prevFan = prev.fanartConfig()
        val fanWidened = when {
            nowFan != null && prevFan == null -> true
            nowFan != null && prevFan != null ->
                nowFan.first != prevFan.first || (nowFan.second != null && nowFan.second != prevFan.second)
            else -> false
        }
        val nowDiscogs = discogsConfig()
        val prevDiscogs = prev.discogsConfig()
        val discogsWidened = nowDiscogs != null && nowDiscogs != prevDiscogs

        return (deezer && !prev.deezer) ||
            (netease && !prev.netease) ||
            adbWidened ||
            fanWidened ||
            discogsWidened
    }

    companion object {
        fun cleanKey(raw: String): String? {
            val key = LookupNormalize.sanitizeToken(raw)
            return if (key.isNotEmpty() && key.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' }) key else null
        }

        fun fromSettings(s: SettingsSnapshot, fanartProjectKey: String): ArtistSources = ArtistSources(
            deezer = s.artistDeezer,
            netease = s.artistNetease,
            theaudiodb = s.artistTheaudiodb,
            theaudiodbKey = s.theaudiodbKey,
            fanart = s.artistFanart,
            fanartKey = s.fanartKey,
            fanartProjectKey = fanartProjectKey,
            discogs = s.artistDiscogs,
            discogsToken = s.discogsToken,
        )
    }
}

/**
 * Multi-source artist portrait lookup ported from Azurose Linux (`artwork_lookup/artist.rs`):
 * **NetEase Cloud Music → TheAudioDB → fanart.tv (via MusicBrainz ID) → Discogs → Deezer**.
 * Deezer is deliberately last: it substitutes release covers when an artist has no profile photo.
 */
object ArtistPictureLookup {
    private const val NETEASE_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
    private const val NETEASE_PLACEHOLDER = "5639395138885805"
    private const val NETEASE_GAP_MS = 650L
    private const val AUDIODB_GAP_FREE_MS = 2_100L
    private const val AUDIODB_GAP_OWN_MS = 650L
    private const val FANART_GAP_MS = 300L
    private const val FANART_TIMEOUT_MS = 12_000
    private const val DISCOGS_GAP_MS = 1_050L
    private const val MUSICBRAINZ_GAP_MS = 1_100L

    private val neteaseLimiter = LookupNormalize.RateLimiter()
    private val audiodbLimiter = LookupNormalize.RateLimiter()
    private val fanartLimiter = LookupNormalize.RateLimiter()
    private val discogsLimiter = LookupNormalize.RateLimiter()
    private val mbLimiter = LookupNormalize.RateLimiter()

    private data class LookupHit(val urls: List<String>, val mbid: String? = null)

    private sealed interface ServiceOutcome {
        data class Hit(val hit: LookupHit) : ServiceOutcome
        data object Miss : ServiceOutcome
        data object RejectedKey : ServiceOutcome
        data object Failed : ServiceOutcome
    }

    /** One service in the query order. */
    private enum class Provider { NETEASE, THEAUDIODB, FANART, DISCOGS, DEEZER }

    /** NetEase and human-curated sources first; Deezer last (see the class doc). */
    private val PROVIDER_ORDER = listOf(
        Provider.NETEASE,
        Provider.THEAUDIODB,
        Provider.FANART,
        Provider.DISCOGS,
        Provider.DEEZER,
    )

    /**
     * Downloads a picture of [artist] from the enabled [sources], in provider order. Multi-artist
     * credits are split into individual names before querying (Linux `artist_lookup_names`), and
     * `(CV: ...)` voice-actor credits are tried as a fallback.
     */
    suspend fun fetchArtistPicture(artist: String, sources: ArtistSources): ArtistPictureResult =
        withContext(Dispatchers.IO) {
            if (!sources.anyReady()) return@withContext ArtistPictureResult.Unavailable
            val name = LookupNormalize.collapseSpaces(artist)
            val names = artistLookupNames(name)
            if (names.isEmpty()) return@withContext ArtistPictureResult.NotFound

            var errored = false
            var mbid: String? = null

            suspend fun downloadFirst(urls: List<String>): ArtistPictureResult.Found? {
                for (u in urls) {
                    val bytes = LookupNormalize.httpGetBytes(
                        url = u,
                        maxBytes = LookupNormalize.MAX_COVER_BYTES,
                        requireAllowedImageDomain = true,
                    )
                    if (bytes != null && bytes.isNotEmpty()) {
                        return ArtistPictureResult.Found(bytes)
                    }
                }
                if (urls.isNotEmpty()) errored = true
                return null
            }

            fun unwrap(outcome: ServiceOutcome): LookupHit? = when (outcome) {
                is ServiceOutcome.Hit -> outcome.hit
                ServiceOutcome.Miss, ServiceOutcome.RejectedKey -> null
                ServiceOutcome.Failed -> {
                    errored = true
                    null
                }
            }

            for (provider in PROVIDER_ORDER) {
                when (provider) {
                    Provider.NETEASE -> {
                        if (!sources.netease) continue
                        for (n in names) {
                            val hit = unwrap(queryNetease(n)) ?: continue
                            downloadFirst(hit.urls)?.let { return@withContext it }
                            break
                        }
                    }
                    Provider.THEAUDIODB -> {
                        val config = sources.theaudiodbConfig() ?: continue
                        val (key, ownKey) = config
                        for (n in names) {
                            val hit = unwrap(queryAudiodb(n, key, ownKey)) ?: continue
                            if (mbid == null && hit.mbid != null) mbid = hit.mbid
                            if (hit.urls.isNotEmpty()) {
                                downloadFirst(hit.urls)?.let { return@withContext it }
                            }
                            break
                        }
                    }
                    Provider.FANART -> {
                        val config = sources.fanartConfig() ?: continue
                        val (apiKey, clientKey) = config
                        for (n in names) {
                            if (mbid == null) {
                                mbid = unwrap(queryMusicBrainzArtistId(n))?.mbid
                            }
                            val id = mbid ?: continue
                            val hit = unwrap(queryFanart(id, apiKey, clientKey))
                            if (hit != null && hit.urls.isNotEmpty()) {
                                downloadFirst(hit.urls)?.let { return@withContext it }
                            }
                            break
                        }
                    }
                    Provider.DISCOGS -> {
                        val token = sources.discogsConfig() ?: continue
                        for (n in names) {
                            val hit = unwrap(queryDiscogs(n, token)) ?: continue
                            downloadFirst(hit.urls)?.let { return@withContext it }
                            break
                        }
                    }
                    Provider.DEEZER -> {
                        if (!sources.deezer) continue
                        for (n in names) {
                            val hit = unwrap(queryDeezer(n)) ?: continue
                            downloadFirst(hit.urls)?.let { return@withContext it }
                            break
                        }
                    }
                }
            }

            if (errored) ArtistPictureResult.Transient else ArtistPictureResult.NotFound
        }

    /**
     * Individual non-generic names for [name] (Linux `artist_lookup_names`): split the credit,
     * then append voice-actor names from `(CV:...)` / `（CV：...）` / `[CV:...]` brackets.
     */
    internal fun artistLookupNames(name: String): List<String> {
        if (LookupNormalize.isGenericArtist(name)) return emptyList()
        val out = ArrayList<String>(4)
        for (part in splitArtists(name)) {
            val clean = LookupNormalize.collapseSpaces(part)
            if (clean.isNotEmpty() && !LookupNormalize.isGenericArtist(clean)) out += clean
        }
        val extras = ArrayList<String>(2)
        for (part in out.toList()) {
            for (rawCv in extractCvInner(part)) {
                for (cvPart in splitArtists(rawCv)) {
                    val cv = LookupNormalize.collapseSpaces(cvPart)
                    if (cv.isEmpty() || LookupNormalize.isGenericArtist(cv)) continue
                    if (out.any { it.equals(cv, ignoreCase = true) }) continue
                    if (extras.any { it.equals(cv, ignoreCase = true) }) continue
                    extras += cv
                }
            }
        }
        out += extras
        return out
    }

    /** Extracts the voice-actor credit inside `(CV:...)`, `（CV：...）`, or `[CV:...]` brackets. */
    internal fun extractCvInner(s: String): List<String> {
        val out = ArrayList<String>(2)
        var rest = s
        while (true) {
            val openIdx = rest.indexOfFirst { it == '(' || it == '（' || it == '[' }
            if (openIdx < 0) break
            val open = rest[openIdx]
            val close = when (open) {
                '(' -> ')'
                '（' -> '）'
                else -> ']'
            }
            val body = rest.substring(openIdx + 1)
            val closeIdx = body.indexOf(close)
            if (closeIdx < 0) break
            val inner = body.substring(0, closeIdx).trim()
            if (inner.length >= 3 && inner.substring(0, 2).equals("cv", ignoreCase = true)) {
                val afterCv = inner.substring(2).trimStart()
                val value = when {
                    afterCv.startsWith(":") -> afterCv.substring(1)
                    afterCv.startsWith("：") -> afterCv.substring(1)
                    afterCv.startsWith(".") -> afterCv.substring(1)
                    else -> null
                }?.trim()
                if (!value.isNullOrEmpty()) out += value
            }
            rest = body.substring(closeIdx + 1)
        }
        return out
    }

    // ---- Service queries ----------------------------------------------------------------------

    private suspend fun queryDeezer(name: String): ServiceOutcome {
        val url = "https://api.deezer.com/search/artist?q=${LookupNormalize.urlEncode(name)}&limit=10"
        return when (val res = LookupNormalize.httpGetTextResult(url)) {
            is LookupNormalize.HttpTextResult.Ok -> {
                val root = runCatching { JSONObject(res.text) }.getOrNull() ?: return ServiceOutcome.Failed
                if (root.has("error")) return ServiceOutcome.Failed
                val urls = OnlineArtworkLookup.pickDeezerArtistPicture(root, name) ?: return ServiceOutcome.Miss
                ServiceOutcome.Hit(LookupHit(urls))
            }
            LookupNormalize.HttpTextResult.NotFound -> ServiceOutcome.Miss
            LookupNormalize.HttpTextResult.Unauthorized,
            LookupNormalize.HttpTextResult.Busy,
            LookupNormalize.HttpTextResult.NetworkError,
            -> ServiceOutcome.Failed
        }
    }

    private suspend fun queryNetease(name: String): ServiceOutcome {
        neteaseLimiter.acquire(NETEASE_GAP_MS)
        val url = "https://music.163.com/api/search/get?s=${LookupNormalize.urlEncode(name)}&type=100&limit=10"
        val headers = mapOf("Referer" to "https://music.163.com/", "User-Agent" to NETEASE_UA)
        return when (val res = LookupNormalize.httpGetTextResult(url, headers = headers)) {
            is LookupNormalize.HttpTextResult.Ok -> {
                val root = runCatching { JSONObject(res.text) }.getOrNull() ?: return ServiceOutcome.Failed
                val code = if (root.has("code")) root.optInt("code", 200) else 200
                when (code) {
                    200 -> {
                        val urls = pickNetease(root, name) ?: return ServiceOutcome.Miss
                        ServiceOutcome.Hit(LookupHit(urls))
                    }
                    // Throttling/anti-bot codes come back as HTTP 200.
                    -460, 405, 406, 429, 509 -> ServiceOutcome.Failed
                    else -> ServiceOutcome.Failed
                }
            }
            LookupNormalize.HttpTextResult.NotFound -> ServiceOutcome.Miss
            // NetEase has no API key: 401/403 is a temporary anti-bot/WAF block.
            LookupNormalize.HttpTextResult.Unauthorized,
            LookupNormalize.HttpTextResult.Busy,
            LookupNormalize.HttpTextResult.NetworkError,
            -> ServiceOutcome.Failed
        }
    }

    private suspend fun queryAudiodb(name: String, key: String, ownKey: Boolean): ServiceOutcome {
        audiodbLimiter.acquire(if (ownKey) AUDIODB_GAP_OWN_MS else AUDIODB_GAP_FREE_MS)
        val url = "https://www.theaudiodb.com/api/v1/json/$key/search.php?s=${LookupNormalize.urlEncode(name)}"
        return when (val res = LookupNormalize.httpGetTextResult(url)) {
            is LookupNormalize.HttpTextResult.Ok -> {
                val root = runCatching { JSONObject(res.text) }.getOrNull() ?: return ServiceOutcome.Failed
                val hit = pickAudiodb(root, name) ?: return ServiceOutcome.Miss
                ServiceOutcome.Hit(hit)
            }
            LookupNormalize.HttpTextResult.NotFound -> ServiceOutcome.Miss
            LookupNormalize.HttpTextResult.Unauthorized -> ServiceOutcome.RejectedKey
            LookupNormalize.HttpTextResult.Busy,
            LookupNormalize.HttpTextResult.NetworkError,
            -> ServiceOutcome.Failed
        }
    }

    private suspend fun queryMusicBrainzArtistId(name: String): ServiceOutcome {
        val escaped = LookupNormalize.escapeLucene(name)
        val lucene = "artist:\"$escaped\" OR alias:\"$escaped\""
        val url = "https://musicbrainz.org/ws/2/artist/?query=${LookupNormalize.urlEncode(lucene)}&fmt=json&limit=5"
        var attempt = 0
        while (true) {
            mbLimiter.acquire(MUSICBRAINZ_GAP_MS)
            when (val res = LookupNormalize.httpGetTextResult(url, headers = mapOf("Accept" to "application/json"))) {
                is LookupNormalize.HttpTextResult.Ok -> {
                    val root = runCatching { JSONObject(res.text) }.getOrNull() ?: return ServiceOutcome.Failed
                    val id = pickMusicBrainzArtist(root, name) ?: return ServiceOutcome.Miss
                    return ServiceOutcome.Hit(LookupHit(emptyList(), mbid = id))
                }
                LookupNormalize.HttpTextResult.NotFound -> return ServiceOutcome.Miss
                LookupNormalize.HttpTextResult.Busy -> {
                    if (attempt < 2) {
                        attempt++
                        if (attempt == 2) delay(2_000L)
                        continue
                    }
                    return ServiceOutcome.Failed
                }
                // MusicBrainz has no API key: 401/403 is a temporary block.
                LookupNormalize.HttpTextResult.Unauthorized,
                LookupNormalize.HttpTextResult.NetworkError,
                -> return ServiceOutcome.Failed
            }
        }
    }

    private suspend fun queryFanart(mbid: String, apiKey: String, clientKey: String?): ServiceOutcome {
        if (!LookupNormalize.isValidMbid(mbid)) return ServiceOutcome.Miss
        fanartLimiter.acquire(FANART_GAP_MS)
        val url = buildString {
            append("https://webservice.fanart.tv/v3/music/")
            append(mbid)
            append("?api_key=")
            append(LookupNormalize.urlEncode(apiKey))
            if (!clientKey.isNullOrEmpty()) {
                append("&client_key=")
                append(LookupNormalize.urlEncode(clientKey))
            }
        }
        return when (val res = LookupNormalize.httpGetTextResult(url, timeoutMs = FANART_TIMEOUT_MS)) {
            is LookupNormalize.HttpTextResult.Ok -> {
                val root = runCatching { JSONObject(res.text) }.getOrNull() ?: return ServiceOutcome.Failed
                val urls = pickFanart(root)
                if (urls.isEmpty()) ServiceOutcome.Miss else ServiceOutcome.Hit(LookupHit(urls))
            }
            LookupNormalize.HttpTextResult.NotFound -> ServiceOutcome.Miss
            LookupNormalize.HttpTextResult.Unauthorized -> ServiceOutcome.RejectedKey
            LookupNormalize.HttpTextResult.Busy,
            LookupNormalize.HttpTextResult.NetworkError,
            -> ServiceOutcome.Failed
        }
    }

    private suspend fun queryDiscogs(name: String, token: String): ServiceOutcome {
        discogsLimiter.acquire(DISCOGS_GAP_MS)
        val url = "https://api.discogs.com/database/search?type=artist&q=${LookupNormalize.urlEncode(name)}&per_page=10"
        val headers = mapOf("Authorization" to "Discogs token=$token")
        return when (val res = LookupNormalize.httpGetTextResult(url, headers = headers)) {
            is LookupNormalize.HttpTextResult.Ok -> {
                val root = runCatching { JSONObject(res.text) }.getOrNull() ?: return ServiceOutcome.Failed
                val urls = pickDiscogs(root, name) ?: return ServiceOutcome.Miss
                ServiceOutcome.Hit(LookupHit(urls))
            }
            LookupNormalize.HttpTextResult.NotFound -> ServiceOutcome.Miss
            LookupNormalize.HttpTextResult.Unauthorized -> ServiceOutcome.RejectedKey
            LookupNormalize.HttpTextResult.Busy,
            LookupNormalize.HttpTextResult.NetworkError,
            -> ServiceOutcome.Failed
        }
    }

    // ---- Response pickers (exact match on first relevant result) ------------------------------

    private fun sameName(candidate: String, want: String): Boolean =
        want.isNotEmpty() && LookupNormalize.normalizeForMatch(candidate) == want

    internal fun pickNetease(body: JSONObject, name: String): List<String>? {
        val want = LookupNormalize.normalizeForMatch(name)
        val artists = body.optJSONObject("result")?.optJSONArray("artists") ?: return null
        var matched: JSONObject? = null
        for (i in 0 until artists.length()) {
            val a = artists.optJSONObject(i) ?: continue
            val names = ArrayList<String>(4)
            a.optString("name", "").takeIf(String::isNotBlank)?.let(names::add)
            a.optString("trans", "").takeIf(String::isNotBlank)?.let(names::add)
            val aliases = a.optJSONArray("alias")
            if (aliases != null) {
                for (j in 0 until aliases.length()) {
                    aliases.optString(j, "").takeIf(String::isNotBlank)?.let(names::add)
                }
            }
            if (names.any { sameName(it, want) }) {
                matched = a
                break
            }
        }
        val item = matched ?: return null
        val urls = ArrayList<String>(2)
        for (k in listOf("img1v1Url", "picUrl")) {
            val raw = item.optString(k, "").trim()
            if (raw.isEmpty() || raw.contains(NETEASE_PLACEHOLDER)) continue
            val base = LookupNormalize.normalizeHttps(raw.substringBefore('?'))
            val sized = "$base?param=600y600"
            if (LookupNormalize.validateDownloadUrl(sized) && sized !in urls) {
                urls += sized
            }
        }
        return urls.takeIf { it.isNotEmpty() }
    }

    /** `strArtistAlternate` is only split on comma/semicolon-style separators, never `/`. */
    private fun audiodbAlternateMatches(alt: String, want: String): Boolean =
        sameName(alt, want) ||
            alt.split(',', '，', '、', ';', '；').any { sameName(it, want) }

    private fun pickAudiodb(body: JSONObject, name: String): LookupHit? {
        val want = LookupNormalize.normalizeForMatch(name)
        val artists = body.optJSONArray("artists") ?: return null
        var item: JSONObject? = null
        for (i in 0 until artists.length()) {
            val a = artists.optJSONObject(i) ?: continue
            if (sameName(a.optString("strArtist", ""), want)) {
                item = a
                break
            }
        }
        if (item == null) {
            for (i in 0 until artists.length()) {
                val a = artists.optJSONObject(i) ?: continue
                if (audiodbAlternateMatches(a.optString("strArtistAlternate", ""), want)) {
                    item = a
                    break
                }
            }
        }
        val matched = item ?: return null
        val thumbRaw = matched.optString("strArtistThumb", "").trim()
        val thumb = if (thumbRaw.isNotEmpty()) LookupNormalize.normalizeHttps(thumbRaw) else ""
        val urls = if (thumb.isNotEmpty() && LookupNormalize.validateDownloadUrl(thumb)) listOf(thumb) else emptyList()
        val mbidRaw = matched.optString("strMusicBrainzID", "").trim()
        val mbid = if (LookupNormalize.isValidMbid(mbidRaw)) mbidRaw else null
        return LookupHit(urls = urls, mbid = mbid)
    }

    internal fun pickFanart(body: JSONObject): List<String> {
        val list = body.optJSONArray("artistthumb") ?: return emptyList()
        val thumbs = ArrayList<Pair<Long, String>>()
        for (i in 0 until list.length()) {
            val t = list.optJSONObject(i) ?: continue
            val rawUrl = t.optString("url", "").trim()
            if (rawUrl.isEmpty()) continue
            val url = LookupNormalize.normalizeHttps(rawUrl)
            if (!LookupNormalize.validateDownloadUrl(url)) continue
            val likes = t.optString("likes", "").toLongOrNull() ?: t.optLong("likes", 0L)
            thumbs += likes to url
        }
        return thumbs.sortedByDescending { it.first }.map { it.second }.distinct().take(3)
    }

    internal fun pickDiscogs(body: JSONObject, name: String): List<String>? {
        val want = LookupNormalize.normalizeForMatch(name)
        val results = body.optJSONArray("results") ?: return null
        var matched: JSONObject? = null
        for (i in 0 until results.length()) {
            val r = results.optJSONObject(i) ?: continue
            val title = LookupNormalize.stripDiscogsDisambig(r.optString("title", ""))
            if (sameName(title, want)) {
                matched = r
                break
            }
        }
        val item = matched ?: return null
        val urls = ArrayList<String>(2)
        for (k in listOf("cover_image", "thumb")) {
            val raw = item.optString(k, "").trim()
            if (raw.isEmpty()) continue
            val u = LookupNormalize.normalizeHttps(raw)
            if ("spacer.gif" in u.lowercase()) continue
            if (LookupNormalize.validateDownloadUrl(u) && u !in urls) {
                urls += u
            }
        }
        return urls.takeIf { it.isNotEmpty() }
    }

    /** First confident MusicBrainz artist matching the canonical name, then an alias. */
    internal fun pickMusicBrainzArtist(body: JSONObject, name: String): String? {
        val want = LookupNormalize.normalizeForMatch(name)
        val artists = body.optJSONArray("artists") ?: return null
        val confident = ArrayList<JSONObject>(artists.length())
        for (i in 0 until artists.length()) {
            val a = artists.optJSONObject(i) ?: continue
            if (a.optInt("score", 0) >= 90) confident += a
        }
        val exact = confident.firstOrNull { sameName(it.optString("name", ""), want) }
        val byAlias = confident.firstOrNull { a ->
            val aliases = a.optJSONArray("aliases") ?: return@firstOrNull false
            (0 until aliases.length()).any { i ->
                aliases.optJSONObject(i)?.let { sameName(it.optString("name", ""), want) } == true
            }
        }
        val id = (exact ?: byAlias)?.optString("id", "")?.trim().orEmpty()
        return if (LookupNormalize.isValidMbid(id)) id else null
    }
}
