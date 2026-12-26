package tv.own.owntv.features.adultfilter

import java.text.Normalizer
import java.util.Locale
import tv.own.owntv.core.content.AdultCategoryClassifier
import tv.own.owntv.core.database.entity.CategoryEntity

/**
 * Pure, global adult-content filter policy applied across every playlist and profile whenever
 * the user enables the filter.
 *
 * Combines:
 * 1. Upstream [AdultCategoryClassifier] checks on provider category names.
 * 2. Extended multilingual & Arabic category markers (`18+`, `XXX`, `NSFW`, `للكبار`, `اباحي`, etc.).
 * 3. Known adult TV channel/network brands so channels placed inside mixed/general categories are still caught.
 * 4. Conservative title/URL markers with safe-phrase exclusions to prevent false positives
 *    (such as "Adult Swim", "Sex and the City", "Essex", "Sussex").
 * 5. User-managed custom blocked keywords.
 */
data class AdultFilterPolicy(
    val enabled: Boolean = false,
    val filterTitles: Boolean = true,
    val customKeywords: Set<String> = emptySet(),
) {
    private val normalizedKeywords: List<String> = customKeywords
        .map { normalize(it) }
        .filter { it.isNotEmpty() }
        .distinct()

    /** True if [categoryName] should be hidden globally by this policy. */
    fun isAdultCategory(categoryName: String?): Boolean {
        if (!enabled || categoryName.isNullOrBlank()) return false
        if (AdultCategoryClassifier.isAdult(categoryName)) return true
        val cleaned = stripSafePhrases(normalize(categoryName))
        if (matchesCustomKeyword(cleaned)) return true
        return CATEGORY_PATTERNS.any { it.containsMatchIn(cleaned) } ||
            KNOWN_ADULT_NETWORKS.any { it.containsMatchIn(cleaned) }
    }

    /** True if a live channel should be hidden globally by this policy. */
    fun isAdultChannel(
        name: String?,
        categoryName: String? = null,
        streamUrl: String? = null,
    ): Boolean {
        if (!enabled) return false
        if (isAdultCategory(categoryName)) return true
        if (!name.isNullOrBlank()) {
            val cleanedName = stripSafePhrases(normalize(name))
            if (matchesCustomKeyword(cleanedName)) return true
            if (filterTitles) {
                if (CHANNEL_TITLE_PATTERNS.any { it.containsMatchIn(cleanedName) }) return true
                if (KNOWN_ADULT_NETWORKS.any { it.containsMatchIn(cleanedName) }) return true
            }
        }
        if (filterTitles && !streamUrl.isNullOrBlank()) {
            val urlNorm = streamUrl.lowercase(Locale.ROOT)
            if (URL_ADULT_PATTERNS.any { it.containsMatchIn(urlNorm) }) return true
            if (normalizedKeywords.isNotEmpty()) {
                val urlCompact = normalize(streamUrl)
                if (matchesCustomKeyword(urlCompact)) return true
            }
        }
        return false
    }

    /**
     * True if a movie or series should be hidden globally by this policy.
     * Uses category matching + custom keywords + high-confidence explicit title/network markers
     * (keeping out ambiguous words like bare "sex" or "adult" to avoid blocking mainstream shows).
     */
    fun isAdultVod(
        name: String?,
        categoryName: String? = null,
        plot: String? = null,
    ): Boolean {
        if (!enabled) return false
        if (isAdultCategory(categoryName)) return true
        if (!name.isNullOrBlank()) {
            val cleanedName = stripSafePhrases(normalize(name))
            if (matchesCustomKeyword(cleanedName)) return true
            if (filterTitles) {
                if (VOD_TITLE_PATTERNS.any { it.containsMatchIn(cleanedName) }) return true
                if (KNOWN_ADULT_NETWORKS.any { it.containsMatchIn(cleanedName) }) return true
            }
        }
        if (normalizedKeywords.isNotEmpty() && !plot.isNullOrBlank()) {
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
            .filter { it.id !in baseHidden && isAdultCategory(it.name) }
            .map { it.id }
            .toList()
        if (extra.isEmpty()) return baseHidden
        return LinkedHashSet(baseHidden).apply { addAll(extra) }
    }

    /** True if [category] itself is blocked by this policy. */
    fun blocksCategory(category: CategoryEntity): Boolean = enabled && isAdultCategory(category.name)

    private fun matchesCustomKeyword(normalizedText: String): Boolean {
        if (normalizedKeywords.isEmpty() || normalizedText.isEmpty()) return false
        return normalizedKeywords.any { kw -> normalizedText.contains(kw) }
    }

    companion object {
        val DISABLED = AdultFilterPolicy(enabled = false)

        private val SAFE_EXCEPTIONS = listOf(
            Regex("\\badult\\s+swim\\b"),
            Regex("\\bsex\\s+and\\s+the\\s+city\\b"),
            Regex("\\bsex\\s+education\\b"),
            Regex("\\bthe\\s+sex\\s+lives\\b"),
            Regex("\\bsex\\s+crimes\\b"),
            Regex("\\bsex\\s+pistols\\b"),
            Regex("\\bessex\\b"),
            Regex("\\bsussex\\b"),
            Regex("\\bmiddlesex\\b"),
            Regex("\\bwessex\\b"),
            Regex("\\bsextant\\b"),
            Regex("\\bsextet\\b"),
            Regex("\\bsexton\\b"),
        )

        /** Extended adult markers for category/group names across all playlists. */
        private val CATEGORY_PATTERNS = listOf(
            Regex("(?:^|\\s)(?:18\\+|\\+18|21\\+|\\+21|r18|r-18|nc17|nc\\s+17|x18|x\\s+18)(?:$|\\s)"),
            Regex("\\b(?:adult|adults|adulte|adultes|adulto|adultos|adulti|nsfw|xxx|xxxx|porn|porno|pornography|pornografia)\\b"),
            Regex("\\b(?:erotic|erotica|erotik|erotique|erotico|erotika|sex|sexy|sexshop|sextv|hardcore|softcore|hentai|ecchi)\\b"),
            Regex("\\b(?:for\\s+adults|only\\s+adults|x\\s+rated|xrated|adult\\s+only|adults\\s+only|playboy|onlyfans)\\b"),
            Regex("\\b(?:camgirl|camgirls|webcam\\s+sex|stripchat|striptease|escort|milf|bdsm|fetish|bukkake|gangbang|swinger|swingers)\\b"),
            Regex("\\b(?:peliculas\\s+x|cine\\s+x|canal\\s+x|tv\\s+x|interdit\\s+18|dla\\s+doroslych|pro\\s+dospele|pro\\s+dospely|fur\\s+erwachsene|para\\s+adultos|yetiskin|volwassenen|vuxen|voksne|aikuisille)\\b"),
            Regex("(?:^|\\s)(?:xx)(?:$|\\s)"),
            // Arabic (normalized: alef unified, ta marbuta -> ha, tashkeel stripped, Arabic digits -> ASCII)
            Regex("(?:للكبار|اباحي|اباحيه|سكس|بورن|بورنو|جنسي|عراه|بالغين|افلام\\s+كبار|قنوات\\s+كبار)"),
            // Cyrillic / CJK / Korean
            Regex("(?:для\\s+взрослых|взрослые|порно|эротик|成人|成年人|성인)"),
        )

        /** Live channel name markers (more assertive than VOD since TV channels use explicit branding). */
        private val CHANNEL_TITLE_PATTERNS = listOf(
            Regex("(?:^|\\s)(?:18\\+|\\+18|21\\+|\\+21|r18|nc17|x18)(?:$|\\s)"),
            Regex("\\b(?:xxx|xxxx|nsfw|porn|porno|pornography|pornografia|erotic|erotica|erotik|erotique|erotico|erotika)\\b"),
            Regex("\\b(?:hardcore|softcore|hentai|x\\s+rated|xrated|adult\\s+only|adults\\s+only|adult\\s+hd|adult\\s+tv|adult\\s+channel|adult\\s+\\d+)\\b"),
            Regex("\\b(?:sex\\s+tv|sextv|sex\\s+channel|ero\\s+tv|erotv|sexy\\s+tv|sexy\\s+sat|hot\\s+sex|gay\\s+xxx|lesbian\\s+xxx|milf|bdsm|fetish|striptease|strip\\s+club|onlyfans)\\b"),
            Regex("(?:للكبار|اباحي|اباحيه|سكس|بورن|بورنو|جنسي)"),
        )

        /** High-confidence VOD title markers (avoids false positives on mainstream drama/comedy titles). */
        private val VOD_TITLE_PATTERNS = listOf(
            Regex("(?:^|\\s)(?:18\\+|\\+18|21\\+|\\+21|r18|nc17)(?:$|\\s)"),
            Regex("\\b(?:xxx|xxxx|nsfw|porn|porno|pornography|pornografia|hentai|hardcore|softcore|x\\s+rated|xrated|onlyfans|bdsm|bukkake|gangbang)\\b"),
            Regex("(?:للكبار\\s+فقط|اباحي|اباحيه|سكس|بورن|بورنو)"),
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
            SAFE_EXCEPTIONS.fold(input) { acc, regex -> regex.replace(acc, " ") }

        /** Normalizes case, Unicode accents, Arabic letter/digit variants, and punctuation separators. */
        fun normalize(value: String): String {
            val lowered = value.lowercase(Locale.ROOT)
            val decomposed = Normalizer.normalize(lowered, Normalizer.Form.NFKD)
                .replace(Regex("\\p{M}+"), "")
            val unified = buildString(decomposed.length) {
                for (ch in decomposed) {
                    when (ch) {
                        // Arabic alef / ta marbuta / alef maksura normalization
                        'أ', 'إ', 'آ', 'ٱ' -> append('ا')
                        'ة' -> append('ه')
                        'ى' -> append('ي')
                        'ؤ' -> append('و')
                        'ئ' -> append('ي')
                        // Eastern Arabic & Persian digits -> ASCII digits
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
