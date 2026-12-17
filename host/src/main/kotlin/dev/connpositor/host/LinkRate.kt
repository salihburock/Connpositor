package dev.connpositor.host

/**
 * How much of their full bitrate the video streams use, following the network link to the devices.
 * Video frames that wait in a device's send queue (or are dropped there) mean the link carries less
 * than the encoders make, and every further frame would only add delay: the streams go down to 60 %,
 * at most every [DOWN_EVERY_MS] (an encoder restarts with each change, which costs a full frame).
 * Once frames have gone out promptly for [UP_AFTER_MS] they step back up, a quarter at a time.
 */
class LinkRate(private val clock: () -> Long = System::currentTimeMillis) {
    /** Fraction of each stream's full bitrate to use now (MIN_FACTOR..1). */
    @Volatile var factor = 1.0
        private set
    private var lastChange = Long.MIN_VALUE / 2
    private var lastCongestion = Long.MIN_VALUE / 2

    /**
     * A video frame waited [delayMs] in a device's send queue before going out ([DROPPED]: it was
     * dropped there). Returns true when [factor] changed.
     */
    @Synchronized
    fun frameDelay(delayMs: Long): Boolean {
        val now = clock()
        if (delayMs >= CONGESTED_MS) {
            lastCongestion = now
            if (factor > MIN_FACTOR && now - lastChange >= DOWN_EVERY_MS) {
                factor = (factor * 0.6).coerceAtLeast(MIN_FACTOR)
                lastChange = now
                return true
            }
        } else if (delayMs <= CLEAR_MS && factor < 1.0 && now - lastCongestion >= UP_AFTER_MS && now - lastChange >= UP_AFTER_MS) {
            factor = (factor * 1.25).coerceAtMost(1.0)
            lastChange = now
            return true
        }
        return false
    }

    companion object {
        const val CONGESTED_MS = 200L
        const val CLEAR_MS = 60L
        const val DOWN_EVERY_MS = 1500L
        const val UP_AFTER_MS = 5000L
        const val MIN_FACTOR = 0.1
        const val DROPPED = Long.MAX_VALUE
    }
}
