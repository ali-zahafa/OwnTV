package tv.own.owntv.features.search

/**
 * Pure-Kotlin Arabic text normalizer for fast, consistent search matching across playlists.
 *
 * Handles:
 * - Arabic diacritics (tashkeel: U+064B..U+065F, U+0670) and tatweel (U+0640)
 * - Alef variants (أ إ آ ٱ → ا)
 * - Alef maqsura (ى → ي) and taa marbuta (ة → ه)
 * - Hamza carriers (ؤ → و, ئ → ي)
 * - Arabic-Indic digits (٠-٩) and Extended Arabic-Indic digits (۰-۹) → ASCII 0-9
 * - Lowercasing and collapsing repeated whitespace
 *
 * Designed to be computed at sync time or once per query — never per rendered item frame.
 */
object ArabicSearchNormalizer {
    private val STRIP_CHARS = Regex("[\\u0640\\u064B-\\u065F\\u0670]")
    private val MULTI_SPACE = Regex("\\s+")

    fun normalize(input: String): String {
        if (input.isEmpty()) return ""
        val sb = StringBuilder(input.length)
        for (ch in input) {
            val mapped = when (ch) {
                '\u0622', '\u0623', '\u0625', '\u0671' -> '\u0627' // آ أ إ ٱ -> ا
                '\u0649' -> '\u064A' // ى -> ي
                '\u0629' -> '\u0647' // ة -> ه
                '\u0624' -> '\u0648' // ؤ -> و
                '\u0626' -> '\u064A' // ئ -> ي
                in '\u0660'..'\u0669' -> ('0' + (ch - '\u0660')) // ٠-٩
                in '\u06F0'..'\u06F9' -> ('0' + (ch - '\u06F0')) // ۰-۹
                else -> ch
            }
            sb.append(mapped)
        }
        return STRIP_CHARS.replace(sb.toString(), "")
            .lowercase()
            .let { MULTI_SPACE.replace(it, " ").trim() }
    }

    /** Returns true when normalized [haystack] contains normalized [query]. */
    fun matches(haystack: String, query: String): Boolean {
        val q = normalize(query)
        if (q.isEmpty()) return true
        return normalize(haystack).contains(q)
    }
}
