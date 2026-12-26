package tv.own.owntv.features.privateportal

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import tv.own.owntv.core.setup.SourceImporter

sealed interface PrivatePortalSyncResult {
    data object Idle : PrivatePortalSyncResult
    data object Syncing : PrivatePortalSyncResult
    data class Success(val added: Int, val skipped: Int) : PrivatePortalSyncResult
    data class Error(val message: String) : PrivatePortalSyncResult
}

/**
 * Pulls the user's private playlist hub JSON manifest and automatically imports any new
 * Xtream, M3U URL, M3U file URL, or Stalker playlist via [SourceImporter].
 */
class PrivatePortalSync(
    private val store: PrivatePortalStore,
    private val importer: SourceImporter,
    private val okHttpClient: OkHttpClient,
    private val appScope: CoroutineScope,
) {
    private val mutex = Mutex()

    private val _result = MutableStateFlow<PrivatePortalSyncResult>(PrivatePortalSyncResult.Idle)
    val result: StateFlow<PrivatePortalSyncResult> = _result.asStateFlow()

    fun syncIfAutoEnabled() {
        appScope.launch {
            val state = store.state.first { it.loaded }
            if (!state.autoSync || !state.configured) return@launch
            syncNow()
        }
    }

    fun syncAsync() {
        appScope.launch { syncNow() }
    }

    suspend fun syncNow(): PrivatePortalSyncResult {
        if (!mutex.tryLock()) return _result.value
        return try {
            val st = store.state.first { it.loaded }
            if (!st.configured) {
                return PrivatePortalSyncResult.Error("Invalid URL").also { _result.value = it }
            }
            _result.value = PrivatePortalSyncResult.Syncing
            val body = fetchManifest(st.manifestUrl, st.accessToken)
            val manifest = PrivatePortalManifestParser.parse(body)
            val existingIds = st.syncedIds.toMutableSet()
            var added = 0
            var skipped = 0
            for (item in manifest.playlists) {
                if (item.id in existingIds) {
                    skipped++
                    continue
                }
                val ok = importOne(item)
                if (ok) {
                    store.markSynced(item.id)
                    existingIds.add(item.id)
                    added++
                } else {
                    Log.w(TAG, "Failed importing private portal item id=${item.id} name=${item.name}")
                }
            }
            val summary = "ok:$added:$skipped"
            store.recordStatus(summary)
            PrivatePortalSyncResult.Success(added = added, skipped = skipped).also { _result.value = it }
        } catch (t: Throwable) {
            val msg = t.message?.take(120) ?: t::class.java.simpleName
            Log.w(TAG, "Private portal sync failed: $msg")
            store.recordStatus("err:$msg")
            PrivatePortalSyncResult.Error(msg).also { _result.value = it }
        } finally {
            mutex.unlock()
        }
    }

    private suspend fun fetchManifest(url: String, token: String): String = withContext(Dispatchers.IO) {
        val reqBuilder = Request.Builder()
            .url(url.trim())
            .header("Accept", "application/json")
        if (token.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${token.trim()}")
            reqBuilder.header("X-Portal-Key", token.trim())
        }
        okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) error("HTTP ${resp.code}")
            resp.body.string()
        }
    }

    private suspend fun importOne(item: PrivatePortalPlaylist): Boolean {
        runCatching {
            when (item) {
                is PrivatePortalPlaylist.Xtream -> importer.xtream(
                    name = item.name,
                    server = item.server,
                    username = item.username,
                    password = item.password,
                    userAgent = item.userAgent,
                    epgUrl = item.epgUrl,
                    autoRefresh = item.autoRefresh,
                    live = item.includeLive.toSyncScope(),
                    movies = item.includeMovies.toSyncScope(),
                    series = item.includeSeries.toSyncScope(),
                    preferHls = item.preferHls,
                    catchupPreferHls = item.catchupPreferHls,
                    httpReferer = item.httpReferer,
                )
                is PrivatePortalPlaylist.M3u -> importer.m3u(
                    name = item.name,
                    url = item.url,
                    userAgent = item.userAgent,
                    epgUrl = item.epgUrl,
                    autoRefresh = item.autoRefresh,
                    httpReferer = item.httpReferer,
                    catchupPreferHls = item.catchupPreferHls,
                )
                is PrivatePortalPlaylist.Stalker -> importer.stalker(
                    name = item.name,
                    portalUrl = item.portalUrl,
                    mac = item.mac,
                    serialNumber = item.serialNumber,
                    deviceId = item.deviceId,
                    deviceId2 = item.deviceId2,
                    signature = item.signature,
                    userAgent = item.userAgent,
                    autoRefresh = item.autoRefresh,
                    live = item.includeLive.toSyncScope(),
                    movies = item.includeMovies.toSyncScope(),
                    series = item.includeSeries.toSyncScope(),
                    httpReferer = item.httpReferer,
                    login = item.login,
                    password = item.password,
                )
            }
        }.onFailure { return false }
        return importer.state.value is SourceImporter.ImportState.Success
    }

    companion object {
        private const val TAG = "PrivatePortalSync"
    }
}
