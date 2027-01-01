package tv.own.owntv.player

import org.junit.Assert.assertEquals
import org.junit.Test

class LocalStallDiagnosticsTest {

    @Test
    fun `records start times, stalls, and errors locally without overflow`() {
        LocalStallDiagnostics.clear()
        LocalStallDiagnostics.recordStart(42L, "News HD", 1200L)
        LocalStallDiagnostics.recordStart(42L, "News HD", 800L)
        LocalStallDiagnostics.recordStall(42L, "News HD", 1500L)
        LocalStallDiagnostics.recordError(42L, "News HD", PlaybackErrorClass.NETWORK)

        val snap = LocalStallDiagnostics.snapshot()
        assertEquals(1, snap.size)
        assertEquals(2, snap[0].openCount)
        assertEquals(1000L, snap[0].avgStartMs)
        assertEquals(1, snap[0].stallCount)
        assertEquals(1500L, snap[0].lastStallRecoveryMs)
        assertEquals(PlaybackErrorClass.NETWORK, snap[0].lastErrorClass)
        LocalStallDiagnostics.clear()
    }
}
