package tv.own.owntv.features.adultfilter

import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import tv.own.owntv.core.content.AdultCategoryClassifier
import tv.own.owntv.core.database.entity.CategoryEntity

/**
 * Pure, global adult-content filter policy applied across every playlist and profile whenever
 * enabled (ON by default).
 *
 * Combines:
 * 1. Persisted provider adult flag (`isAdult` from Xtream `is_adult`, Stalker `censored`/`is_adult`,
 *    and M3U `#EXTINF` attributes/group markers) — strongest signal, never overridden by title heuristics.
 * 2. Upstream [AdultCategoryClassifier] checks on provider category names.
 * 3. Whole-word & anchored multilingual/Arabic markers (`18+`, `+18`, `XXX`, `X X X`, `Rated R`,
 *    `Adult`, `Adultos`, `Adulte`, `Für Erwachsene`, `Para Adultos`, `Yetiskin`, `SEX`, `للكبار`,
 *    `بالغين`, `إباحي`, `قنوات اباحية`, `成人`, `成年人`, etc.).
 * 4. Known adult TV channel/network brands so items inside mixed/general categories are still caught.
 * 5. Exact allowlist of innocent names/phrases that must never be hidden.
 * 6. User-editable blocked names / keywords (comma-separated free text or individual items).
 *
 * Caches classification results per playlist (`sourceId`) and invalidates on policy change or sync.
 */
data class AdultFilterPolicy(
    val enabled: Boolean = true,
    val filterTitles: Boolean = true,
    val customKeywords: Set<String> = emptySet(),
) {
    private val normalizedKeywords: List<String> = customKeywords
        .map { normalize(it) }
        .filter { it.isNotEmpty() }
        .distinct()

    private val customKeywordRegexes: List<Regex> = normalizedKeywords.map { kw ->
        // Whole-word anchored match when keyword is alphanumeric/Latin; substring fallback for CJK/Arabic phrases.
        if (kw.any { it.code in 0x4E00..0x9FFF || it.code in 0xAC00..0xD7AF || it.code in 0x0600..0x06FF }) {
            Regex(Regex.escape(kw))
        } else {
            Regex("(?:^|\\s)${Regex.escape(kw)}(?:$|\\s)")
        }
    }

    /** Policy fingerprint used to invalidate per-playlist cached classifications. */
    val cacheKey: Int = java.util.Objects.hash(enabled, filterTitles, normalizedKeywords)

    /** True if [categoryName] should be hidden globally by this policy. */
    fun isAdultCategory(categoryName: String?, sourceId: Long? = null): Boolean {
        if (!enabled || categoryName.isNullOrBlank()) return false
        if (sourceId != null) {
            return AdultFilterCache.getOrPut(sourceId, cacheKey, "cat:$categoryName") {
                evaluateCategory(categoryName)
            }
        }
        return evaluateCategory(categoryName)
    }

    private fun evaluateCategory(categoryName: String): Boolean {
        val cleaned = stripSafePhrases(normalize(categoryName))
        if (cleaned.isEmpty()) return false
        if (matchesCustomKeyword(cleaned)) return true
        // Check upstream classifier on the safe-phrase-stripped text so allowlist items are preserved.
        if (AdultCategoryClassifier.isAdult(categoryName)) return true
        return SHARED_ADULT_PATTERNS.any { it.containsMatchIn(cleaned) } ||
            KNOWN_ADULT_NETWORKS.any { it.containsMatchIn(cleaned) }
    }

    /** True if a live channel should be hidden globally by this policy. */
    fun isAdultChannel(
        name: String?,
        categoryName: String? = null,
        streamUrl: String? = null,
        isProviderAdult: Boolean = false,
        sourceId: Long? = null,
    ): Boolean {
        if (!enabled) return false
        if (isProviderAdult) return true
        if (sourceId != null) {
            return AdultFilterCache.getOrPut(sourceId, cacheKey, "ch:${name.orEmpty()}|${categoryName.orEmpty()}|${streamUrl.orEmpty()}") {
                evaluateChannel(name, categoryName, streamUrl)
            }
        }
        return evaluateChannel(name, categoryName, streamUrl)
    }

    private fun evaluateChannel(
        name: String?,
        categoryName: String?,
        streamUrl: String?,
    ): Boolean {
        if (isAdultCategory(categoryName)) return true
        if (!name.isNullOrBlank()) {
            val cleanedName = stripSafePhrases(normalize(name))
            if (matchesCustomKeyword(cleanedName)) return true
            if (filterTitles && cleanedName.isNotEmpty()) {
                if (SHARED_ADULT_PATTERNS.any { it.containsMatchIn(cleanedName) }) return true
                if (CHANNEL_EXTRA_PATTERNS.any { it.containsMatchIn(cleanedName) }) return true
                if (KNOWN_ADULT_NETWORKS.any { it.containsMatchIn(cleanedName) }) return true
            }
        }
        if (filterTitles && !streamUrl.isNullOrBlank()) {
            val urlNorm = streamUrl.lowercase(Locale.ROOT)
            if (URL_ADULT_PATTERNS.any { it.containsMatchIn(urlNorm) }) return true
            if (customKeywordRegexes.isNotEmpty()) {
                val urlCompact = normalize(streamUrl)
                if (matchesCustomKeyword(urlCompact)) return true
            }
        }
        return false
    }

    /**
     * True if a movie or series should be hidden globally by this policy.
     * Uses provider adult flag + category matching + custom blocked names + whole-word anchored
     * adult title patterns with exact allowlist protection.
     */
    fun isAdultVod(
        name: String?,
        categoryName: String? = null,
        plot: String? = null,
        isProviderAdult: Boolean = false,
        sourceId: Long? = null,
    ): Boolean {
        if (!enabled) return false
        if (isProviderAdult) return true
        if (sourceId != null) {
            return AdultFilterCache.getOrPut(sourceId, cacheKey, "vod:${name.orEmpty()}|${categoryName.orEmpty()}|${plot?.hashCode() ?: 0}") {
                evaluateVod(name, categoryName, plot)
            }
        }
        return evaluateVod(name, categoryName, plot)
    }

    private fun evaluateVod(
        name: String?,
        categoryName: String?,
        plot: String?,
    ): Boolean {
        if (isAdultCategory(categoryName)) return true
        if (!name.isNullOrBlank()) {
            val cleanedName = stripSafePhrases(normalize(name))
            if (matchesCustomKeyword(cleanedName)) return true
            if (filterTitles && cleanedName.isNotEmpty()) {
                if (SHARED_ADULT_PATTERNS.any { it.containsMatchIn(cleanedName) }) return true
                if (KNOWN_ADULT_NETWORKS.any { it.containsMatchIn(cleanedName) }) return true
            }
        }
        if (customKeywordRegexes.isNotEmpty() && !plot.isNullOrBlank()) {
            val cleanedPlot = normalize(plot)
            if (matchesCustomKeyword(cleanedPlot)) return true
        }
        return false
    }

    /** Returns [baseHidden] unioned with any provider category id blocked by this policy. */
    fun addHiddenCategoryIds(
        categories: List<CategoryEntity>,
        baseHidden: Set<Long>,
    ): Set<Long> {
        if (!enabled) return baseHidden
        val extra = categories.asSequence()
            .filter { it.id !in baseHidden && isAdultCategory(it.name, it.sourceId) }
            .map { it.id }
            .toList()
        if (extra.isEmpty()) return baseHidden
        return LinkedHashSet(baseHidden).apply { addAll(extra) }
    }

    /** True if [category] itself is blocked by this policy. */
    fun blocksCategory(category: CategoryEntity): Boolean =
        enabled && isAdultCategory(category.name, category.sourceId)

    private fun matchesCustomKeyword(normalizedText: String): Boolean {
        if (customKeywordRegexes.isEmpty() || normalizedText.isEmpty()) return false
        return customKeywordRegexes.any { rx -> rx.containsMatchIn(normalizedText) }
    }

    companion object {
        val DISABLED = AdultFilterPolicy(enabled = false)
        val DEFAULT_ON = AdultFilterPolicy(enabled = true)

        /** Exact allowlist of innocent names/phrases that must NEVER be hidden. */
        val ALLOWLIST: List<String> = listOf(
            "Adult Swim",
            "Sex and the City",
            "Sex Education",
            "Adulting",
            "Essex",
            "Sussex",
            "Middlesex",
            "Wessex",
            "Cinema 21",
            "21 Jump Street",
            "Adult Contemporary Music",
            "Fox 18",
            "Plus 18 Club",
        )

        private val SAFE_EXCEPTIONS = listOf(
            Regex("\\badult\\s+swim\\b"),
            Regex("\\badult\\s+contemporary\\s+music\\b"),
            Regex("\\bsex\\s+and\\s+the\\s+city\\b"),
            Regex("\\bsex\\s+education\\b"),
            Regex("\\bthe\\s+sex\\s+lives\\b"),
            Regex("\\bsex\\s+crimes\\b"),
            Regex("\\bsex\\s+pistols\\b"),
            Regex("\\bcinema\\s+21\\b"),
            Regex("\\b21\\s+jump\\s+street\\b"),
            Regex("\\bfox\\s+18\\b"),
            Regex("\\bplus\\s+18\\s+club\\b"),
            Regex("\\b(?:adulting|essex|sussex|middlesex|wessex|sextant|sextet|sexton)\\b"),
        )

        /**
         * Whole-word and anchored adult patterns applied across categories, live channels, and VOD titles
         * AFTER allowlist phrases are stripped. Never uses bare substrings for Latin words.
         */
        private val SHARED_ADULT_PATTERNS = listOf(
            Regex("(?:^|\\s)(?:18\\+|\\+18|21\\+|\\+21|r18|r-18|nc17|nc\\s+17|x18|x\\s+18)(?:$|\\s)"),
            Regex("\\bx\\s+x\\s+x\\b"),
            Regex("\\b(?:adult|adults|adulte|adultes|adulto|adultos|adulti|nsfw|xxx|xxxx|porn|porno|pornography|pornografia)\\b"),
            Regex("\\b(?:erotic|erotica|erotik|erotique|erotico|erotika|sex|sexy|sexshop|sextv|hardcore|softcore|hentai|ecchi)\\b"),
            Regex("\\b(?:adults\\s+only|adult\\s+only|for\\s+adults|only\\s+adults|vip\\s+adult|x\\s+rated|xrated|rated\\s+r|24\\s+7\\s+xxx)\\b"),
            Regex("\\b(?:camgirl|camgirls|webcam\\s+sex|stripchat|striptease|escort|milf|bdsm|fetish|bukkake|gangbang|swinger|swingers|onlyfans)\\b"),
            Regex("\\b(?:peliculas\\s+x|cine\\s+x|canal\\s+x|tv\\s+x|interdit\\s+18|dla\\s+doroslych|pro\\s+dospele|pro\\s+dospely|fur\\s+erwachsene|para\\s+adultos|yetiskin|volwassenen|vuxen|voksne|aikuisille)\\b"),
            Regex("(?:^|\\s)(?:xx)(?:$|\\s)"),
            // Arabic (normalized: alef unified, ta marbuta -> ha, tashkeel stripped, digits -> ASCII)
            Regex("(?:للكبار|بالغين|اباحي|اباحيه|قنوات\\s+اباحيه|افلام\\s+اباحيه|سكس|بورن|بورنو|جنسي|عراه|افلام\\s+كبار|قنوات\\s+كبار)"),
            // Cyrillic / CJK / Korean
            Regex("(?:для\\s+взрослых|взрослые|порно|эротик|成人|成年人|성인)"),
        )

        /** Extra whole-word markers specific to live channel names. */
        private val CHANNEL_EXTRA_PATTERNS = listOf(
            Regex("\\b(?:adult\\s+hd|adult\\s+tv|adult\\s+channel|adult\\s+\\d+|sex\\s+tv|sex\\s+channel|ero\\s+tv|erotv|sexy\\s+tv|sexy\\s+sat|hot\\s+sex|strip\\s+club)\\b"),
        )

        /** Well-known adult TV networks, channels, and studios (caught even inside mixed/general groups). */
        private val KNOWN_ADULT_NETWORKS = listOf(
            Regex("\\b(?:brazzers|brazzer|playboy|playgirl|hustler|penthouse|dorcel|marc\\s+dorcel)\\b"),
            Regex("\\b(?:redlight|red\\s+light|vivid\\s+tv|vivid\\s+red|vivid\\s+touch|venus\\s+tv|sextreme|sex\\s+treme)\\b"),
            Regex("\\b(?:reality\\s+kings|evil\\s+angel|bangbros|bang\\s+bros|naughty\\s+america|teamskeet|mofos|faketaxi|fake\\s+taxi)\\b"),
            Regex("\\b(?:babestation|babes\\s+tv|xtsy|exotica|private\\s+tv|private\\s+spice|dusk\\s+tv|extasy|extasy\\s+tv)\\b"),
            Regex("\\b(?:pink\\s+o|pinko|cento\\s+x\\s+cento|centoxcento|superone|erox|eroxxx|jasmin\\s+tv|livejasmin|live\\s+jasmin)\\b"),
            Regex("\\b(?:vixen|blacked|tushy|wicked\\s+tv|x\\s+art|french\\s+lover|sexation|sextasy|visit\\s+x|beate\\s+uhse|blue\\s+movie)\\b"),
            Regex("\\b(?:television\\s+x|redhot\\s+tv|red\\s+hot\\s+tv|redhot\\s+sex|chaturbate|stripchat|bongacams|cam4|camsoda|myfreecams)\\b"),
            Regex("\\b(?:pornhub|xvideos|xnxx|xhamster|youporn|redtube|spankbang|eporner|man\\s+x\\s+tv|satisfaction\\s+tv)\\b"),
            Regex("\\b(?:blue\\s+hustler|dorcel\\s+tv|dorcel\\s+xxx|hustler\\s+tv|hustler\\s+hd|playboy\\s+tv|penthouse\\s+gold|penthouse\\s+black|penthouse\\s+hd)\\b"),
            Regex("\\b(?:adult\\s+channel|spicy\\s+tv|hot\\s+club\\s+tv|erox\\s+hd|true\\s+amateurs|digital\\s+playground|twisted\\s+visual)\\b"),
        )

        /** Unmistakable adult path/domain segments inside stream URLs. */
        private val URL_ADULT_PATTERNS = listOf(
            Regex("/(?:xxx|porn|porno|adult|adults|nsfw|erotic|18\\+|\\+18|hentai)(?:/|$|\\?|&|\\.|-|_)"),
            Regex("\\b(?:pornhub|xvideos|xnxx|xhamster|chaturbate|stripchat|brazzers|redtube|youporn)\\b"),
        )

        private fun stripSafePhrases(input: String): String =
            SAFE_EXCEPTIONS.fold(input) { acc, regex -> regex.replace(acc, " ") }.replace(Regex("\\s+"), " ").trim()

        /** Parses a free-text comma-separated blocklist into trimmed entries (length >= 2). */
        fun parseBlockedNamesCsv(csv: String): Set<String> = csv
            .split(',', '،', '\n', ';')
            .map { it.trim() }
            .filter { it.length >= 2 }
            .toCollection(LinkedHashSet())

        /** Normalizes case, Unicode accents, Arabic letter/digit variants, and punctuation separators. */
        fun normalize(value: String): String {
            val lowered = value.lowercase(Locale.ROOT)
            val decomposed = Normalizer.normalize(lowered, Normalizer.Form.NFKD)
                .replace(Regex("\\p{M}+"), "")
            val unified = buildString(decomposed.length) {
                for (ch in decomposed) {
                    when (ch) {
                        'أ', 'إ', 'آ', 'ٱ' -> append('ا')
                        'ة' -> append('ه')
                        'ى' -> append('ي')
                        'ؤ' -> append('و')
                        'ئ' -> append('ي')
                        '٠', '۰' -> append('0')
                        '١', '۱' -> append('1')
                        '٢', '۲' -> append('2')
                        '٣', '۳' -> append('3')
                        '٤', '۴' -> append('4')
                        '٥', '۵' -> append('5')
                        '٦', '۶' -> append('6')
                        '٧', '۷' -> append('7')
                        '٨', '۸' -> append('8')
                        '٩', '۹' -> append('9')
                        else -> append(ch)
                    }
                }
            }
            return unified
                .replace(Regex("[^\\p{L}\\p{N}+]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }
    }
}

/**
 * Per-playlist classification cache keyed by `(sourceId, policyKey)` so repeated list reads
 * never re-run regex matching on the same channel/category strings.
 */
object AdultFilterCache {
    private const val MAX_ENTRIES_PER_PLAYLIST = 1_500
    private const val MAX_PLAYLIST_BUCKETS = 8

    private class PlaylistBucket(val policyKey: Int) {
        val entries = ConcurrentHashMap<Int, Boolean>()
    }

    private val buckets = ConcurrentHashMap<Long, PlaylistBucket>()

    fun getOrPut(sourceId: Long, policyKey: Int, itemKey: String, compute: () -> Boolean): Boolean {
        val existing = buckets[sourceId]
        val bucket = if (existing != null && existing.policyKey == policyKey) {
            existing
        } else {
            if (buckets.size >= MAX_PLAYLIST_BUCKETS) {
                buckets.clear()
            }
            PlaylistBucket(policyKey).also { buckets[sourceId] = it }
        }
        val compactKey = itemKey.hashCode()
        bucket.entries[compactKey]?.let { return it }
        val result = compute()
        if (bucket.entries.size >= MAX_ENTRIES_PER_PLAYLIST) {
            bucket.entries.clear()
        }
        bucket.entries[compactKey] = result
        return result
    }

    fun invalidatePlaylist(sourceId: Long) {
        buckets.remove(sourceId)
    }

    fun clearAll() {
        buckets.clear()
    }

    /** Number of cached entries for [sourceId] (useful in tests/diagnostics). */
    fun sizeFor(sourceId: Long): Int = buckets[sourceId]?.entries?.size ?: 0
}
