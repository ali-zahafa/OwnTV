package tv.own.owntv.features.epg

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Debounces guide preview image loading while the user holds D-pad Up/Down/Left/Right (Batch 1.10).
 *
 * Never spawns a second live stream; simply delays emitting the focused preview target until
 * focus settles for [debounceMs] milliseconds so weak TV devices stay smooth (M4).
 */
class GuidePreviewDebouncer<T>(
    private val scope: CoroutineScope,
    private val debounceMs: Long = 200L,
) {
    private val _settled = MutableStateFlow<T?>(null)
    val settled: StateFlow<T?> = _settled.asStateFlow()

    private var pendingJob: Job? = null

    fun onFocusChanged(target: T?) {
        pendingJob?.cancel()
        if (target == null) {
            _settled.value = null
            return
        }
        pendingJob = scope.launch {
            delay(debounceMs)
            _settled.value = target
        }
    }

    fun cancel() {
        pendingJob?.cancel()
        pendingJob = null
    }
}
