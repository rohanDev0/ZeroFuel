package com.music.zenith.data.spotify

import com.music.zenith.data.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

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
    val topGenre: String? = null,
    val chips: List<String> = emptyList(),
) {
    val isEmpty: Boolean get() = tracks.isEmpty() && albums.isEmpty() && artists.isEmpty() && playlists.isEmpty()
}

/** Spotify search using the existing Spotify session token (same auth as Spotify library/canvas). */
object SpotifySearch {
    private const val GQL = "https://api-partner.spotify.com/pathfinder/v2/query"
    private const val SEARCH_HASH = "dd4baf2c2759133c5422531bda654eadd8363589991778e0496abb8b9d9a40bc"
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val mediaType = "application/json; charset=utf-8".toMediaType()

    suspend fun search(query: String, limit: Int = 10): SpotifySearchResults = withContext(Dispatchers.IO) {
        val q = query.trim()
        if (q.isBlank()) return@withContext SpotifySearchResults()
        val tokens = SpotifyLibrary.auth?.tokens() ?: throw IllegalStateException(
            if (SpotifyLibrary.auth == null) "Spotify unavailable" else "Spotify session expired"
        )

        val variables = buildJsonObject {
            put("searchTerm", q)
            put("offset", 0)
            put("limit", limit)
            put("numberOfTopResults", 5)
            put("includeAudiobooks", false)
            put("includeArtistHasConcertsField", false)
            put("includePreReleases", true)
            put("includeLocalConcertsField", false)
            put("includeAuthors", false)
            put(
                "sectionFilters",
                buildJsonArray {
                    add(kotlinx.serialization.json.JsonPrimitive("Artist"))
                    add(kotlinx.serialization.json.JsonPrimitive("Album"))
                    add(kotlinx.serialization.json.JsonPrimitive("Track"))
                    add(kotlinx.serialization.json.JsonPrimitive("Playlist"))
                    add(kotlinx.serialization.json.JsonPrimitive("Genre"))
                },
            )
        }

        val body = buildJsonObject {
            put("variables", variables)
            put("operationName", "searchDesktop")
            put("extensions", buildJsonObject {
                put("persistedQuery", buildJsonObject {
                    put("version", 1)
                    put("sha256Hash", SEARCH_HASH)
                })
            })
        }

        val request = Request.Builder()
            .url(GQL)
            .post(body.toString().toRequestBody(mediaType))
            .header("Authorization", "Bearer ${tokens.bearer}")
            .header("Accept", "application/json")
            .header("app-platform", "WebPlayer")
            .header("Origin", "https://open.spotify.com")
            .header("Referer", "https://open.spotify.com/")
            .apply { tokens.clientToken?.let { header("Client-Token", it) } }
            .build()

        val text = Http.client.newCall(request).execute().use { resp ->
            val payload = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw IllegalStateException(apiError(payload, resp.code))
            payload
        }
        val root = json.parseToJsonElement(text).jsonObject
        val gqlError = root.arr("errors")?.firstOrNull()?.jsonObject?.str("message")
        if (!gqlError.isNullOrBlank()) throw IllegalStateException(gqlError)
        val data = root.obj("data")?.obj("searchV2") ?: return@withContext SpotifySearchResults()
        parseSearchV2(data)
    }

    private fun apiError(payload: String, code: Int): String {
        val root = runCatching { json.parseToJsonElement(payload).jsonObject }.getOrNull()
        val msg = root?.obj("error")?.str("message")
            ?: root?.str("error_description")
            ?: root?.str("message")
        val m = (msg ?: "").lowercase()
        return when {
            "rate limit" in m || "limit exceeded" in m -> "Spotify search is rate-limited right now. Try again in a moment."
            "sign-in" in m || "expired" in m || "unauthorized" in m || code == 401 || code == 403 -> "Spotify sign-in expired"
            !msg.isNullOrBlank() -> msg
            else -> "Spotify search failed ($code)"
        }
    }

    private fun parseSearchV2(v2: JsonObject): SpotifySearchResults {
        val tracks = v2.obj("tracksV2")?.arr("items").orEmpty().mapNotNull { el ->
            val item = el.jsonObject.obj("item")?.obj("data") ?: return@mapNotNull null
            val uri = item.str("uri") ?: return@mapNotNull null
            val id = uri.substringAfterLast(':').takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = item.str("name") ?: return@mapNotNull null
            val artists = item.obj("artists")?.arr("items").orEmpty().mapNotNull { it.jsonObject.obj("profile")?.str("name") ?: it.jsonObject.str("name") }
            val album = item.obj("albumOfTrack")
            SpotifySearchTrack(
                id = id,
                title = name,
                artist = artists.joinToString(", "),
                album = album?.str("name"),
                durationMs = item.obj("duration")?.int("totalMilliseconds") ?: 0,
                imageUrl = album?.obj("coverArt")?.arr("sources")?.bestImage(),
                url = "https://open.spotify.com/track/$id",
            )
        }

        val albums = v2.obj("albumsV2")?.arr("items").orEmpty().mapNotNull { el ->
            val item = el.jsonObject.obj("data") ?: return@mapNotNull null
            val uri = item.str("uri") ?: return@mapNotNull null
            val id = uri.substringAfterLast(':').takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = item.str("name") ?: return@mapNotNull null
            val artist = item.obj("artists")?.arr("items").orEmpty().mapNotNull { it.jsonObject.obj("profile")?.str("name") }.joinToString(", ")
            val year = item.obj("date")?.int("year")?.toString()
            SpotifySearchItem(id, name, listOfNotNull(artist.takeIf { it.isNotBlank() }, year).joinToString(" • ").ifBlank { "Album" }, item.obj("coverArt")?.arr("sources")?.bestImage(), "https://open.spotify.com/album/$id")
        }

        val artists = v2.obj("artists")?.arr("items").orEmpty().mapNotNull { el ->
            val item = el.jsonObject.obj("data") ?: return@mapNotNull null
            val uri = item.str("uri") ?: return@mapNotNull null
            val id = uri.substringAfterLast(':').takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = item.obj("profile")?.str("name") ?: item.str("name") ?: return@mapNotNull null
            SpotifySearchItem(id, name, "Artist", item.obj("visuals")?.obj("avatarImage")?.arr("sources")?.bestImage(), "https://open.spotify.com/artist/$id")
        }

        val playlists = v2.obj("playlists")?.arr("items").orEmpty().mapNotNull { el ->
            val item = el.jsonObject.obj("data") ?: return@mapNotNull null
            val uri = item.str("uri") ?: return@mapNotNull null
            val id = uri.substringAfterLast(':').takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val name = item.str("name") ?: return@mapNotNull null
            val owner = item.obj("ownerV2")?.obj("data")?.str("name")
            SpotifySearchItem(id, name, listOfNotNull("Playlist", owner).joinToString(" • "), item.obj("images")?.arr("items").orEmpty().firstOrNull()?.jsonObject?.arr("sources")?.bestImage(), "https://open.spotify.com/playlist/$id")
        }

        val topGenre = v2.obj("topResultsV2")?.arr("itemsV2").orEmpty().firstNotNullOfOrNull { el ->
            val item = runCatching { el.jsonObject.obj("item")?.obj("data") }.getOrNull() ?: return@firstNotNullOfOrNull null
            val uri = item.str("uri").orEmpty()
            if (uri.startsWith("spotify:genre:")) item.str("name") else null
        }
        val chips = v2.obj("chipOrder")?.arr("items").orEmpty().mapNotNull { el ->
            runCatching { el.jsonObject.str("typeName") }.getOrNull()
        }.filter { it.isNotBlank() }

        return SpotifySearchResults(tracks, albums, artists, playlists, topGenre, chips)
    }
}

private fun JsonArray.bestImage(): String? {
    val imgs = mapNotNull { el ->
        val o = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
        val url = o.str("url") ?: return@mapNotNull null
        val w = o.int("width") ?: 0
        val h = o.int("height") ?: 0
        Triple(url, w, h)
    }
    return imgs.maxByOrNull { it.second * 10000 + it.third }?.first ?: imgs.firstOrNull()?.first
}
private fun JsonObject.obj(key: String): JsonObject? = this[key]?.takeIf { it !is JsonNull }?.let { runCatching { it.jsonObject }.getOrNull() }
private fun JsonObject.arr(key: String): JsonArray? = this[key]?.takeIf { it !is JsonNull }?.let { runCatching { it.jsonArray }.getOrNull() }
private fun JsonObject.str(key: String): String? = this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.contentOrNull
private fun JsonObject.int(key: String): Int? = this[key]?.takeIf { it !is JsonNull }?.jsonPrimitive?.intOrNull