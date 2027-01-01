package tv.own.owntv.player

import java.util.concurrent.ConcurrentHashMap

data class ChannelDiagnosticSnapshot(
    val channelId: Long,
    val channelName: String,
    val openCount: Int,
    val stallCount: Int,
    val errorCount: Int,
    val lastStartMs: Long,
    val avgStartMs: Long,
    val lastStallRecoveryMs: Long,
    val lastErrorClass: PlaybackErrorClass?,
)

/**
 * Local-only playback performance & stall tracker (Batch 1.9).
 *
 * Records channel start time (M1), stall count / recovery time (M2), and error class locally
 * in a bounded map so the user can inspect smoothness per channel. NEVER transmits data.
 */
object LocalStallDiagnostics {
    private const val MAX_TRACKED_CHANNELS = 120

    private class Entry(val channelId: Long, @Volatile var name: String) {
        var openCount = 0
        var totalStartMs = 0L
        var lastStartMs = 0L
        var stallCount = 0
        var lastStallRecoveryMs = 0L
        var errorCount = 0
        var lastErrorClass: PlaybackErrorClass? = null
        var updatedAt = System.currentTimeMillis()
    }

    private val entries = ConcurrentHashMap<Long, Entry>()

    fun recordStart(channelId: Long, channelName: String, startDurationMs: Long) {
        val clamped = startDurationMs.coerceAtLeast(0L)
        synchronized(entries) {
            evictIfNeeded()
            val e = entries.getOrPut(channelId) { Entry(channelId, channelName) }
            e.name = channelName
            e.openCount++
            e.lastStartMs = clamped
            e.totalStartMs += clamped
            e.updatedAt = System.currentTimeMillis()
        }
    }

    fun recordStall(channelId: Long, channelName: String, recoveryMs: Long = 0L) {
        synchronized(entries) {
            evictIfNeeded()
            val e = entries.getOrPut(channelId) { Entry(channelId, channelName) }
            e.name = channelName
            e.stallCount++
            if (recoveryMs > 0L) e.lastStallRecoveryMs = recoveryMs
            e.updatedAt = System.currentTimeMillis()
        }
    }

    fun recordError(channelId: Long, channelName: String, errorClass: PlaybackErrorClass) {
        synchronized(entries) {
            evictIfNeeded()
            val e = entries.getOrPut(channelId) { Entry(channelId, channelName) }
            e.name = channelName
            e.errorCount++
            e.lastErrorClass = errorClass
            e.updatedAt = System.currentTimeMillis()
        }
    }

    fun snapshot(): List<ChannelDiagnosticSnapshot> = synchronized(entries) {
        entries.values
            .sortedByDescending { it.updatedAt }
            .map { e ->
                ChannelDiagnosticSnapshot(
                    channelId = e.channelId,
                    channelName = e.name,
                    openCount = e.openCount,
                    stallCount = e.stallCount,
                    errorCount = e.errorCount,
                    lastStartMs = e.lastStartMs,
                    avgStartMs = if (e.openCount > 0) e.totalStartMs / e.openCount else 0L,
                    lastStallRecoveryMs = e.lastStallRecoveryMs,
                    lastErrorClass = e.lastErrorClass,
                )
            }
    }

    fun clear() {
        synchronized(entries) { entries.clear() }
    }

    private fun evictIfNeeded() {
        if (entries.size < MAX_TRACKED_CHANNELS) return
        val oldest = entries.values.minByOrNull { it.updatedAt } ?: return
        entries.remove(oldest.channelId)
    }
}
