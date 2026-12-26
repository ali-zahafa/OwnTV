package tv.own.owntv.features.adultfilter

import android.content.Context
import android.os.SystemClock
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import tv.own.owntv.core.categorylock.PinAttempt
import tv.own.owntv.core.categorylock.PinAttemptLimiter
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.dao.ChannelDao
import tv.own.owntv.core.database.dao.MovieDao
import tv.own.owntv.core.database.dao.SeriesDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.util.Pin

private val Context.adultFilterDataStore by preferencesDataStore(name = "adult_filter")

data class HiddenAdultStats(
    val categories: Int = 0,
    val channels: Int = 0,
)

data class PurgeAdultResult(
    val deletedChannels: Int = 0,
    val deletedMovies: Int = 0,
    val deletedSeries: Int = 0,
) {
    val totalDeleted: Int get() = deletedChannels + deletedMovies + deletedSeries
}

data class AdultFilterState(
    val loaded: Boolean = false,
    val enabled: Boolean = true,
    val hasPin: Boolean = false,
    val filterTitles: Boolean = true,
    val customKeywords: Set<String> = emptySet(),
    val purgedOnce: Boolean = false,
) {
    val blockedNamesCsv: String
        get() = customKeywords.sorted().joinToString(", ")

    val policy: AdultFilterPolicy
        get() = if (!enabled) {
            AdultFilterPolicy.DISABLED
        } else {
            AdultFilterPolicy(
                enabled = true,
                filterTitles = filterTitles,
                customKeywords = customKeywords,
            )
        }
}

/**
 * App-wide (profile-independent) persistence and reactive state for the Adult Content Filter.
 *
 * - **ON by default** on every profile and every playlist (even before a 6-digit PIN is created).
 * - Optional salted SHA-256 hashed 6-digit PIN lock (created inside the app) prevents disabling
 *   or changing the filter without the PIN once configured.
 * - Includes one-shot purge of already-imported adult rows on first run after upgrade.
 * - Computes hidden stats ("N categories and M channels hidden") for the active playlist(s).
 */
class AdultFilterStore(
    private val context: Context,
    appScope: CoroutineScope,
) {
    private val limiter = PinAttemptLimiter(SystemClock::elapsedRealtime)

    private val _pinHash = MutableStateFlow<String?>(null)

    val state: StateFlow<AdultFilterState> = context.adultFilterDataStore.data
        .map { prefs ->
            val storedHash = prefs[KEY_PIN_HASH]?.takeIf { it.isNotBlank() }
            _pinHash.value = storedHash
            // Default ON even before a PIN is configured; turning OFF requires an explicit opt-out.
            val enabled = prefs[KEY_ENABLED] ?: true
            AdultFilterState(
                loaded = true,
                enabled = enabled,
                hasPin = storedHash != null,
                filterTitles = prefs[KEY_FILTER_TITLES] ?: true,
                customKeywords = prefs[KEY_CUSTOM_KEYWORDS].orEmpty(),
                purgedOnce = prefs[KEY_PURGED_ONCE_V1] ?: false,
            )
        }
        .stateIn(appScope, SharingStarted.Eagerly, AdultFilterState())

    val policy: StateFlow<AdultFilterPolicy> = state
        .map { it.policy }
        .stateIn(appScope, SharingStarted.Eagerly, AdultFilterPolicy.DEFAULT_ON)

    val currentPolicy: AdultFilterPolicy
        get() = state.value.policy

    val pinWaitSeconds: Int
        get() = limiter.waitSeconds()

    /** Verifies a 6-digit PIN against the stored salted hash with rate limiting. */
    fun verifyPin(pin: String): PinAttempt {
        val stored = _pinHash.value ?: return PinAttempt.Wrong
        return limiter.attempt { Pin.verify(pin, stored) }
    }

    /** First-time setup: hashes a 6-digit PIN and keeps the global filter ON. */
    fun enableWithNewPin(pin: String) {
        require(isValidSixDigitPin(pin)) { "PIN must be exactly 6 digits" }
        val hashed = Pin.hash(pin)
        _pinHash.value = hashed
        AdultFilterCache.clearAll()
        launchEdit { prefs ->
            prefs[KEY_PIN_HASH] = hashed
            prefs[KEY_ENABLED] = true
        }
    }

    /** Turns the filter ON globally. */
    fun enableExisting() {
        AdultFilterCache.clearAll()
        launchEdit { prefs -> prefs[KEY_ENABLED] = true }
    }

    /** Disables the filter (caller must verify the 6-digit PIN first when a PIN exists). */
    fun disable() {
        AdultFilterCache.clearAll()
        launchEdit { prefs -> prefs[KEY_ENABLED] = false }
    }

    /** Replaces the stored 6-digit PIN hash (caller must verify the current PIN first). */
    fun changePin(newPin: String) {
        require(isValidSixDigitPin(newPin)) { "PIN must be exactly 6 digits" }
        val hashed = Pin.hash(newPin)
        _pinHash.value = hashed
        launchEdit { prefs -> prefs[KEY_PIN_HASH] = hashed }
    }

    /** Removes the PIN without silently turning protection off unless the user toggles it. */
    fun removePin() {
        _pinHash.value = null
        launchEdit { prefs ->
            prefs.remove(KEY_PIN_HASH)
        }
    }

    fun setFilterTitles(on: Boolean) {
        AdultFilterCache.clearAll()
        launchEdit { prefs -> prefs[KEY_FILTER_TITLES] = on }
    }

    fun addKeyword(keyword: String) {
        val parsed = AdultFilterPolicy.parseBlockedNamesCsv(keyword)
        if (parsed.isEmpty()) return
        AdultFilterCache.clearAll()
        launchEdit { prefs ->
            val current = prefs[KEY_CUSTOM_KEYWORDS].orEmpty()
            prefs[KEY_CUSTOM_KEYWORDS] = current + parsed
        }
    }

    fun setBlockedNamesCsv(csv: String) {
        val parsed = AdultFilterPolicy.parseBlockedNamesCsv(csv)
        AdultFilterCache.clearAll()
        launchEdit { prefs ->
            prefs[KEY_CUSTOM_KEYWORDS] = parsed
        }
    }

    fun removeKeyword(keyword: String) {
        AdultFilterCache.clearAll()
        launchEdit { prefs ->
            val current = prefs[KEY_CUSTOM_KEYWORDS].orEmpty()
            prefs[KEY_CUSTOM_KEYWORDS] = current - keyword
        }
    }

    /**
     * One-shot purge executed once on first run after upgrading to this version:
     * deletes already-imported channels, movies, and series that match the active adult filter.
     */
    suspend fun purgeOnceIfNeeded(
        categoryDao: CategoryDao,
        channelDao: ChannelDao,
        movieDao: MovieDao,
        seriesDao: SeriesDao,
    ): PurgeAdultResult? {
        if (state.value.purgedOnce) return null
        val p = currentPolicy
        if (!p.enabled) return null
        val result = purgeAdultRows(p, categoryDao, channelDao, movieDao, seriesDao)
        context.adultFilterDataStore.edit { prefs ->
            prefs[KEY_PURGED_ONCE_V1] = true
        }
        AdultFilterCache.clearAll()
        return result
    }

    suspend fun isCategoryAllowed(categoryId: Long?, categoryDao: CategoryDao): Boolean {
        val p = currentPolicy
        if (!p.enabled) return true
        val cat = categoryId?.let { categoryDao.getById(it) }
        return !p.isAdultCategory(cat?.name, cat?.sourceId)
    }

    suspend fun isChannelAllowed(channel: ChannelEntity, categoryDao: CategoryDao): Boolean {
        val p = currentPolicy
        if (!p.enabled) return true
        val catName = channel.categoryId?.let { categoryDao.getById(it)?.name }
        return !p.isAdultChannel(channel.name, catName, channel.streamUrl, channel.isAdult, channel.sourceId)
    }

    suspend fun isMovieAllowed(movie: MovieEntity, categoryDao: CategoryDao): Boolean {
        val p = currentPolicy
        if (!p.enabled) return true
        val catName = movie.categoryId?.let { categoryDao.getById(it)?.name }
        return !p.isAdultVod(movie.name, catName, movie.plot, movie.isAdult, movie.sourceId)
    }

    suspend fun isSeriesAllowed(series: SeriesEntity, categoryDao: CategoryDao): Boolean {
        val p = currentPolicy
        if (!p.enabled) return true
        val catName = series.categoryId?.let { categoryDao.getById(it)?.name }
        return !p.isAdultVod(series.name, catName, series.plot, series.isAdult, series.sourceId)
    }

    private val editScope = appScope

    private fun launchEdit(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        editScope.launch {
            context.adultFilterDataStore.edit(block)
        }
    }

    companion object {
        const val PIN_LENGTH = 6
        private const val PURGE_BATCH_SIZE = 500

        private val KEY_ENABLED = booleanPreferencesKey("enabled")
        private val KEY_PIN_HASH = stringPreferencesKey("pin_hash")
        private val KEY_FILTER_TITLES = booleanPreferencesKey("filter_titles")
        private val KEY_CUSTOM_KEYWORDS = stringSetPreferencesKey("custom_keywords")
        private val KEY_PURGED_ONCE_V1 = booleanPreferencesKey("purged_once_v1")

        fun isValidSixDigitPin(pin: String): Boolean =
            pin.length == PIN_LENGTH && pin.all(Char::isDigit)

        /** Deletes every channel, movie, and series row matched by [policy] in bounded batches. */
        suspend fun purgeAdultRows(
            policy: AdultFilterPolicy,
            categoryDao: CategoryDao,
            channelDao: ChannelDao,
            movieDao: MovieDao,
            seriesDao: SeriesDao,
        ): PurgeAdultResult = withContext(Dispatchers.IO) {
            if (!policy.enabled) return@withContext PurgeAdultResult()
            val catNames = categoryDao.getAllOnce().associate { it.id to it.name }

            val delChannels = purgeTable(
                fetch = { afterId -> channelDao.scanAdultFilterRows(afterId, PURGE_BATCH_SIZE) },
                delete = { ids -> channelDao.deleteByIds(ids) },
                shouldDelete = { row ->
                    policy.isAdultChannel(
                        name = row.name,
                        categoryName = row.categoryId?.let { catNames[it] },
                        isProviderAdult = row.isAdult,
                        sourceId = row.sourceId,
                    )
                },
            )
            val delMovies = purgeTable(
                fetch = { afterId -> movieDao.scanAdultFilterRows(afterId, PURGE_BATCH_SIZE) },
                delete = { ids -> movieDao.deleteByIds(ids) },
                shouldDelete = { row ->
                    policy.isAdultVod(
                        name = row.name,
                        categoryName = row.categoryId?.let { catNames[it] },
                        isProviderAdult = row.isAdult,
                        sourceId = row.sourceId,
                    )
                },
            )
            val delSeries = purgeTable(
                fetch = { afterId -> seriesDao.scanAdultFilterRows(afterId, PURGE_BATCH_SIZE) },
                delete = { ids -> seriesDao.deleteByIds(ids) },
                shouldDelete = { row ->
                    policy.isAdultVod(
                        name = row.name,
                        categoryName = row.categoryId?.let { catNames[it] },
                        isProviderAdult = row.isAdult,
                        sourceId = row.sourceId,
                    )
                },
            )
            PurgeAdultResult(delChannels, delMovies, delSeries)
        }

        private suspend fun purgeTable(
            fetch: suspend (afterId: Long) -> List<tv.own.owntv.core.database.entity.AdultFilterRow>,
            delete: suspend (List<Long>) -> Int,
            shouldDelete: (tv.own.owntv.core.database.entity.AdultFilterRow) -> Boolean,
        ): Int {
            var afterId = 0L
            var deleted = 0
            while (true) {
                val batch = fetch(afterId)
                if (batch.isEmpty()) break
                afterId = batch.last().id
                val doomed = batch.asSequence().filter(shouldDelete).map { it.id }.toList()
                if (doomed.isNotEmpty()) {
                    doomed.chunked(PURGE_BATCH_SIZE).forEach { chunk ->
                        deleted += delete(chunk)
                    }
                }
            }
            return deleted
        }

        /** Counts hidden adult categories and live channels for the given [sourceIds]. */
        suspend fun countHiddenForSources(
            policy: AdultFilterPolicy,
            sourceIds: List<Long>,
            categoryDao: CategoryDao,
            channelDao: ChannelDao,
        ): HiddenAdultStats = withContext(Dispatchers.IO) {
            if (!policy.enabled || sourceIds.isEmpty()) return@withContext HiddenAdultStats()
            val categories = categoryDao.getBySourcesOnce(sourceIds)
            val catNames = categories.associate { it.id to it.name }
            val hiddenCats = categories.count { policy.isAdultCategory(it.name, it.sourceId) }
            var hiddenChannels = 0
            var afterId = 0L
            while (true) {
                val batch = channelDao.scanAdultFilterRowsForSources(sourceIds, afterId, PURGE_BATCH_SIZE)
                if (batch.isEmpty()) break
                afterId = batch.last().id
                hiddenChannels += batch.count { row ->
                    policy.isAdultChannel(
                        name = row.name,
                        categoryName = row.categoryId?.let { catNames[it] },
                        isProviderAdult = row.isAdult,
                        sourceId = row.sourceId,
                    )
                }
            }
            HiddenAdultStats(categories = hiddenCats, channels = hiddenChannels)
        }
    }
}

/**
 * Process-wide reactive access to the active [AdultFilterPolicy], installed by Koin at app start.
 * Defaults to [AdultFilterPolicy.DEFAULT_ON] so protection fails closed before preferences finish loading.
 */
object AdultFilterHolder {
    private val fallback = MutableStateFlow(AdultFilterPolicy.DEFAULT_ON)

    @Volatile
    private var installedStore: AdultFilterStore? = null

    val policy: StateFlow<AdultFilterPolicy>
        get() = installedStore?.policy ?: fallback

    val current: AdultFilterPolicy
        get() = policy.value

    fun install(store: AdultFilterStore) {
        installedStore = store
    }

    /** Override policy for JVM unit tests (pass null to clear). */
    fun setTestPolicy(policy: AdultFilterPolicy?) {
        fallback.value = policy ?: AdultFilterPolicy.DEFAULT_ON
        if (policy != null) installedStore = null
    }

    suspend fun isCategoryAllowed(categoryId: Long?, categoryDao: CategoryDao): Boolean {
        val store = installedStore ?: return fallback.value.let { !it.enabled || categoryId == null || !it.isAdultCategory(categoryDao.getById(categoryId)?.name) }
        return store.isCategoryAllowed(categoryId, categoryDao)
    }

    suspend fun isChannelAllowed(channel: ChannelEntity, categoryDao: CategoryDao): Boolean {
        val store = installedStore
        if (store != null) return store.isChannelAllowed(channel, categoryDao)
        val p = fallback.value
        val catName = channel.categoryId?.let { categoryDao.getById(it)?.name }
        return !p.isAdultChannel(channel.name, catName, channel.streamUrl, channel.isAdult, channel.sourceId)
    }

    suspend fun isMovieAllowed(movie: MovieEntity, categoryDao: CategoryDao): Boolean {
        val store = installedStore
        if (store != null) return store.isMovieAllowed(movie, categoryDao)
        val p = fallback.value
        val catName = movie.categoryId?.let { categoryDao.getById(it)?.name }
        return !p.isAdultVod(movie.name, catName, movie.plot, movie.isAdult, movie.sourceId)
    }

    suspend fun isSeriesAllowed(series: SeriesEntity, categoryDao: CategoryDao): Boolean {
        val store = installedStore
        if (store != null) return store.isSeriesAllowed(series, categoryDao)
        val p = fallback.value
        val catName = series.categoryId?.let { categoryDao.getById(it)?.name }
        return !p.isAdultVod(series.name, catName, series.plot, series.isAdult, series.sourceId)
    }
}
