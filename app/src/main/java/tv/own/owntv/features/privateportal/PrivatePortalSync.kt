package tv.own.owntv.features.privateportal

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import androidx.room.execSQL
import androidx.room.useWriterConnection
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.settings.SettingsRepository
import tv.own.owntv.core.setup.SourceImporter

sealed interface PrivatePortalSyncResult {
    data object Idle : PrivatePortalSyncResult
    data object Syncing : PrivatePortalSyncResult
    data class Success(val added: Int, val skipped: Int) : PrivatePortalSyncResult
    data class Error(val message: String) : PrivatePortalSyncResult
}

/**
 * Two-way sync between OwnTV and the user's private Cloudflare playlist hub:
 * 1) Automatically merges any unnamed phantom profiles created by earlier syncs into the real
 *    active/named profile so their playlists live inside that profile instead of a separate one.
 * 2) Pushes the app's existing profiles to `/api/profiles` so the web page lists every profile.
 * 3) Pulls `/api/manifest` and imports each new playlist directly into its targeted existing
 *    profile (via [SourceImporter.useProfile]) — never creating a phantom new profile.
 */
class PrivatePortalSync(
    private val store: PrivatePortalStore,
    private val importer: SourceImporter,
    private val okHttpClient: OkHttpClient,
    private val appScope: CoroutineScope,
    private val profileDao: ProfileDao,
    private val settings: SettingsRepository,
    private val db: OwnTVDatabase,
) {
    private val mutex = Mutex()
    @Volatile private var observingProfiles = false

    private val _result = MutableStateFlow<PrivatePortalSyncResult>(PrivatePortalSyncResult.Idle)
    val result: StateFlow<PrivatePortalSyncResult> = _result.asStateFlow()

    fun syncIfAutoEnabled() {
        ensureProfileObserver()
        appScope.launch {
            val state = store.state.first { it.loaded }
            if (!state.autoSync || !state.configured) return@launch
            syncNow()
        }
    }

    fun syncAsync() {
        ensureProfileObserver()
        appScope.launch { syncNow() }
    }

    private fun ensureProfileObserver() {
        if (observingProfiles) return
        observingProfiles = true
        appScope.launch {
            profileDao.observeAll()
                .distinctUntilChanged { a, b ->
                    a.map { Triple(it.id, it.name, it.isKids) } == b.map { Triple(it.id, it.name, it.isKids) }
                }
                .collect { all ->
                    val realProfiles = all.filter { it.id > 0L && it.name.isNotBlank() }
                    val st = store.state.first { it.loaded }
                    if (st.configured && realProfiles.isNotEmpty()) {
                        runCatching { pushProfiles(st.manifestUrl, st.accessToken, realProfiles) }
                    }
                }
        }
    }

    suspend fun syncNow(): PrivatePortalSyncResult {
        if (!mutex.tryLock()) return _result.value
        return try {
            val st = store.state.first { it.loaded }
            if (!st.configured) {
                return PrivatePortalSyncResult.Error("Invalid URL").also { _result.value = it }
            }
            _result.value = PrivatePortalSyncResult.Syncing
            val allProfiles = profileDao.getAllOnce()
            val realProfiles = allProfiles.filter { it.id > 0L && it.name.isNotBlank() }
            val currentActiveId = settings.activeProfileId.first().takeIf { it >= 0L }
            val mergeTarget = realProfiles.firstOrNull { it.id == currentActiveId } ?: realProfiles.firstOrNull()
            val phantoms = allProfiles.filter { it.id > 0L && it.name.isBlank() }
            if (mergeTarget != null && phantoms.isNotEmpty()) {
                runCatching { mergePhantomProfilesInto(mergeTarget.id, phantoms) }
                    .onSuccess { Log.i(TAG, "Merged ${phantoms.size} unnamed profile(s) into profileId=${mergeTarget.id} (${mergeTarget.name})") }
                    .onFailure { Log.w(TAG, "Failed merging phantom profiles: ${it.message}") }
            }
            val profiles = profileDao.getAllOnce().filter { it.id > 0L && it.name.isNotBlank() }
            if (profiles.isNotEmpty()) {
                runCatching { pushProfiles(st.manifestUrl, st.accessToken, profiles) }
                    .onFailure { Log.w(TAG, "Profile push skipped: ${it.message}") }
            }
            val activeProfileId = settings.activeProfileId.first().takeIf { it >= 0L }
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
                val targetProfileId = PrivatePortalManifestParser.resolveTargetProfileId(
                    item = item,
                    profiles = profiles,
                    activeProfileId = activeProfileId,
                )
                if (targetProfileId == null) {
                    Log.w(TAG, "No existing profile available for private portal item id=${item.id}")
                    continue
                }
                val ok = importOne(item, targetProfileId)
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

    private suspend fun mergePhantomProfilesInto(targetProfileId: Long, phantoms: List<ProfileEntity>) {
        if (phantoms.isEmpty()) return
        val phantomIds = phantoms.map { it.id }.filter { it != targetProfileId }
        if (phantomIds.isEmpty()) return
        db.useWriterConnection { conn ->
            for (pid in phantomIds) {
                conn.execSQL(
                    "INSERT OR IGNORE INTO `profile_source` (`profileId`, `sourceId`) " +
                        "SELECT $targetProfileId, `sourceId` FROM `profile_source` WHERE `profileId` = $pid",
                )
                conn.execSQL("DELETE FROM `profile_source` WHERE `profileId` = $pid")
                conn.execSQL("DELETE FROM `profiles` WHERE `id` = $pid")
            }
        }
        if (settings.activeProfileId.first() in phantomIds) {
            settings.setActiveProfile(targetProfileId)
        }
    }

    private suspend fun pushProfiles(
        manifestUrl: String,
        token: String,
        profiles: List<ProfileEntity>,
    ) = withContext(Dispatchers.IO) {
        val url = PrivatePortalManifestParser.profilesEndpoint(manifestUrl)
        val payload = PrivatePortalManifestParser.encodeProfilesPayload(profiles)
        val reqBuilder = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .post(payload.toRequestBody("application/json; charset=utf-8".toMediaType()))
        if (token.isNotBlank()) {
            reqBuilder.header("Authorization", "Bearer ${token.trim()}")
            reqBuilder.header("X-Portal-Key", token.trim())
        }
        okHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                Log.w(TAG, "pushProfiles HTTP ${resp.code}")
            }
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

    private suspend fun importOne(item: PrivatePortalPlaylist, targetProfileId: Long): Boolean {
        runCatching {
            // Attach straight to the targeted existing profile so SourceImporter never creates a phantom one.
            importer.reset()
            importer.useProfile(targetProfileId)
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
