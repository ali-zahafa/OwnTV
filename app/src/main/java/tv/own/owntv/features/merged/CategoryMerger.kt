package tv.own.owntv.features.merged

import tv.own.owntv.core.database.entity.CategoryEntity

/**
 * Groups equivalent provider categories across multiple playlists into single unified folders
 * when the user selects "All playlists".
 *
 * Purely operates on category names at list-read time — playback queries only run a lightweight
 * SQLite `WHERE categoryId IN (:ids)` Paging3 query, so it has ZERO impact on stream buffering.
 */
data class MergedCategoryGroup(
    val mergedKey: String,
    val title: String,
    val categoryIds: List<Long>,
    val sourceIds: Set<Long>,
) {
    val playlistCount: Int get() = sourceIds.size
}

object CategoryMerger {
    const val KEY_PREFIX = "merged:"

    fun isMergedKey(key: String?): Boolean = key != null && key.startsWith(KEY_PREFIX)

    private val TASHKEEL = Regex("[\\u064B-\\u065F\\u0670\\u0640]")
    private val BRACKETED_DECOR = Regex("^\\s*[|\\[({][^\\]|)}]{1,10}[\\]|)}]\\s*")
    private val QUALITY_TOKENS = setOf(
        "hd", "fhd", "uhd", "sd", "4k", "8k", "hevc", "h265", "h264", "raw", "vip", "pro",
        "plus", "max", "extra", "backup", "low", "hq", "full", "tv", "multi", "sub", "dub",
        "new", "top", "best", "all", "vod", "live", "ch", "channels", "channel",
    )
    private val PREFIX_SEPARATORS = Regex("^[\\s|:•►▸★☆◆◇»«\\-_/~]+|[\\s|:•►▸★☆◆◇»«\\-_/~]+$")
    private val YEAR_REGEX = Regex("\\b(20\\d{2}|19\\d{2})\\b")

    private data class CanonicalRule(
        val id: String,
        val displayTitle: String,
        val priority: Int,
        val match: (norm: String, tokens: Set<String>, year: String?) -> Boolean,
    )

    private val AR_MARKERS = setOf("ar", "arab", "arabic", "عربي", "عربيه", "عرب", "العربيه", "العربي", "مصر", "مصري", "خليجي", "شامي", "مغربي")
    private val FR_MARKERS = setOf("fr", "fra", "french", "francais", "فرنسي", "فرنسيه", "الفرنسيه")
    private val EN_MARKERS = setOf("en", "eng", "english", "اجنبي", "اجنبيه", "انجليزي", "امريكي")
    private val TR_MARKERS = setOf("tr", "tur", "turkish", "تركي", "تركيه", "التركيه")
    private val IN_MARKERS = setOf("in", "hi", "hindi", "indian", "bollywood", "هندي", "هنديه", "بوليوود")
    private val KIDS_MARKERS = setOf("kids", "kid", "cartoon", "cartoons", "children", "anime", "اطفال", "كرتون", "انمي", "طفل", "enfants", "dessin", "animation")
    private val SPORT_MARKERS = setOf("sport", "sports", "bein", "ssc", "رياضه", "رياضي", "رياضيه", "كوره", "مباريات", "football", "soccer")
    private val NEWS_MARKERS = setOf("news", "اخبار", "اخباريه", "الاخبار", "actualites", "info")
    private val DOC_MARKERS = setOf("doc", "docs", "documentary", "documentaries", "وثائقي", "وثائقيه", "الوثائقيه", "documentaire")
    private val ISLAMIC_MARKERS = setOf("islam", "islamic", "quran", "religious", "religion", "اسلامي", "اسلاميه", "قران", "ديني", "دينيه")
    private val SERIES_WORDS = setOf("series", "serie", "séries", "shows", "show", "tvshows", "drama", "مسلسل", "مسلسلات", "دراما", "رمضان", "ramadan")
    private val MOVIE_WORDS = setOf("movie", "movies", "film", "films", "cinema", "aflam", "افلام", "فيلم", "سينما")
    private val RAMADAN_WORDS = setOf("رمضان", "ramadan")
    private val NETFLIX_WORDS = setOf("netflix", "نتفليكس", "نتفلكس")

    private fun hasAny(tokens: Set<String>, set: Set<String>) = tokens.any { it in set }

    private fun buildGroup(
        categories: List<CategoryEntity>,
        isSeriesHint: Boolean,
        isMovieHint: Boolean,
    ): List<MergedCategoryGroup> {
        if (categories.isEmpty()) return emptyList()
        data class Bucket(
            val key: String,
            val priority: Int,
            var title: String,
            val ids: MutableList<Long> = ArrayList(),
            val sources: MutableSet<Long> = LinkedHashSet(),
        )
        val buckets = LinkedHashMap<String, Bucket>()
        for (cat in categories) {
            val (key, title, prio) = classify(cat.name, isSeriesHint, isMovieHint)
            val b = buckets.getOrPut(key) { Bucket(key, prio, title) }
            b.ids.add(cat.id)
            b.sources.add(cat.sourceId)
            // Prefer a cleaner shorter Arabic/non-decorated label if the existing one is noisy.
            if (b.title.length > title.length && title.length >= 3 && prio == 500) {
                b.title = title
            }
        }
        return buckets.values
            .sortedWith(compareBy<Bucket> { it.priority }.thenByDescending { it.sources.size }.thenBy { it.title.lowercase() })
            .map { b -> MergedCategoryGroup(KEY_PREFIX + b.key, b.title, b.ids, b.sources) }
    }

    /** Merges categories for Live TV, Movies, or Series into unified groups across playlists. */
    fun merge(
        categories: List<CategoryEntity>,
        isSeriesSection: Boolean = false,
        isMovieSection: Boolean = false,
    ): List<MergedCategoryGroup> = buildGroup(categories, isSeriesSection, isMovieSection)

    internal data class Classification(val key: String, val title: String, val priority: Int)

    internal fun classify(rawName: String, isSeriesSection: Boolean, isMovieSection: Boolean): Classification {
        val cleanedDisplay = cleanDisplayTitle(rawName)
        val norm = normalizeArabicAndSymbols(rawName)
        val rawTokens = norm.split(' ').filter { it.isNotBlank() }.toSet()
        val year = YEAR_REGEX.find(norm)?.value
        val hasSeries = isSeriesSection || hasAny(rawTokens, SERIES_WORDS)
        val hasMovie = isMovieSection || hasAny(rawTokens, MOVIE_WORDS)
        val hasRamadan = hasAny(rawTokens, RAMADAN_WORDS)
        val hasNetflix = hasAny(rawTokens, NETFLIX_WORDS)

        // 1) Ramadan by year (high demand in Arabic IPTV libraries)
        if (hasRamadan && year != null) {
            return Classification("ramadan_$year", "رمضان $year", 10 - (year.toIntOrNull()?.minus(2000) ?: 0).coerceIn(0, 30))
        }
        if (hasRamadan) {
            return Classification("ramadan", "رمضان", 15)
        }

        // 2) Netflix unified
        if (hasNetflix && hasSeries) return Classification("netflix_series", "Netflix مسلسلات", 20)
        if (hasNetflix && hasMovie) return Classification("netflix_movies", "Netflix أفلام", 21)
        if (hasNetflix) return Classification("netflix", "Netflix", 22)

        // 3) Kids / Anime
        if (hasAny(rawTokens, KIDS_MARKERS)) {
            if (rawTokens.contains("anime") || rawTokens.contains("انمي")) {
                return Classification("anime", "أنمي", 30)
            }
            return Classification(
                when {
                    isSeriesSection -> "kids_series"
                    isMovieSection -> "kids_movies"
                    else -> "kids"
                },
                when {
                    isSeriesSection -> "أطفال وكرتون"
                    isMovieSection -> "أفلام أطفال وكرتون"
                    else -> "أطفال وكرتون"
                },
                31,
            )
        }

        // 4) Language / Region + Year / Type buckets
        val langPrefix = when {
            hasAny(rawTokens, AR_MARKERS) -> "ar" to "عربي"
            hasAny(rawTokens, FR_MARKERS) -> "fr" to "فرنسي"
            hasAny(rawTokens, TR_MARKERS) -> "tr" to "تركي"
            hasAny(rawTokens, IN_MARKERS) -> "in" to "هندي"
            hasAny(rawTokens, EN_MARKERS) -> "en" to "أجنبي"
            else -> null
        }

        if (isSeriesSection && year != null) {
            return if (langPrefix != null) {
                Classification(
                    "series_${langPrefix.first}_$year",
                    "مسلسلات ${langPrefix.second} $year",
                    40 - (year.toIntOrNull()?.minus(2000) ?: 0).coerceIn(0, 30),
                )
            } else {
                Classification(
                    "series_$year",
                    "مسلسلات $year",
                    45 - (year.toIntOrNull()?.minus(2000) ?: 0).coerceIn(0, 30),
                )
            }
        }
        if (isMovieSection && year != null) {
            return if (langPrefix != null) {
                Classification(
                    "movies_${langPrefix.first}_$year",
                    "أفلام ${langPrefix.second} $year",
                    40 - (year.toIntOrNull()?.minus(2000) ?: 0).coerceIn(0, 30),
                )
            } else {
                Classification(
                    "movies_$year",
                    "أفلام $year",
                    45 - (year.toIntOrNull()?.minus(2000) ?: 0).coerceIn(0, 30),
                )
            }
        }

        if (langPrefix != null) {
            if (hasSeries && !isMovieSection) {
                return Classification("series_${langPrefix.first}", "مسلسلات ${langPrefix.second}", 60)
            }
            if (hasMovie && !isSeriesSection) {
                return Classification("movies_${langPrefix.first}", "أفلام ${langPrefix.second}", 60)
            }
        }

        // 5) Sports / News / Documentary / Islamic (primarily Live TV & generic VOD)
        if (!isSeriesSection && !isMovieSection) {
            if (rawTokens.contains("bein")) return Classification("live_bein", "beIN Sports", 50)
            if (rawTokens.contains("ssc")) return Classification("live_ssc", "SSC Sports", 51)
            if (hasAny(rawTokens, SPORT_MARKERS)) return Classification("live_sports", "رياضة", 52)
            if (hasAny(rawTokens, NEWS_MARKERS)) return Classification("live_news", "أخبار", 55)
            if (hasAny(rawTokens, DOC_MARKERS)) return Classification("live_doc", "وثائقي", 58)
            if (hasAny(rawTokens, ISLAMIC_MARKERS)) return Classification("live_islamic", "إسلامية وقرآن", 59)
            if (langPrefix != null && rawTokens.size <= 3) {
                return Classification("live_${langPrefix.first}", langPrefix.second, 70)
            }
        }

        // 6) Fallback: strip quality/provider noise and merge exact/token-equivalent names!
        val coreTokens = rawTokens.filter { it !in QUALITY_TOKENS && it.length > 1 }.sorted()
        val fallbackKey = if (coreTokens.isNotEmpty()) {
            coreTokens.joinToString("_")
        } else {
            norm.replace(' ', '_').ifBlank { rawName.trim().lowercase() }
        }
        return Classification(
            key = "cat_$fallbackKey",
            title = cleanedDisplay.ifBlank { rawName.trim() },
            priority = 500,
        )
    }

    internal fun cleanDisplayTitle(raw: String): String {
        var s = raw.trim()
        repeat(2) {
            s = s.replace(BRACKETED_DECOR, "").trim()
        }
        s = s.replace(PREFIX_SEPARATORS, "").trim()
        s = s.replace(Regex("\\s{2,}"), " ")
        return s.ifBlank { raw.trim() }
    }

    internal fun normalizeArabicAndSymbols(raw: String): String {
        var s = raw.lowercase()
            .replace(TASHKEEL, "")
            .replace('أ', 'ا')
            .replace('إ', 'ا')
            .replace('آ', 'ا')
            .replace('ى', 'ي')
            .replace('ة', 'ه')
            .replace('ؤ', 'و')
            .replace('ئ', 'ي')
            .replace('é', 'e')
            .replace('è', 'e')
            .replace('ê', 'e')
            .replace('à', 'a')
            .replace('ç', 'c')
        s = s.replace(Regex("[^\\p{L}\\p{N}\\s]"), " ")
        s = s.replace(Regex("\\s+"), " ").trim()
        return s
    }
}
