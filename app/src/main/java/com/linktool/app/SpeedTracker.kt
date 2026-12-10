package com.linktool.app

import java.util.Locale

/**
 * Live speed + ETA for an active download, from progress samples.
 * The progress row shows speed (bytes/second) and estimated seconds
 * remaining, not just percent. Speed is smoothed so it does not
 * jump with every buffer read.
 */
class SpeedTracker {
    private var lastBytes = 0L
    private var lastTime = 0L
    private var speedBytesPerSec = 0.0

    /** Feed a progress sample; returns (speed bytes/sec, ETA seconds). */
    fun sample(doneBytes: Long, totalBytes: Long): Pair<Double, Long?> {
        val now = System.currentTimeMillis()
        if (lastTime == 0L) {
            lastTime = now
            lastBytes = doneBytes
            return 0.0 to null
        }
        val dtMs = now - lastTime
        if (dtMs >= 500) {
            val instant = (doneBytes - lastBytes).toDouble() * 1000.0 / dtMs
            speedBytesPerSec = if (speedBytesPerSec <= 0.0) instant
            else speedBytesPerSec * 0.7 + instant * 0.3
            lastTime = now
            lastBytes = doneBytes
        }
        val eta = if (totalBytes > 0 && speedBytesPerSec > 0) {
            ((totalBytes - doneBytes) / speedBytesPerSec).toLong().coerceAtLeast(0)
        } else null
        return speedBytesPerSec to eta
    }

    fun formatSpeed(bytesPerSec: Double): String {
        return when {
            bytesPerSec < 1024 -> String.format(Locale.US, "%.0f B/s", bytesPerSec)
            bytesPerSec < 1024 * 1024 -> String.format(Locale.US, "%.1f KB/s", bytesPerSec / 1024.0)
            else -> String.format(Locale.US, "%.1f MB/s", bytesPerSec / 1024.0 / 1024.0)
        }
    }

    /** "16s left" / "1m 05s left" in Yiddish, or empty when unknown. */
    fun formatEta(etaSeconds: Long?): String {
        if (etaSeconds == null) return ""
        return if (etaSeconds < 60) "$etaSeconds סעקונדעס"
        else "${etaSeconds / 60} מינוט ${etaSeconds % 60} סעקונדעס"
    }
}
