package tv.own.owntv.player

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.staticCompositionLocalOf

val LocalLongPressSeek = staticCompositionLocalOf<LongPressSeekAccelerator?> { null }

/**
 * Handles remote long-press seeking for movies and series:
 * - Short press: normal `±stepMs` (Settings → Seek step).
 * - Continuous hold >= 4 seconds on Left/Right (or Media Rewind/FastForward):
 *   jumps `±3 minutes` (`180_000L` ms) repeatedly every ~900ms until the key is released,
 *   clamped safely to `[0, durationMs]`.
 *
 * Uses a self-driven timer instead of relying solely on Android TV hardware key-repeat events,
 * so holding keeps advancing smoothly even when focus shifts to the seek bar on the first press.
 */
class LongPressSeekAccelerator(
    private val holdThresholdMs: Long = DEFAULT_HOLD_THRESHOLD_MS,
    private val repeatIntervalMs: Long = DEFAULT_REPEAT_INTERVAL_MS,
    private val fastStepMs: Long = DEFAULT_FAST_STEP_MS,
    private val clockMs: () -> Long = SystemClock::elapsedRealtime,
) {
    private val handler = Handler(Looper.getMainLooper())
    private var activeDirection: Int = 0 // -1 back, +1 forward, 0 idle
    private var startedAtMs: Long = 0L
    private var fastActive: Boolean = false
    private var onFastStep: ((deltaMs: Long) -> Unit)? = null
    private var onFastStateChanged: ((active: Boolean, direction: Int, stepsCount: Int) -> Unit)? = null
    private var stepsCount: Int = 0

    private val tickRunnable = object : Runnable {
        override fun run() {
            val dir = activeDirection
            if (dir == 0) return
            fastActive = true
            stepsCount++
            val delta = dir * fastStepMs
            onFastStep?.invoke(delta)
            onFastStateChanged?.invoke(true, dir, stepsCount)
            handler.postDelayed(this, repeatIntervalMs)
        }
    }

    /** Call on KeyDown (repeatCount == 0 starts tracking; repeats are safely absorbed once held). */
    fun onKeyDown(
        direction: Int,
        repeatCount: Int,
        onNormalStep: (deltaMs: Long) -> Unit,
        normalStepMs: Long,
        onFastStep: (deltaMs: Long) -> Unit,
        onFastStateChanged: ((active: Boolean, direction: Int, stepsCount: Int) -> Unit)? = null,
    ) {
        if (direction == 0) return
        if (activeDirection == direction && repeatCount > 0) {
            // Once timer is armed, fast mode takes over after holdThresholdMs; before that allow
            // modest repeat steps so short holds still feel responsive.
            if (!fastActive && clockMs() - startedAtMs < holdThresholdMs) {
                onNormalStep(direction * normalStepMs)
            }
            return
        }
        cancel()
        activeDirection = direction
        startedAtMs = clockMs()
        fastActive = false
        stepsCount = 0
        this.onFastStep = onFastStep
        this.onFastStateChanged = onFastStateChanged
        onNormalStep(direction * normalStepMs)
        handler.postDelayed(tickRunnable, holdThresholdMs)
    }

    /** Call on KeyUp for Left/Right/Rewind/FastForward. */
    fun onKeyUp(direction: Int) {
        if (activeDirection == direction || direction == 0) {
            cancel()
        }
    }

    fun cancel() {
        val wasFast = fastActive
        activeDirection = 0
        fastActive = false
        stepsCount = 0
        handler.removeCallbacks(tickRunnable)
        val cb = onFastStateChanged
        onFastStep = null
        onFastStateChanged = null
        if (wasFast) cb?.invoke(false, 0, 0)
    }

    companion object {
        const val DEFAULT_HOLD_THRESHOLD_MS = 4_000L
        const val DEFAULT_REPEAT_INTERVAL_MS = 900L
        const val DEFAULT_FAST_STEP_MS = 3 * 60_000L // 3 minutes

        fun clampDelta(positionMs: Long, durationMs: Long, deltaMs: Long): Long {
            if (durationMs <= 0L) return deltaMs
            val target = (positionMs + deltaMs).coerceIn(0L, durationMs)
            return target - positionMs
        }
    }
}
