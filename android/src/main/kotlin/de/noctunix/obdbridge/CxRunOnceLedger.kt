package de.noctunix.obdbridge

/**
 * Which [ObdStepMessage.runOnce] steps of one recording have been dealt with, shared by every
 * [CxPoller] the recording starts so that a reconnect does not repeat them. Also covers the
 * follow-ups of a run-once probe, which would otherwise be lost when the link drops between the
 * probe's answer and their reads. Not thread-safe: touched only from the poller's and the
 * service's own thread.
 *
 * @param maxUncountedAttempts How many attempts without a counted result (see
 * [CxPoller.NOT_COUNTED_AS_RUN]) a step gets in total before it is given up on and counts as done.
 */
class CxRunOnceLedger(private val maxUncountedAttempts: Int = MAX_UNCOUNTED_ATTEMPTS) {
    private val done = mutableSetOf<String>()
    private val positiveProbes = mutableSetOf<String>()
    private val uncountedAttempts = mutableMapOf<String, Int>()

    fun isDone(signalId: String): Boolean = signalId in done

    fun markDone(signalId: String) {
        done.add(signalId)
    }

    /** Whether the run-once probe [signalId] got a positive reply, so its follow-ups are owed. */
    fun isPositiveProbe(signalId: String): Boolean = signalId in positiveProbes

    fun markPositiveProbe(signalId: String) {
        positiveProbes.add(signalId)
    }

    /** Records an attempt at [signalId] that ended without a counted result. Returns whether the
     * step may be tried again; once the budget is spent the step counts as done. */
    fun recordUncountedAttempt(signalId: String): Boolean {
        val attempts = (uncountedAttempts[signalId] ?: 0) + 1
        uncountedAttempts[signalId] = attempts
        if (attempts < maxUncountedAttempts) return true
        done.add(signalId)
        return false
    }

    fun clear() {
        done.clear()
        positiveProbes.clear()
        uncountedAttempts.clear()
    }

    companion object {
        const val MAX_UNCOUNTED_ATTEMPTS = 3
    }
}
