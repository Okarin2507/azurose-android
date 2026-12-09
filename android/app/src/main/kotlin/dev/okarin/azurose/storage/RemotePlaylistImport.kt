package dev.okarin.azurose.storage

import org.json.JSONObject
import uniffi.azurose_ffi.EngineException
import uniffi.azurose_ffi.RemoteMatchReportDto
import uniffi.azurose_ffi.RemotePlaylistPageDto
import uniffi.azurose_ffi.RemotePlaylistSourceDto
import uniffi.azurose_ffi.RemoteTrackDto
import uniffi.azurose_ffi.AzuroseEngine
import uniffi.azurose_ffi.parseRemotePlaylistUrl
import uniffi.azurose_ffi.parseSpotifyEmbedHtml
import uniffi.azurose_ffi.parseYtWebBrowseJson
import uniffi.azurose_ffi.parseYtmBrowseJson

/** A fetched public playlist, its suggested name, and the local-library match report. */
data class RemotePlaylistFetchResult(
    val source: RemotePlaylistSourceDto,
    val suggestedName: String,
    val totalTracks: Int,
    val report: RemoteMatchReportDto,
)

/** User-facing playlist import failure (its message is shown verbatim). */
class RemotePlaylistImportException(message: String) : Exception(message)

/**
 * Public Spotify / YouTube Music playlist import, matching Azurose Linux
 * (`crates/azurose-linux/src/playlist_import.rs`) transport behavior. The pure URL/response
 * parsing and fuzzy matching live in Rust ([parseRemotePlaylistUrl], [parseSpotifyEmbedHtml],
 * [parseYtmBrowseJson], [parseYtWebBrowseJson], [AzuroseEngine.matchRemoteTracks]).
 */
object RemotePlaylistImport {
    private const val NOT_FOUND_OR_PRIVATE =
        "Playlist not found or is private. Make sure it is set to Public."
    private const val EMPTY_PLAYLIST = "No tracks were found in this playlist."
    private const val NETWORK_ERROR = "Network error while fetching playlist."
    private const val PARSE_ERROR = "Could not parse the playlist response."
    private const val EMPTY_URL = "Paste a public Spotify or YouTube / YouTube Music playlist URL."
    private const val SPOTIFY_FALLBACK_NAME = "Spotify Playlist"
    private const val YOUTUBE_FALLBACK_NAME = "YouTube Music Playlist"

    private const val MAX_CONTINUATION_PAGES = 10
    private const val MAX_REMOTE_TRACKS = 1000

    /** Fetches [rawUrl] and matches its tracks against the engine's cached library. */
    suspend fun fetch(engine: AzuroseEngine, rawUrl: String): RemotePlaylistFetchResult {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) throw RemotePlaylistImportException(EMPTY_URL)
        val ref = try {
            parseRemotePlaylistUrl(trimmed)
        } catch (e: EngineException) {
            throw RemotePlaylistImportException(e.message ?: EMPTY_URL)
        }
        return when (ref.source) {
            RemotePlaylistSourceDto.SPOTIFY -> fetchSpotify(engine, ref.id)
            RemotePlaylistSourceDto.YOU_TUBE_MUSIC -> fetchYouTubeMusic(engine, ref.id)
        }
    }

    private suspend fun fetchSpotify(engine: AzuroseEngine, id: String): RemotePlaylistFetchResult {
        val result = LookupNormalize.httpGetTextResult(
            url = "https://open.spotify.com/embed/playlist/$id",
            headers = mapOf("Accept-Language" to "en-US,en;q=0.9"),
            timeoutMs = LookupNormalize.REMOTE_TIMEOUT_MS,
            maxBytes = LookupNormalize.MAX_COVER_BYTES,
            userAgent = LookupNormalize.BROWSER_USER_AGENT,
            accept = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8",
        )
        val html = when (result) {
            is LookupNormalize.HttpTextResult.Ok -> result.text
            LookupNormalize.HttpTextResult.NotFound,
            LookupNormalize.HttpTextResult.Unauthorized,
            -> throw RemotePlaylistImportException(NOT_FOUND_OR_PRIVATE)
            LookupNormalize.HttpTextResult.Busy,
            LookupNormalize.HttpTextResult.NetworkError,
            -> throw RemotePlaylistImportException(NETWORK_ERROR)
        }
        val playlist = try {
            parseSpotifyEmbedHtml(html)
        } catch (e: EngineException) {
            throw RemotePlaylistImportException(e.message ?: PARSE_ERROR)
        }
        if (playlist.tracks.isEmpty()) throw RemotePlaylistImportException(EMPTY_PLAYLIST)
        return finish(
            engine = engine,
            source = RemotePlaylistSourceDto.SPOTIFY,
            name = playlist.title.takeIf { it.isNotBlank() } ?: SPOTIFY_FALLBACK_NAME,
            tracks = playlist.tracks,
        )
    }

    private suspend fun fetchYouTubeMusic(engine: AzuroseEngine, id: String): RemotePlaylistFetchResult {
        val browseId = if (id.startsWith("VL")) id else "VL$id"
        // Match Linux: if the YTM client fails or returns unreadable data for a non-music playlist,
        // fall through to the standard YouTube WEB browse endpoint instead of aborting early.
        val first = try {
            parseYtmPage(
                postInnertube(
                    host = "music.youtube.com",
                    clientName = "WEB_REMIX",
                    clientVersion = "1.20240724.00.00",
                    body = browseBody(browseId),
                ),
            )
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        var name = first?.title
        val tracks = ArrayList<RemoteTrackDto>((first?.tracks?.size ?: 0).coerceAtLeast(16))
        if (first != null) {
            tracks += first.tracks.take(MAX_REMOTE_TRACKS)
            var continuation = first.continuation
            var pages = 0
            val seenContinuations = HashSet<String>()
            while (pages < MAX_CONTINUATION_PAGES && tracks.size < MAX_REMOTE_TRACKS) {
                val token = continuation ?: break
                if (token.isEmpty() || !seenContinuations.add(token)) break
                pages += 1
                val page = continuationPage(
                    post = {
                        postInnertube(
                            host = "music.youtube.com",
                            clientName = "WEB_REMIX",
                            clientVersion = "1.20240724.00.00",
                            body = continuationBody(token),
                        )
                    },
                    parse = ::parseYtmPage,
                ) ?: break
                tracks += page.tracks.take((MAX_REMOTE_TRACKS - tracks.size).coerceAtLeast(0))
                continuation = page.continuation
            }
        }

        if (tracks.isEmpty()) {
            // Standard YouTube browse covers non-music playlists the YTM client cannot list.
            val webFirst = parseYtWebPage(
                postInnertube(
                    host = "www.youtube.com",
                    clientName = "WEB",
                    clientVersion = "2.20240724.00.00",
                    body = browseBody(browseId),
                ),
            )
            if (name.isNullOrBlank()) name = webFirst.title
            tracks += webFirst.tracks.take(MAX_REMOTE_TRACKS)
            var webContinuation = webFirst.continuation
            var webPages = 0
            val seenWeb = HashSet<String>()
            while (webPages < MAX_CONTINUATION_PAGES && tracks.size < MAX_REMOTE_TRACKS) {
                val token = webContinuation ?: break
                if (token.isEmpty() || !seenWeb.add(token)) break
                webPages += 1
                val page = continuationPage(
                    post = {
                        postInnertube(
                            host = "www.youtube.com",
                            clientName = "WEB",
                            clientVersion = "2.20240724.00.00",
                            body = continuationBody(token),
                        )
                    },
                    parse = ::parseYtWebPage,
                ) ?: break
                tracks += page.tracks.take((MAX_REMOTE_TRACKS - tracks.size).coerceAtLeast(0))
                webContinuation = page.continuation
            }
        }

        if (tracks.isEmpty()) throw RemotePlaylistImportException(NOT_FOUND_OR_PRIVATE)
        return finish(
            engine = engine,
            source = RemotePlaylistSourceDto.YOU_TUBE_MUSIC,
            name = name?.takeIf { it.isNotBlank() } ?: YOUTUBE_FALLBACK_NAME,
            tracks = tracks,
        )
    }

    private fun finish(
        engine: AzuroseEngine,
        source: RemotePlaylistSourceDto,
        name: String,
        tracks: List<RemoteTrackDto>,
    ): RemotePlaylistFetchResult {
        val report = try {
            engine.matchRemoteTracks(tracks)
        } catch (e: EngineException) {
            throw RemotePlaylistImportException(e.message ?: "Could not match the playlist against your library")
        }
        return RemotePlaylistFetchResult(
            source = source,
            suggestedName = name,
            totalTracks = tracks.size,
            report = report,
        )
    }

    private fun browseBody(browseId: String): JSONObject = JSONObject().put("browseId", browseId)

    private fun continuationBody(token: String): JSONObject = JSONObject().put("continuation", token)

    /**
     * A continuation page is best-effort like Linux: a network or parse failure just ends the
     * pagination with the tracks collected so far, instead of failing the whole import.
     */
    private suspend fun continuationPage(
        post: suspend () -> String,
        parse: (String) -> RemotePlaylistPageDto,
    ): RemotePlaylistPageDto? = try {
        parse(post())
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private suspend fun postInnertube(
        host: String,
        clientName: String,
        clientVersion: String,
        body: JSONObject,
    ): String {
        body.put(
            "context",
            JSONObject().put(
                "client",
                JSONObject().apply {
                    put("clientName", clientName)
                    put("clientVersion", clientVersion)
                    put("hl", "en")
                    put("gl", "US")
                },
            ),
        )
        val url = "https://$host/youtubei/v1/browse?prettyPrint=false"
        val headers = mapOf(
            "Origin" to "https://$host",
            "Referer" to "https://$host/",
            "Accept-Language" to "en-US,en;q=0.9",
        )
        return when (val res = LookupNormalize.httpPostJson(
            url = url,
            jsonBody = body.toString(),
            headers = headers,
            timeoutMs = LookupNormalize.REMOTE_TIMEOUT_MS,
            maxBytes = LookupNormalize.MAX_COVER_BYTES,
        )) {
            is LookupNormalize.HttpTextResult.Ok -> res.text
            LookupNormalize.HttpTextResult.NotFound,
            LookupNormalize.HttpTextResult.Unauthorized,
            -> throw RemotePlaylistImportException(NOT_FOUND_OR_PRIVATE)
            LookupNormalize.HttpTextResult.Busy,
            LookupNormalize.HttpTextResult.NetworkError,
            -> throw RemotePlaylistImportException(NETWORK_ERROR)
        }
    }

    private fun parseYtmPage(body: String): RemotePlaylistPageDto = try {
        parseYtmBrowseJson(body)
    } catch (e: EngineException) {
        throw RemotePlaylistImportException(e.message ?: PARSE_ERROR)
    }

    private fun parseYtWebPage(body: String): RemotePlaylistPageDto = try {
        parseYtWebBrowseJson(body)
    } catch (e: EngineException) {
        throw RemotePlaylistImportException(e.message ?: PARSE_ERROR)
    }
}
