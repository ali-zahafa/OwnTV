package tv.own.owntv.features.privateportal

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import org.json.JSONObject
import tv.own.owntv.BuildConfig

private val Context.privatePortalDataStore by preferencesDataStore(name = "private_portal")

data class PrivatePortalState(
    val loaded: Boolean = false,
    val manifestUrl: String = BuildConfig.PRIVATE_PORTAL_URL,
    val accessToken: String = BuildConfig.PRIVATE_PORTAL_TOKEN,
    val autoSync: Boolean = true,
    val syncedIds: Set<String> = emptySet(),
    /** Maps portal playlist ID -> local Room sourceId (ONLY playlists created by the portal). */
    val portalSourceMap: Map<String, Long> = emptyMap(),
    /** Maps portal playlist ID -> content signature hash (detects edits on the web portal). */
    val portalHashMap: Map<String, String> = emptyMap(),
    val lastSyncAt: Long = 0L,
    val lastStatus: String = "",
) {
    val configured: Boolean get() = PrivatePortalManifestParser.isValidManifestUrl(manifestUrl)
}

/** Persistent DataStore backing the user's private playlist hub configuration and portal mappings. */
class PrivatePortalStore(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    val state: StateFlow<PrivatePortalState> = context.privatePortalDataStore.data
        .map { prefs ->
            PrivatePortalState(
                loaded = true,
                manifestUrl = prefs[KEY_URL]?.takeIf { it.isNotBlank() } ?: BuildConfig.PRIVATE_PORTAL_URL,
                accessToken = prefs[KEY_TOKEN]?.takeIf { it.isNotBlank() } ?: BuildConfig.PRIVATE_PORTAL_TOKEN,
                autoSync = prefs[KEY_AUTO_SYNC] ?: true,
                syncedIds = prefs[KEY_SYNCED_IDS].orEmpty(),
                portalSourceMap = decodeLongMap(prefs[KEY_SOURCE_MAP]),
                portalHashMap = decodeStringMap(prefs[KEY_HASH_MAP]),
                lastSyncAt = prefs[KEY_LAST_SYNC_AT] ?: 0L,
                lastStatus = prefs[KEY_LAST_STATUS].orEmpty(),
            )
        }
        .stateIn(scope, SharingStarted.Eagerly, PrivatePortalState())

    fun saveConfig(manifestUrl: String, accessToken: String, autoSync: Boolean) {
        scope.launch {
            context.privatePortalDataStore.edit { prefs ->
                prefs[KEY_URL] = manifestUrl.trim()
                prefs[KEY_TOKEN] = accessToken.trim()
                prefs[KEY_AUTO_SYNC] = autoSync
            }
        }
    }

    fun setAutoSync(on: Boolean) {
        scope.launch {
            context.privatePortalDataStore.edit { prefs ->
                prefs[KEY_AUTO_SYNC] = on
            }
        }
    }

    suspend fun markSynced(id: String) {
        context.privatePortalDataStore.edit { prefs ->
            prefs[KEY_SYNCED_IDS] = prefs[KEY_SYNCED_IDS].orEmpty() + id
        }
    }

    suspend fun putPortalMapping(portalId: String, sourceId: Long, signature: String) {
        context.privatePortalDataStore.edit { prefs ->
            val ids = prefs[KEY_SYNCED_IDS].orEmpty() + portalId
            val srcMap = decodeLongMap(prefs[KEY_SOURCE_MAP]).toMutableMap().apply { put(portalId, sourceId) }
            val hashMap = decodeStringMap(prefs[KEY_HASH_MAP]).toMutableMap().apply { put(portalId, signature) }
            prefs[KEY_SYNCED_IDS] = ids
            prefs[KEY_SOURCE_MAP] = encodeLongMap(srcMap)
            prefs[KEY_HASH_MAP] = encodeStringMap(hashMap)
        }
    }

    suspend fun removePortalMapping(portalId: String) {
        context.privatePortalDataStore.edit { prefs ->
            val ids = prefs[KEY_SYNCED_IDS].orEmpty() - portalId
            val srcMap = decodeLongMap(prefs[KEY_SOURCE_MAP]).toMutableMap().apply { remove(portalId) }
            val hashMap = decodeStringMap(prefs[KEY_HASH_MAP]).toMutableMap().apply { remove(portalId) }
            prefs[KEY_SYNCED_IDS] = ids
            prefs[KEY_SOURCE_MAP] = encodeLongMap(srcMap)
            prefs[KEY_HASH_MAP] = encodeStringMap(hashMap)
        }
    }

    suspend fun recordStatus(status: String) {
        context.privatePortalDataStore.edit { prefs ->
            prefs[KEY_LAST_SYNC_AT] = System.currentTimeMillis()
            prefs[KEY_LAST_STATUS] = status
        }
    }

    fun resetSyncedIds() {
        scope.launch {
            context.privatePortalDataStore.edit { prefs ->
                prefs.remove(KEY_SYNCED_IDS)
                prefs.remove(KEY_SOURCE_MAP)
                prefs.remove(KEY_HASH_MAP)
                prefs[KEY_LAST_STATUS] = ""
            }
        }
    }

    companion object {
        private val KEY_URL = stringPreferencesKey("manifest_url")
        private val KEY_TOKEN = stringPreferencesKey("access_token")
        private val KEY_AUTO_SYNC = booleanPreferencesKey("auto_sync")
        private val KEY_SYNCED_IDS = stringSetPreferencesKey("synced_ids")
        private val KEY_SOURCE_MAP = stringPreferencesKey("portal_source_map_json")
        private val KEY_HASH_MAP = stringPreferencesKey("portal_hash_map_json")
        private val KEY_LAST_SYNC_AT = longPreferencesKey("last_sync_at")
        private val KEY_LAST_STATUS = stringPreferencesKey("last_status")

        private fun decodeLongMap(raw: String?): Map<String, Long> {
            if (raw.isNullOrBlank()) return emptyMap()
            return runCatching {
                val o = JSONObject(raw)
                buildMap {
                    val keys = o.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        val v = o.optLong(k, -1L)
                        if (v > 0L) put(k, v)
                    }
                }
            }.getOrDefault(emptyMap())
        }

        private fun encodeLongMap(map: Map<String, Long>): String {
            val o = JSONObject()
            map.forEach { (k, v) -> o.put(k, v) }
            return o.toString()
        }

        private fun decodeStringMap(raw: String?): Map<String, String> {
            if (raw.isNullOrBlank()) return emptyMap()
            return runCatching {
                val o = JSONObject(raw)
                buildMap {
                    val keys = o.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        put(k, o.optString(k))
                    }
                }
            }.getOrDefault(emptyMap())
        }

        private fun encodeStringMap(map: Map<String, String>): String {
            val o = JSONObject()
            map.forEach { (k, v) -> o.put(k, v) }
            return o.toString()
        }
    }
}
