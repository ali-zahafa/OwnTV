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

import tv.own.owntv.BuildConfig

private val Context.privatePortalDataStore by preferencesDataStore(name = "private_portal")

data class PrivatePortalState(
    val loaded: Boolean = false,
    val manifestUrl: String = BuildConfig.PRIVATE_PORTAL_URL,
    val accessToken: String = BuildConfig.PRIVATE_PORTAL_TOKEN,
    val autoSync: Boolean = true,
    val syncedIds: Set<String> = emptySet(),
    val lastSyncAt: Long = 0L,
    val lastStatus: String = "",
) {
    val configured: Boolean get() = PrivatePortalManifestParser.isValidManifestUrl(manifestUrl)
}

/** Persistent DataStore backing the user's private playlist hub configuration and synced IDs. */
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
                prefs[KEY_LAST_STATUS] = ""
            }
        }
    }

    companion object {
        private val KEY_URL = stringPreferencesKey("manifest_url")
        private val KEY_TOKEN = stringPreferencesKey("access_token")
        private val KEY_AUTO_SYNC = booleanPreferencesKey("auto_sync")
        private val KEY_SYNCED_IDS = stringSetPreferencesKey("synced_ids")
        private val KEY_LAST_SYNC_AT = longPreferencesKey("last_sync_at")
        private val KEY_LAST_STATUS = stringPreferencesKey("last_status")
    }
}
