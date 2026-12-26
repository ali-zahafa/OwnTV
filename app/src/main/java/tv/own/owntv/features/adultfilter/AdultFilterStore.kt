package tv.own.owntv.features.adultfilter

import android.content.Context
import android.os.SystemClock
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import tv.own.owntv.core.categorylock.PinAttempt
import tv.own.owntv.core.categorylock.PinAttemptLimiter
import tv.own.owntv.core.database.dao.CategoryDao
import tv.own.owntv.core.database.entity.ChannelEntity
import tv.own.owntv.core.database.entity.MovieEntity
import tv.own.owntv.core.database.entity.SeriesEntity
import tv.own.owntv.core.util.Pin

private val Context.adultFilterDataStore by preferencesDataStore(name = "adult_filter")

data class AdultFilterState(
    val loaded: Boolean = false,
    val enabled: Boolean = false,
    val hasPin: Boolean = false,
    val filterTitles: Boolean = true,
    val customKeywords: Set<String> = emptySet(),
) {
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
 * Protected by a salted SHA-256 hashed 6-digit PIN created by the user inside the app the first
 * time they enable the filter. Uses its own [PinAttemptLimiter] so repeated guesses lock out
 * independently from Profile, Category, or Settings locks.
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
            val enabled = (prefs[KEY_ENABLED] ?: false) && storedHash != null
            AdultFilterState(
                loaded = true,
                enabled = enabled,
                hasPin = storedHash != null,
                filterTitles = prefs[KEY_FILTER_TITLES] ?: true,
                customKeywords = prefs[KEY_CUSTOM_KEYWORDS].orEmpty(),
            )
        }
        .stateIn(appScope, SharingStarted.Eagerly, AdultFilterState())

    val policy: StateFlow<AdultFilterPolicy> = state
        .map { it.policy }
        .stateIn(appScope, SharingStarted.Eagerly, AdultFilterPolicy.DISABLED)

    val currentPolicy: AdultFilterPolicy
        get() = state.value.policy

    val pinWaitSeconds: Int
        get() = limiter.waitSeconds()

    /** Verifies a 6-digit PIN against the stored salted hash with rate limiting. */
    fun verifyPin(pin: String): PinAttempt {
        val stored = _pinHash.value ?: return PinAttempt.Wrong
        return limiter.attempt { Pin.verify(pin, stored) }
    }

    /** First-time setup: hashes a 6-digit PIN and immediately enables the global filter. */
    fun enableWithNewPin(pin: String) {
        require(isValidSixDigitPin(pin)) { "PIN must be exactly 6 digits" }
        val hashed = Pin.hash(pin)
        _pinHash.value = hashed
        launchEdit { prefs ->
            prefs[KEY_PIN_HASH] = hashed
            prefs[KEY_ENABLED] = true
        }
    }

    /** Re-enables the filter using the already configured 6-digit PIN. */
    fun enableExisting() {
        if (_pinHash.value == null) return
        launchEdit { prefs -> prefs[KEY_ENABLED] = true }
    }

    /** Disables the filter (caller must verify the 6-digit PIN first). Keeps PIN & keywords saved. */
    fun disable() {
        launchEdit { prefs -> prefs[KEY_ENABLED] = false }
    }

    /** Replaces the stored 6-digit PIN hash (caller must verify the current PIN first). */
    fun changePin(newPin: String) {
        require(isValidSixDigitPin(newPin)) { "PIN must be exactly 6 digits" }
        val hashed = Pin.hash(newPin)
        _pinHash.value = hashed
        launchEdit { prefs -> prefs[KEY_PIN_HASH] = hashed }
    }

    /** Removes the PIN and disables the filter (caller must verify the current PIN first). */
    fun removePin() {
        _pinHash.value = null
        launchEdit { prefs ->
            prefs.remove(KEY_PIN_HASH)
            prefs[KEY_ENABLED] = false
        }
    }

    fun setFilterTitles(on: Boolean) {
        launchEdit { prefs -> prefs[KEY_FILTER_TITLES] = on }
    }

    fun addKeyword(keyword: String) {
        val trimmed = keyword.trim()
        if (trimmed.length < 2) return
        launchEdit { prefs ->
            val current = prefs[KEY_CUSTOM_KEYWORDS].orEmpty()
            prefs[KEY_CUSTOM_KEYWORDS] = current + trimmed
        }
    }

    fun removeKeyword(keyword: String) {
        launchEdit { prefs ->
            val current = prefs[KEY_CUSTOM_KEYWORDS].orEmpty()
            prefs[KEY_CUSTOM_KEYWORDS] = current - keyword
        }
    }

    suspend fun isCategoryAllowed(categoryId: Long?, categoryDao: CategoryDao): Boolean {
        val p = currentPolicy
        if (!p.enabled) return true
        val catName = categoryId?.let { categoryDao.getById(it)?.name }
        return !p.isAdultCategory(catName)
    }

    suspend fun isChannelAllowed(channel: ChannelEntity, categoryDao: CategoryDao): Boolean {
        val p = currentPolicy
        if (!p.enabled) return true
        val catName = channel.categoryId?.let { categoryDao.getById(it)?.name }
        return !p.isAdultChannel(channel.name, catName, channel.streamUrl)
    }

    suspend fun isMovieAllowed(movie: MovieEntity, categoryDao: CategoryDao): Boolean {
        val p = currentPolicy
        if (!p.enabled) return true
        val catName = movie.categoryId?.let { categoryDao.getById(it)?.name }
        return !p.isAdultVod(movie.name, catName, movie.plot)
    }

    suspend fun isSeriesAllowed(series: SeriesEntity, categoryDao: CategoryDao): Boolean {
        val p = currentPolicy
        if (!p.enabled) return true
        val catName = series.categoryId?.let { categoryDao.getById(it)?.name }
        return !p.isAdultVod(series.name, catName, series.plot)
    }

    private val editScope = appScope

    private fun launchEdit(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        editScope.launch {
            context.adultFilterDataStore.edit(block)
        }
    }

    companion object {
        const val PIN_LENGTH = 6

        private val KEY_ENABLED = booleanPreferencesKey("enabled")
        private val KEY_PIN_HASH = stringPreferencesKey("pin_hash")
        private val KEY_FILTER_TITLES = booleanPreferencesKey("filter_titles")
        private val KEY_CUSTOM_KEYWORDS = stringSetPreferencesKey("custom_keywords")

        fun isValidSixDigitPin(pin: String): Boolean =
            pin.length == PIN_LENGTH && pin.all(Char::isDigit)
    }
}

/**
 * Process-wide reactive access to the active [AdultFilterPolicy], installed by Koin at app start.
 * Defaults to [AdultFilterPolicy.DISABLED] in pure JVM unit tests or before Koin starts.
 */
object AdultFilterHolder {
    private val fallback = MutableStateFlow(AdultFilterPolicy.DISABLED)

    @Volatile
    private var installedStore: AdultFilterStore? = null

    val policy: StateFlow<AdultFilterPolicy>
        get() = installedStore?.policy ?: fallback

    val current: AdultFilterPolicy
        get() = policy.value

    fun install(store: AdultFilterStore) {
        installedStore = store
    }

    suspend fun isCategoryAllowed(categoryId: Long?, categoryDao: CategoryDao): Boolean {
        val store = installedStore ?: return !fallback.value.enabled
        return store.isCategoryAllowed(categoryId, categoryDao)
    }

    suspend fun isChannelAllowed(channel: ChannelEntity, categoryDao: CategoryDao): Boolean {
        val store = installedStore ?: return !fallback.value.isAdultChannel(channel.name, streamUrl = channel.streamUrl)
        return store.isChannelAllowed(channel, categoryDao)
    }

    suspend fun isMovieAllowed(movie: MovieEntity, categoryDao: CategoryDao): Boolean {
        val store = installedStore ?: return !fallback.value.isAdultVod(movie.name, plot = movie.plot)
        return store.isMovieAllowed(movie, categoryDao)
    }

    suspend fun isSeriesAllowed(series: SeriesEntity, categoryDao: CategoryDao): Boolean {
        val store = installedStore ?: return !fallback.value.isAdultVod(series.name, plot = series.plot)
        return store.isSeriesAllowed(series, categoryDao)
    }
}
