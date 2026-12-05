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
        val url = "https://api.spotify.com/v1/search?type=track,album,artist,playlist&limit=$limit&q=" + URLEncoder.encode(q, Charsets.UTF_8.name())
        val request = Request.Builder()
            .url(url)
            .get()
            .header("Authorization", "Bearer ${tokens.bearer}")
            .header("Accept", "application/json")
            .apply { tokens.clientToken?.let { header("Client-Token", it) } }
            .build()
        val text = Http.client.newCall(request).execute().use { resp ->
            val payload = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val msg = runCatching { json.parseToJsonElement(payload).jsonObject.obj("error")?.str("message") }.getOrNull()
                throw IllegalStateException(msg ?: "Spotify search failed (${resp.code})")
            }
            payload
        }
        parseWebApiSearch(json.parseToJsonElement(text).jsonObject)
    }

    private fun parseWebApiSearch(root: JsonObject): SpotifySearchResults {
        val tracks = root.obj("tracks")?.arr("items").orEmpty().mapNotNull { el ->
            val o = el.jsonObject
            val id = o.str("id") ?: return@mapNotNull null
            SpotifySearchTrack(
                id = id,
                title = o.str("name") ?: return@mapNotNull null,
                artist = o.arr("artists").orEmpty().mapNotNull { it.jsonObject.str("name") }.joinToString(", "),
                album = o.obj("album")?.str("name"),
                durationMs = o.int("duration_ms") ?: 0,
                imageUrl = o.obj("album")?.arr("images")?.firstUrl(),
                url = o.obj("external_urls")?.str("spotify") ?: "https://open.spotify.com/track/$id",
            )
        }
        val albums = root.obj("albums")?.arr("items").orEmpty().mapNotNull { el ->
            val o = el.jsonObject; val id = o.str("id") ?: return@mapNotNull null
            SpotifySearchItem(id, o.str("name") ?: return@mapNotNull null, o.arr("artists").orEmpty().mapNotNull { it.jsonObject.str("name") }.joinToString(", ").ifBlank { "Album" }, o.arr("images")?.firstUrl(), o.obj("external_urls")?.str("spotify") ?: "https://open.spotify.com/album/$id")
        }
        val artists = root.obj("artists")?.arr("items").orEmpty().mapNotNull { el ->
            val o = el.jsonObject; val id = o.str("id") ?: return@mapNotNull null
            SpotifySearchItem(id, o.str("name") ?: return@mapNotNull null, "Artist", o.arr("images")?.firstUrl(), o.obj("external_urls")?.str("spotify") ?: "https://open.spotify.com/artist/$id")
        }
        val playlists = root.obj("playlists")?.arr("items").orEmpty().mapNotNull { el ->
            val o = el.jsonObject; val id = o.str("id") ?: return@mapNotNull null
            SpotifySearchItem(id, o.str("name") ?: return@mapNotNull null, listOfNotNull("Playlist", o.obj("owner")?.str("display_name")).joinToString(" • "), o.arr("images")?.firstUrl(), o.obj("external_urls")?.str("spotify") ?: "https://open.spotify.com/playlist/$id")
        }
        return SpotifySearchResults(tracks, albums, artists, playlists)
    }
}

private fun JsonArray.firstUrl(): String? = mapNotNull { it.jsonObject.str("url") }.firstOrNull()
private fun JsonObject.obj(key: String): JsonObject? = this[key]?.takeIf { it !is JsonNull }?.let { runCatching { it.jsonObject }.getOrNull() }
private fun JsonObject.arr(key: String): JsonArray? = this[key]?.takeIf { it !is JsonNull }?.let { runCatching { it.jsonArray }.getOrNull() }
private fun JsonObject.str(key: String): String? = this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
private fun JsonObject.int(key: String): Int? = this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull
