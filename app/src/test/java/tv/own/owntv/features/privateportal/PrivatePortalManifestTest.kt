package tv.own.owntv.features.privateportal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.core.settings.PlaylistRefresh

class PrivatePortalManifestTest {

    @Test
    fun parsesAllSupportedPlaylistTypes() {
        val json = """
            {
              "version": 1,
              "playlists": [
                {
                  "id": "xt-1",
                  "type": "xtream",
                  "name": "Main Xtream",
                  "server": "http://panel.example:8080",
                  "username": "user1",
                  "password": "pw1",
                  "epgUrl": "http://epg.example/xmltv.xml",
                  "autoRefresh": "EVERY_12_HOURS",
                  "live": true,
                  "movies": true,
                  "series": false
                },
                {
                  "id": "m3u-1",
                  "type": "m3u",
                  "name": "Remote M3U",
                  "url": "https://example.com/list.m3u8"
                },
                {
                  "id": "m3uf-1",
                  "type": "m3u_file",
                  "name": "Uploaded File",
                  "url": "https://my-hub.workers.dev/api/files/m3uf-1.m3u?token=abc"
                },
                {
                  "id": "st-1",
                  "type": "stalker",
                  "name": "Stalker Portal",
                  "portalUrl": "http://portal.example/stalker_portal/c/",
                  "mac": "00:1A:79:AA:BB:CC",
                  "serialNumber": "SN123",
                  "live": true,
                  "movies": false,
                  "series": false
                },
                {
                  "id": "bad-1",
                  "type": "unknown",
                  "name": "Ignore Me"
                }
              ]
            }
        """.trimIndent()

        val manifest = PrivatePortalManifestParser.parse(json)
        assertEquals(1, manifest.version)
        assertEquals(4, manifest.playlists.size)

        val xt = manifest.playlists[0] as PrivatePortalPlaylist.Xtream
        assertEquals("xt-1", xt.id)
        assertEquals("http://panel.example:8080", xt.server)
        assertEquals("user1", xt.username)
        assertEquals("pw1", xt.password)
        assertFalse(xt.includeSeries)
        assertEquals(PlaylistRefresh.OFF, xt.autoRefresh)

        val m3u = manifest.playlists[1] as PrivatePortalPlaylist.M3u
        assertEquals("https://example.com/list.m3u8", m3u.url)

        val m3uFile = manifest.playlists[2] as PrivatePortalPlaylist.M3u
        assertEquals("m3uf-1", m3uFile.id)

        val stalker = manifest.playlists[3] as PrivatePortalPlaylist.Stalker
        assertEquals("00:1A:79:AA:BB:CC", stalker.mac)
        assertEquals("SN123", stalker.serialNumber)
    }

    @Test
    fun validatesManifestUrls() {
        assertTrue(PrivatePortalManifestParser.isValidManifestUrl("https://my-portal.workers.dev/api/manifest"))
        assertTrue(PrivatePortalManifestParser.isValidManifestUrl("http://192.168.1.50:8787/api/manifest"))
        assertFalse(PrivatePortalManifestParser.isValidManifestUrl("ftp://example.com/manifest.json"))
        assertFalse(PrivatePortalManifestParser.isValidManifestUrl(""))
    }

    @Test
    fun resolvesTargetProfileByIdThenNameThenActiveThenFirst() {
        val profiles = listOf(
            tv.own.owntv.core.database.entity.ProfileEntity(id = 1L, name = "ali", avatarColor = 0, avatarId = 0),
            tv.own.owntv.core.database.entity.ProfileEntity(id = 2L, name = "Kids", avatarColor = 0, avatarId = 1, isKids = true),
        )
        val byId = PrivatePortalPlaylist.M3u(id = "1", name = "A", url = "http://x/1.m3u", profileId = 2L)
        val byName = PrivatePortalPlaylist.M3u(id = "2", name = "B", url = "http://x/2.m3u", profileName = "kids")
        val fallbackActive = PrivatePortalPlaylist.M3u(id = "3", name = "C", url = "http://x/3.m3u")
        val missingId = PrivatePortalPlaylist.M3u(id = "4", name = "D", url = "http://x/4.m3u", profileId = 99L)

        assertEquals(2L, PrivatePortalManifestParser.resolveTargetProfileId(byId, profiles, 1L))
        assertEquals(2L, PrivatePortalManifestParser.resolveTargetProfileId(byName, profiles, 1L))
        assertEquals(1L, PrivatePortalManifestParser.resolveTargetProfileId(fallbackActive, profiles, 1L))
        assertEquals(2L, PrivatePortalManifestParser.resolveTargetProfileId(missingId, profiles, 2L))
        assertEquals(null, PrivatePortalManifestParser.resolveTargetProfileId(fallbackActive, emptyList(), 1L))
    }

    @Test
    fun derivesProfilesEndpointFromManifestUrl() {
        assertEquals(
            "https://owntv-private-portal.owntv-c65cb4be.workers.dev/api/profiles",
            PrivatePortalManifestParser.profilesEndpoint("https://owntv-private-portal.owntv-c65cb4be.workers.dev/api/manifest"),
        )
    }

    @Test
    fun parsesProfilesAndDetectsEditsAndDeletions() {
        val json = """
            {
              "version": 2,
              "profiles": [
                { "id": 1, "name": "ali", "isKids": false, "avatarId": 0 }
              ],
              "playlists": [
                { "id": "s1", "type": "stalker", "name": "Tango", "portalUrl": "http://p/c/", "mac": "00:1A:79:00:00:01", "rev": 2 }
              ]
            }
        """.trimIndent()
        val manifest = PrivatePortalManifestParser.parse(json)
        assertEquals(1, manifest.profiles.size)
        assertEquals("ali", manifest.profiles[0].name)
        assertEquals(2, manifest.playlists[0].rev)

        val edited = (manifest.playlists[0] as PrivatePortalPlaylist.Stalker).copy(name = "Tango HD")
        assertTrue(manifest.playlists[0].contentSignature() != edited.contentSignature())

        val deleted = PrivatePortalManifestParser.deletedPortalIds(
            managedSourceMap = mapOf("s1" to 10L, "s2" to 11L),
            remoteIds = setOf("s1"),
        )
        assertEquals(listOf("s2"), deleted)
    }
}
