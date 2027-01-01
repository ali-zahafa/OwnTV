package tv.own.owntv.player

/**
 * Classifies playback failures so retry policies avoid blindly hammering IPTV portals (Batch 1.5).
 */
enum class PlaybackErrorClass {
    /** HTTP 429 / 458 / max connections / account busy — back off aggressively to avoid bans. */
    CONNECTION_LIMIT,
    /** HTTP 401 / 403 / authorization failed — stop retrying blindly; re-auth or report. */
    ACCESS_DENIED,
    /** HTTP 404 / 410 / stream offline — minimal retries. */
    DEAD_CHANNEL,
    /** Hardware/software decoder or unsupported codec error — switch engine instead of retrying URL. */
    DECODER,
    /** Transient timeout, DNS, reset, or connection drop — bounded exponential backoff. */
    NETWORK,
    /** Unclassified error — single cautious retry. */
    UNKNOWN,
}

data class RetryPolicy(
    val maxAttempts: Int,
    val initialBackoffMs: Long,
    val maxBackoffMs: Long,
    val switchEngine: Boolean = false,
) {
    fun delayForAttempt(attemptIndex: Int): Long {
        if (attemptIndex <= 0) return initialBackoffMs
        var delay = initialBackoffMs
        repeat(attemptIndex.coerceAtMost(6)) { delay = (delay * 2).coerceAtMost(maxBackoffMs) }
        return delay
    }
}

object PlaybackErrorClassifier {

    fun classify(httpCode: Int? = null, message: String? = null): PlaybackErrorClass {
        if (httpCode != null) {
            when (httpCode) {
                429, 458, 509 -> return PlaybackErrorClass.CONNECTION_LIMIT
                401, 403 -> return PlaybackErrorClass.ACCESS_DENIED
                404, 410 -> return PlaybackErrorClass.DEAD_CHANNEL
                in 500..504, 408 -> return PlaybackErrorClass.NETWORK
            }
        }
        val m = message?.lowercase().orEmpty()
        return when {
            m.contains("max_connections") || m.contains("too many") || m.contains("account busy") ||
                m.contains("connection limit") || m.contains("already active") -> PlaybackErrorClass.CONNECTION_LIMIT
            m.contains("authorization failed") || m.contains("unauthorized") || m.contains("forbidden") ||
                m.contains("access denied") || m.contains("invalid token") -> PlaybackErrorClass.ACCESS_DENIED
            m.contains("decoder") || m.contains("mediacodec") || m.contains("unsupported codec") ||
                m.contains("no suitable decoder") || m.contains("format_exceeds") -> PlaybackErrorClass.DECODER
            m.contains("not found") || m.contains("404") || m.contains("channel offline") ||
                m.contains("stream unavailable") -> PlaybackErrorClass.DEAD_CHANNEL
            m.contains("timeout") || m.contains("timed out") || m.contains("reset") ||
                m.contains("unreachable") || m.contains("eof") || m.contains("network") ||
                m.contains("socket") || m.contains("dns") || m.contains("unknownhost") -> PlaybackErrorClass.NETWORK
            else -> PlaybackErrorClass.UNKNOWN
        }
    }

    fun policyFor(errorClass: PlaybackErrorClass): RetryPolicy = when (errorClass) {
        PlaybackErrorClass.CONNECTION_LIMIT -> RetryPolicy(maxAttempts = 1, initialBackoffMs = 6_000L, maxBackoffMs = 15_000L)
        PlaybackErrorClass.ACCESS_DENIED -> RetryPolicy(maxAttempts = 0, initialBackoffMs = 0L, maxBackoffMs = 0L)
        PlaybackErrorClass.DEAD_CHANNEL -> RetryPolicy(maxAttempts = 1, initialBackoffMs = 2_000L, maxBackoffMs = 4_000L)
        PlaybackErrorClass.DECODER -> RetryPolicy(maxAttempts = 1, initialBackoffMs = 250L, maxBackoffMs = 500L, switchEngine = true)
        PlaybackErrorClass.NETWORK -> RetryPolicy(maxAttempts = 3, initialBackoffMs = 1_500L, maxBackoffMs = 8_000L)
        PlaybackErrorClass.UNKNOWN -> RetryPolicy(maxAttempts = 1, initialBackoffMs = 2_000L, maxBackoffMs = 4_000L)
    }
}
