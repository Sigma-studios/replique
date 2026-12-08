package eu.sigmadev.replique.backup

/**
 * Counts what a run sends while the phone is on a metered network (mobile
 * data) and says when [limitBytes] is reached. Only bytes sent on mobile data
 * count: a run that starts on Wi-Fi and loses it starts counting then.
 */
class MobileDataCap(private val limitBytes: Long, private val isMetered: () -> Boolean) {
    private var lastSent: Long? = null

    /** Bytes sent on mobile data so far. */
    var sentOnMobile: Long = 0
        private set

    /** [sent] is the run's total so far (see [UploadMeter]); true once the limit is reached. */
    fun reached(sent: Long): Boolean {
        val delta = (sent - (lastSent ?: sent)).coerceAtLeast(0)
        lastSent = sent
        if (isMetered()) sentOnMobile += delta
        return sentOnMobile >= limitBytes
    }
}
