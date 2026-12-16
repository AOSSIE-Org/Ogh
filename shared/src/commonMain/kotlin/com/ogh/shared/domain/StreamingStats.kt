package com.ogh.shared.domain

/**
 * Real-time streaming statistics displayed on the live dashboard.
 *
 * @property elapsedSeconds Total seconds since stream started.
 * @property currentBitrate Current video bitrate in bits per second.
 */
data class StreamingStats(
    val elapsedSeconds: Long = 0,
    val currentBitrate: Long = 0,
) {
    val formattedTime: String
        get() = formatDuration(elapsedSeconds)

    /** Formatted bitrate as human-readable string. */
    val formattedBitrate: String
        get() = when {
            currentBitrate >= 1_000_000 -> "${currentBitrate / 1_000_000.0}".take(4) + " Mbps"
            currentBitrate >= 1_000 -> "${currentBitrate / 1_000} Kbps"
            else -> "$currentBitrate bps"
        }

    companion object {
        fun formatDuration(elapsedSeconds: Long): String {
            val safeSeconds = elapsedSeconds.coerceAtLeast(0L)
            val hours = safeSeconds / 3600
            val minutes = (safeSeconds % 3600) / 60
            val seconds = safeSeconds % 60
            return if (hours > 0) {
                "${hours.pad()}:${minutes.pad()}:${seconds.pad()}"
            } else {
                "${minutes.pad()}:${seconds.pad()}"
            }
        }

        private fun Long.pad(): String = this.toString().padStart(2, '0')
    }
}
