package tv.own.owntv.ui.theme

import android.app.ActivityManager
import android.content.Context

/**
 * Weak-device detector (Fire TV Stick / low-RAM Android TV boxes) used to default
 * animations and image cache budgets to lighter settings (Batch 1.8).
 */
object LowRamDetector {
    private const val LOW_RAM_THRESHOLD_BYTES = 2_200L * 1024L * 1024L // ~2.15 GiB

    fun isLowRamDevice(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        if (am.isLowRamDevice) return true
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        return info.totalMem in 1L..LOW_RAM_THRESHOLD_BYTES
    }

    /** Recommended Coil disk cache cap (MB): smaller footprint to prevent ~1 GB app data bloat. */
    fun recommendedImageCacheMb(isLowRam: Boolean): Long = if (isLowRam) 48L else 64L

    /** Recommended debounce (ms) before loading guide preview images while scrolling (Batch 1.10). */
    fun recommendedPreviewDebounceMs(isLowRam: Boolean): Long = if (isLowRam) 320L else 180L
}
