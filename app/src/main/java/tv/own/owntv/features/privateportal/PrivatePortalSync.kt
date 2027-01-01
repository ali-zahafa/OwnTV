package tv.own.owntv.features.privateportal

import android.util.Log
import androidx.room.execSQL
import androidx.room.useWriterConnection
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
import tv.own.owntv.core.database.OwnTVDatabase
import tv.own.owntv.core.database.dao.ProfileDao
import tv.own.owntv.core.database.dao.SourceDao
import tv.own.owntv.core.database.entity.ProfileEntity
import tv.own.owntv.core.database.entity.SourceEntity
import tv.own.owntv.core.model.SourceType
import tv.own.owntv.core.repository.SourceRepository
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
 * 1) Automatically merges any unnamed phantom profiles into the real active/named profile.
 * 2) On a fresh install with zero profiles, restores profiles from `/api/manifest` automatically.
 * 3) Pushes real profiles to `/api/profiles` so the web page lists every profile.
 * 4) Pulls `/api/manifest`:
 *    - Adds new playlists directly into their targeted profile.
 *    - Updates playlists edited on the web portal (portal-managed only).
 *    - Deletes playlists removed on the web portal (portal-managed only — never touches local-only playlists).
 */
class PrivatePortalSync(
    private val store: PrivatePortalStore,
    private val importer: SourceImporter,
    private val okHttpClient: OkHttpClient,
    private val appScope: CoroutineScope,
    private val profileDao: ProfileDao,
    private val settings: SettingsRepository,
    private val db: OwnTVDatabase,
    private val sourceDao: SourceDao,
    private val sourceRepository: SourceRepository,
) {
    private val mutex = Mutex()
    @Volatile private var observingProfiles = false

    private val _result = MutableStateFlow<PrivatePortalSyncResult>(PrivatePortalSyncResult.Idle)
    val result: StateFlow<PrivatePortalSyncResult> = _result.asStateFlow()

    @Volatile private var autoSyncStarted = false

    fun syncIfAutoEnabled() {
        ensureProfileObserver()
        appScope.launch {
            val state = store.state.first { it.loaded }
            if (!state.autoSync || !state.configured) return@launch
            syncNow()
        }
    }

    fun syncIfAutoEnabledOnce() {
        if (autoSyncStarted) return
        autoSyncStarted = true
        syncIfAutoEnabled()
    }

    fun syncAsync() {
        ensureProfileObserver()
        appScope.launch { syncNow() }
    }

    suspend fun startPairing(portalBaseUrl: String): PortalPairSession =
        PrivatePortalPairing.startSession(okHttpClient, portalBaseUrl)

    suspend fun pollPairingUntilApproved(
        portalBaseUrl: String,
        session: PortalPairSession,
        onResult: (PortalPairResult) -> Unit,
    ) {
        PrivatePortalPairing.pollUntilApproved(okHttpClient, portalBaseUrl, session) { res ->
            if (res is PortalPairResult.Approved) {
                store.saveConfig(res.manifestUrl, res.deviceToken, autoSync = true)
                syncAsync()
            }
            onResult(res)
        }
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
                return PrivatePortalSyncResult.Error("No portal URL configured").also { _result.value = it }
            }
            if (!PrivatePortalManifestParser.isValidManifestUrl(st.manifestUrl)) {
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

            val body = fetchManifest(st.manifestUrl, st.accessToken)
            val manifest = PrivatePortalManifestParser.parse(body)

            // Fresh-install auto-restore: if no named profile exists yet, recreate saved profiles from portal.
            var profiles = profileDao.getAllOnce().filter { it.id > 0L && it.name.isNotBlank() }
            if (profiles.isEmpty() && manifest.profiles.isNotEmpty()) {
                var firstId = -1L
                for (rp in manifest.profiles) {
                    val inserted = profileDao.insert(
                        ProfileEntity(
                            name = rp.name,
                            avatarColor = 0,
                            avatarId = rp.avatarId.coerceAtLeast(0),
                            isKids = rp.isKids,
                        ),
                    )
                    if (firstId < 0L && inserted > 0L) firstId = inserted
                }
                if (firstId > 0L) settings.setActiveProfile(firstId)
                profiles = profileDao.getAllOnce().filter { it.id > 0L && it.name.isNotBlank() }
            }
            if (profiles.isNotEmpty()) {
                runCatching { pushProfiles(st.manifestUrl, st.accessToken, profiles) }
                    .onFailure { Log.w(TAG, "Profile push skipped: ${it.message}") }
            }
            val activeProfileId = settings.activeProfileId.first().takeIf { it >= 0L }

            val managedMap = st.portalSourceMap.toMutableMap()
            val hashMap = st.portalHashMap.toMutableMap()
            val syncedIds = st.syncedIds.toMutableSet()
            val allSourcesById = sourceDao.getAllOnce().associateBy { it.id }.toMutableMap()

            // One-time backfill for playlists imported before portalSourceMap existed.
            for (item in manifest.playlists) {
                if (item.id in syncedIds && item.id !in managedMap) {
                    val match = allSourcesById.values.firstOrNull { src ->
                        src.name.equals(item.name, ignoreCase = true) && src.type == sourceTypeOf(item)
                    }
                    if (match != null) {
                        val sig = item.contentSignature()
                        managedMap[item.id] = match.id
                        hashMap[item.id] = sig
                        store.putPortalMapping(item.id, match.id, sig)
                    }
                }
            }

            // 1) Delete sync — ONLY for playlists previously imported from the portal.
            val remoteIds = manifest.playlists.mapTo(HashSet()) { it.id }
            val removedIds = PrivatePortalManifestParser.deletedPortalIds(managedMap, remoteIds)
            var deleted = 0
            for (rid in removedIds) {
                val srcId = managedMap.remove(rid)
                hashMap.remove(rid)
                syncedIds.remove(rid)
                val src = srcId?.let { allSourcesById.remove(it) }
                if (src != null) {
                    runCatching { sourceRepository.deleteSource(src) }
                        .onSuccess { deleted++ }
                        .onFailure { Log.w(TAG, "Failed deleting removed portal source id=${src.id}: ${it.message}") }
                }
                store.removePortalMapping(rid)
            }

            // 2) Add & Edit sync.
            var added = 0
            var skipped = 0
            for (item in manifest.playlists) {
                val sig = item.contentSignature()
                val existingSourceId = managedMap[item.id]
                val existingSource = existingSourceId?.let { allSourcesById[it] }
                val knownSig = hashMap[item.id]

                // Already synced and unchanged (and local source still exists).
                if (item.id in syncedIds && existingSourceId == null && item.id !in managedMap) {
                    skipped++
                    continue
                }
                if (existingSource != null && knownSig == sig) {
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

                // If edited on the portal, replace the old portal-managed source cleanly.
                if (existingSource != null && knownSig != sig) {
                    runCatching { sourceRepository.deleteSource(existingSource) }
                        .onFailure { Log.w(TAG, "Failed replacing edited portal source id=${existingSource.id}: ${it.message}") }
                    allSourcesById.remove(existingSource.id)
                }

                val beforeIds = sourceDao.getAllOnce().mapTo(HashSet()) { it.id }
                val ok = importOne(item, targetProfileId)
                if (ok) {
                    val afterSources = sourceDao.getAllOnce()
                    val newSrc = afterSources.firstOrNull { it.id !in beforeIds }
                        ?: afterSources.firstOrNull { it.name.equals(item.name, ignoreCase = true) && it.type == sourceTypeOf(item) }
                    if (newSrc != null) {
                        allSourcesById[newSrc.id] = newSrc
                        managedMap[item.id] = newSrc.id
                        hashMap[item.id] = sig
                        store.putPortalMapping(item.id, newSrc.id, sig)
                    } else {
                        store.markSynced(item.id)
                    }
                    syncedIds.add(item.id)
                    added++
                }
            }

            if (deleted > 0) Log.i(TAG, "Removed $deleted playlist(s) deleted on private portal")
            val res = PrivatePortalSyncResult.Success(added = added, skipped = skipped)
            store.recordStatus("ok:$added:$skipped")
            _result.value = res
            res
        } catch (t: Throwable) {
            val msg = t.message?.take(120) ?: t.javaClass.simpleName
            Log.w(TAG, "Private portal sync failed: $msg")
            store.recordStatus("err:$msg")
            PrivatePortalSyncResult.Error(msg).also { _result.value = it }
        } finally {
            mutex.unlock()
        }
    }

    private fun sourceTypeOf(item: PrivatePortalPlaylist): SourceType = when (item) {
        is PrivatePortalPlaylist.Xtream -> SourceType.XTREAM
        is PrivatePortalPlaylist.M3u -> SourceType.M3U
        is PrivatePortalPlaylist.Stalker -> SourceType.STALKER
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
            if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
            resp.body?.string() ?: throw IllegalStateException("Empty response")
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
        }.onFailure { err ->
            Log.w(TAG, "Import failed for private portal item id=${item.id}: ${err.message}")
            return false
        }
        return true
    }

    companion object {
        private const val TAG = "PrivatePortalSync"
    }
}
