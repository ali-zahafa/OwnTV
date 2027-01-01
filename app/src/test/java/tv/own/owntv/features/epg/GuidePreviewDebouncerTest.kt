package tv.own.owntv.features.epg

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GuidePreviewDebouncerTest {

    @Test
    fun `debounces rapid focus changes and emits only settled target`() = runTest {
        val debouncer = GuidePreviewDebouncer<Long>(backgroundScope, debounceMs = 200L)
        debouncer.onFocusChanged(1L)
        advanceTimeBy(100L)
        debouncer.onFocusChanged(2L)
        advanceTimeBy(100L)
        debouncer.onFocusChanged(3L)
        runCurrent()
        assertNull(debouncer.settled.value)

        advanceTimeBy(200L)
        runCurrent()
        assertEquals(3L, debouncer.settled.value)
    }
}
