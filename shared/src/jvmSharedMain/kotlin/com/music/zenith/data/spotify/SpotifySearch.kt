package com.music.zenith.data.spotify

import com.music.zenith.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.Request
import java.net.URLEncoder

data class SpotifySearchTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String?,
    val durationMs: Int,
    val imageUrl: String?,
    val url: String,
)

data class SpotifySearchItem(
    val id: String,
    val title: String,
    val subtitle: String?,
    val imageUrl: String?,
    val url: String,
)

data class SpotifySearchResults(
    val tracks: List<SpotifySearchTrack> = emptyList(),
    val albums: List<SpotifySearchItem> = emptyList(),
    val artists: List<SpotifySearchItem> = emptyList(),
    val playlists: List<SpotifySearchItem> = emptyList(),
) {
    val isEmpty: Boolean get() = tracks.isEmpty() && albums.isEmpty() && artists.isEmpty() && playlists.isEmpty()
}

/** Spotify search using the existing Spotify session token (same auth as Spotify library/canvas). */
object SpotifySearch {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    suspend fun search(query: String, limit: Int = 10): SpotifySearchResults = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isBlank()) return@withContext SpotifySearchResults()
        val tokens = SpotifyLibrary.auth?.tokens() ?: throw IllegalStateException("Spotify sign-in expired")

        // Prefer spclient search (works with web-player session tokens); fall back to Web API.
        runCatching { searchSpClient(q, limit, tokens) }.getOrElse { first ->
            runCatching { searchWebApi(q, limit, tokens) }.getOrElse { second ->
                val msg = listOf(first.message, second.message).firstOrNull { !it.isNullOrBlank() }.orEmpty()
                throw IllegalStateException(friendlyMessage(msg, first))
            }
        }
    }

    private fun friendlyMessage(msg: String, err: Throwable): String {
        val m = msg.lowercase()
        return when {
            "rate limit" in m || "limit exceeded" in m -> "Spotify search is rate-limited right now. Try again in a moment."
            "sign-in" in m || "expired" in m || "unauthorized" in m || "401" in m -> "Spotify sign-in expired"
            msg.isNotBlank() -> msg
            else -> err.message?.takeIf { it.isNotBlank() } ?: "Spotify search failed"
        }
    }

    private fun searchSpClient(query: String, limit: Int, tokens: SpotifyLibrary.Tokens): SpotifySearchResults {
        val url = "https://spclient.wg.spotify.com/searchview/km/v4/search/" +
            URLEncoder.encode(query, Charsets.UTF_8.name()) +
            "?limit=$limit&entityTypes=album,artist,playlist,track&imageSize=large&catalogue=premium"
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", "Bearer ${tokens.bearer}")
            .header("Accept", "application/json")
            .header("app-platform", "WebPlayer")
            .apply { tokens.clientToken?.let { header("Client-Token", it) } }
            .build()
        val text = Http.client.newCall(request).execute().use { resp ->
            val payload = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException(apiError(payload, resp.code))
            payload
        }
        return parseSpClient(json.parseToJsonElement(text).jsonObject)
    }

    private fun searchWebApi(query: String, limit: Int, tokens: SpotifyLibrary.Tokens): SpotifySearchResults {
        val url = "https://api.spotify.com/v1/search?type=track,album,artist,playlist&limit=$limit&market=from_token&q=" +
            URLEncoder.encode(query, Charsets.UTF_8.name())
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", "Bearer ${tokens.bearer}")
            .header("Accept", "application/json")
            .apply { tokens.clientToken?.let { header("Client-Token", it) } }
            .build()
        val text = Http.client.newCall(request).execute().use { resp ->
            val payload = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException(apiError(payload, resp.code))
            payload
        }
        return parseWebApiSearch(json.parseToJsonElement(text).jsonObject)
    }

    private fun apiError(payload: String, code: Int): String {
        val root = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
        val msg = root?.obj("error")?.str("message")
            ?: root?.str("error_description")
            ?: root?.str("message")
        return msg ?: "Spotify search failed ($code)"
    }

    private fun parseSpClient(root: JsonObject): SpotifySearchResults {
        val results = root.obj("results") ?: root
        val tracks = results.obj("tracks")?.arr("hits").orEmpty().mapNotNull { el ->
            val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            val id = (o.str("id") ?: o.str("uri"))?.substringAfterLast(':') ?: return@mapNotNull null
            val name = o.str("name") ?: return@mapNotNull null
            SpotifySearchTrack(
                id = id,
                title = name,
                artist = o.arr("artists").orEmpty().mapNotNull { runCatching { it.jsonObject.str("name") }.getOrNull() }.joinToString(", "),
                album = o.obj("album")?.str("name"),
                durationMs = o.int("duration_ms") ?: o.int("duration") ?: 0,
                imageUrl = o.obj("album")?.arr("images")?.bestImage() ?: o.obj("image")?.str("url") ?: o.str("image"),
                url = o.str("shareUrl") ?: "https://open.spotify.com/track/$id",
            )
        }
        val albums = results.obj("albums")?.arr("hits").orEmpty().mapNotNull { el ->
            val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            val id = (o.str("id") ?: o.str("uri"))?.substringAfterLast(':') ?: return@mapNotNull null
            val name = o.str("name") ?: return@mapNotNull null
            val artist = o.arr("artists").orEmpty().mapNotNull { runCatching { it.jsonObject.str("name") }.getOrNull() }.joinToString(", ")
            SpotifySearchItem(id, name, artist.ifBlank { "Album" }, o.arr("images")?.bestImage() ?: o.obj("image")?.str("url") ?: o.str("image"), o.str("shareUrl") ?: "https://open.spotify.com/album/$id")
        }
        val artists = results.obj("artists")?.arr("hits").orEmpty().mapNotNull { el ->
            val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            val id = (o.str("id") ?: o.str("uri"))?.substringAfterLast(':') ?: return@mapNotNull null
            val name = o.str("name") ?: return@mapNotNull null
            SpotifySearchItem(id, name, "Artist", o.arr("images")?.bestImage() ?: o.obj("image")?.str("url") ?: o.str("image"), o.str("shareUrl") ?: "https://open.spotify.com/artist/$id")
        }
        val playlists = results.obj("playlists")?.arr("hits").orEmpty().mapNotNull { el ->
            val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            val id = (o.str("id") ?: o.str("uri"))?.substringAfterLast(':') ?: return@mapNotNull null
            val name = o.str("name") ?: return@mapNotNull null
            val owner = o.str("owner") ?: o.obj("owner")?.str("name") ?: o.obj("owner")?.str("display_name")
            SpotifySearchItem(id, name, listOfNotNull("Playlist", owner).joinToString(" • "), o.arr("images")?.bestImage() ?: o.obj("image")?.str("url") ?: o.str("image"), o.str("shareUrl") ?: "https://open.spotify.com/playlist/$id")
        }
        val out = SpotifySearchResults(tracks, albums, artists, playlists)
        return if (out.isEmpty) parseWebApiSearch(root) else out
    }

    private fun parseWebApiSearch(root: JsonObject): SpotifySearchResults {
        val tracks = root.obj("tracks")?.arr("items").orEmpty().mapNotNull { el ->
            val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            val id = o.str("id") ?: o.str("uri")?.substringAfterLast(':') ?: return@mapNotNull null
            SpotifySearchTrack(
                id = id,
                title = o.str("name") ?: return@mapNotNull null,
                artist = o.arr("artists").orEmpty().mapNotNull { runCatching { it.jsonObject.str("name") }.getOrNull() }.joinToString(", "),
                album = o.obj("album")?.str("name"),
                durationMs = o.int("duration_ms") ?: 0,
                imageUrl = o.obj("album")?.arr("images")?.firstUrl(),
                url = o.obj("external_urls")?.str("spotify") ?: "https://open.spotify.com/track/$id",
            )
        }
        val albums = root.obj("albums")?.arr("items").orEmpty().mapNotNull { el ->
            val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            val id = o.str("id") ?: o.str("uri")?.substringAfterLast(':') ?: return@mapNotNull null
            SpotifySearchItem(id, o.str("name") ?: return@mapNotNull null, o.arr("artists").orEmpty().mapNotNull { runCatching { it.jsonObject.str("name") }.getOrNull() }.joinToString(", ").ifBlank { "Album" }, o.arr("images")?.firstUrl(), o.obj("external_urls")?.str("spotify") ?: "https://open.spotify.com/album/$id")
        }
        val artists = root.obj("artists")?.arr("items").orEmpty().mapNotNull { el ->
            val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            val id = o.str("id") ?: o.str("uri")?.substringAfterLast(':') ?: return@mapNotNull null
            SpotifySearchItem(id, o.str("name") ?: return@mapNotNull null, "Artist", o.arr("images")?.firstUrl(), o.obj("external_urls")?.str("spotify") ?: "https://open.spotify.com/artist/$id")
        }
        val playlists = root.obj("playlists")?.arr("items").orEmpty().mapNotNull { el ->
            val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            val id = o.str("id") ?: o.str("uri")?.substringAfterLast(':') ?: return@mapNotNull null
            SpotifySearchItem(id, o.str("name") ?: return@mapNotNull null, listOfNotNull("Playlist", o.obj("owner")?.str("display_name") ?: o.obj("owner")?.str("name")).joinToString(" • "), o.arr("images")?.firstUrl(), o.obj("external_urls")?.str("spotify") ?: "https://open.spotify.com/playlist/$id")
        }
        return SpotifySearchResults(tracks, albums, artists, playlists)
    }
}

private fun JsonArray.firstUrl(): String? = mapNotNull { runCatching { it.jsonObject.str("url") }.getOrNull() }.firstOrNull()
private fun JsonArray.bestImage(): String? {
    val imgs = mapNotNull { el ->
        val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
        val url = o.str("url") ?: return@mapNotNull null
        val w = o.int("width") ?: 0
        url to w
    }
    return imgs.maxByOrNull { it.second }?.first ?: imgs.firstOrNull()?.first
}
private fun JsonObject.obj(key: String): JsonObject? = this[key]?.takeIf { it !is JsonNull }?.let { runCatching { it.jsonObject }.getOrNull() }
private fun JsonObject.arr(key: String): JsonArray? = this[key]?.takeIf { it !is JsonNull }?.let { runCatching { it.jsonArray }.getOrNull() }
private fun JsonObject.str(key: String): String? = this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
private fun JsonObject.int(key: String): Int? = this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull