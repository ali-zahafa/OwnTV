package tv.own.owntv.features.epg

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GuidePreviewDebouncerTest {

    @Test
    fun `debounces rapid focus changes and emits only settled target`() = runBlocking {
        val debouncer = GuidePreviewDebouncer<Long>(this, debounceMs = 120L)
        debouncer.onFocusChanged(1L)
        delay(40L)
        debouncer.onFocusChanged(2L)
        delay(40L)
        debouncer.onFocusChanged(3L)
        assertNull(debouncer.settled.value)

        delay(220L)
        assertEquals(3L, debouncer.settled.value)
        debouncer.cancel()
    }
}
