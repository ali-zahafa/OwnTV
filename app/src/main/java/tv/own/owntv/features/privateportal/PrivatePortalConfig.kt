package tv.own.owntv.features.privateportal

import org.json.JSONArray
import org.json.JSONObject
import tv.own.owntv.core.settings.PlaylistRefresh
import tv.own.owntv.core.sync.SyncScopeChoice

/**
 * Pure Kotlin model + parser for a user's private playlist hub JSON manifest.
 *
 * Schema:
 * ```json
 * {
 *   "version": 1,
 *   "playlists": [
 *     { "id": "p1", "type": "xtream", "name": "My Xtream", "server": "http://...", "username": "u", "password": "p" },
 *     { "id": "p2", "type": "m3u", "name": "My M3U URL", "url": "https://..." },
 *     { "id": "p3", "type": "m3u_file", "name": "Uploaded M3U", "url": "https://portal/api/files/p3.m3u?token=..." },
 *     { "id": "p4", "type": "stalker", "name": "My Stalker", "portalUrl": "http://.../c/", "mac": "00:1A:79:..." }
 *   ]
 * }
 * ```
 */
sealed interface PrivatePortalPlaylist {
    val id: String
    val name: String
    val userAgent: String
    val httpReferer: String
    val autoRefresh: PlaylistRefresh

    data class Xtream(
        override val id: String,
        override val name: String,
        val server: String,
        val username: String,
        val password: String,
        override val userAgent: String = "",
        override val httpReferer: String = "",
        val epgUrl: String = "",
        override val autoRefresh: PlaylistRefresh = PlaylistRefresh.OFF,
        val includeLive: Boolean = true,
        val includeMovies: Boolean = true,
        val includeSeries: Boolean = true,
        val preferHls: Boolean = false,
        val catchupPreferHls: Boolean = false,
    ) : PrivatePortalPlaylist

    data class M3u(
        override val id: String,
        override val name: String,
        val url: String,
        override val userAgent: String = "",
        override val httpReferer: String = "",
        val epgUrl: String = "",
        override val autoRefresh: PlaylistRefresh = PlaylistRefresh.OFF,
        val catchupPreferHls: Boolean = false,
    ) : PrivatePortalPlaylist

    data class Stalker(
        override val id: String,
        override val name: String,
        val portalUrl: String,
        val mac: String,
        val serialNumber: String = "",
        val deviceId: String = "",
        val deviceId2: String = "",
        val signature: String = "",
        override val userAgent: String = "",
        override val httpReferer: String = "",
        override val autoRefresh: PlaylistRefresh = PlaylistRefresh.OFF,
        val includeLive: Boolean = true,
        val includeMovies: Boolean = false,
        val includeSeries: Boolean = false,
        val login: String = "",
        val password: String = "",
    ) : PrivatePortalPlaylist
}

fun Boolean.toSyncScope(): SyncScopeChoice = if (this) SyncScopeChoice.Now else SyncScopeChoice.Later

data class PrivatePortalManifest(
    val version: Int,
    val playlists: List<PrivatePortalPlaylist>,
)

object PrivatePortalManifestParser {
    fun parse(jsonText: String): PrivatePortalManifest {
        val root = JSONObject(jsonText.trim())
        val version = root.optInt("version", 1)
        val arr = root.optJSONArray("playlists") ?: JSONArray()
        val parsed = buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                parseEntry(obj, i)?.let(this::add)
            }
        }
        return PrivatePortalManifest(version = version, playlists = parsed)
    }

    private fun parseEntry(o: JSONObject, index: Int): PrivatePortalPlaylist? {
        val type = o.optString("type").trim().lowercase()
        val rawId = o.optString("id").trim().ifEmpty { "${type}_$index" }
        val name = o.optString("name").trim().ifEmpty { "Playlist ${index + 1}" }
        val userAgent = o.optString("userAgent").trim()
        val httpReferer = o.optString("httpReferer").trim()
        val autoRefresh = parseRefresh(o.optString("autoRefresh"))

        return when (type) {
            "xtream" -> {
                val server = o.optString("server").ifBlank { o.optString("serverUrl") }.trim()
                val username = o.optString("username").trim()
                val password = o.optString("password").trim()
                if (server.isEmpty() || username.isEmpty()) return null
                PrivatePortalPlaylist.Xtream(
                    id = rawId,
                    name = name,
                    server = server,
                    username = username,
                    password = password,
                    userAgent = userAgent,
                    httpReferer = httpReferer,
                    epgUrl = o.optString("epgUrl").trim(),
                    autoRefresh = autoRefresh,
                    includeLive = o.optBoolean("live", true),
                    includeMovies = o.optBoolean("movies", true),
                    includeSeries = o.optBoolean("series", true),
                    preferHls = o.optBoolean("preferHls", false),
                    catchupPreferHls = o.optBoolean("catchupPreferHls", false),
                )
            }
            "m3u", "m3u_url", "m3u_file" -> {
                val url = o.optString("url").trim()
                if (url.isEmpty()) return null
                PrivatePortalPlaylist.M3u(
                    id = rawId,
                    name = name,
                    url = url,
                    userAgent = userAgent,
                    httpReferer = httpReferer,
                    epgUrl = o.optString("epgUrl").trim(),
                    autoRefresh = autoRefresh,
                    catchupPreferHls = o.optBoolean("catchupPreferHls", false),
                )
            }
            "stalker" -> {
                val portalUrl = o.optString("portalUrl").ifBlank { o.optString("url") }.trim()
                val mac = o.optString("mac").trim()
                if (portalUrl.isEmpty() || mac.isEmpty()) return null
                PrivatePortalPlaylist.Stalker(
                    id = rawId,
                    name = name,
                    portalUrl = portalUrl,
                    mac = mac,
                    serialNumber = o.optString("serialNumber").trim(),
                    deviceId = o.optString("deviceId").trim(),
                    deviceId2 = o.optString("deviceId2").trim(),
                    signature = o.optString("signature").trim(),
                    userAgent = userAgent,
                    httpReferer = httpReferer,
                    autoRefresh = autoRefresh,
                    includeLive = o.optBoolean("live", true),
                    includeMovies = o.optBoolean("movies", false),
                    includeSeries = o.optBoolean("series", false),
                    login = o.optString("login").trim(),
                    password = o.optString("password").trim(),
                )
            }
            else -> null
        }
    }

    private fun parseRefresh(value: String): PlaylistRefresh =
        PlaylistRefresh.parse(value.takeIf { it.isNotBlank() })

    fun isValidManifestUrl(url: String): Boolean {
        val trimmed = url.trim().lowercase()
        return trimmed.startsWith("https://") || trimmed.startsWith("http://")
    }
}
