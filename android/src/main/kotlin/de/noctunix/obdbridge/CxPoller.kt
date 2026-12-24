package de.noctunix.obdbridge

import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap

/** One completed poll attempt, success or failure alike — what [CxPoller.sink] receives, and
 * what [CxRecordingService] turns into a [CxBufferWriter.appendExchange] call. [rawBytes] is
 * [CxCommandResult.rawBytes] verbatim: the complete frame before the prompt on
 * [ObdTransportStatusMessage.OK], or whatever partial bytes had already arrived for a
 * timeout/overflow/disconnect/cancellation, empty for every outcome that never reached the wire
 * at all. [responseText] is the already-decoded companion carried alongside for the live view,
 * which caches text, not bytes — a buffer writer must use [rawBytes], never re-encode this.
 * [oneShot] is `true` for a step that came from [CxPoller.enqueueOneShot] rather than the
 * original plan's recurring steps — carried through to [CxBufferWriter.appendExchange]'s own
 * `oneShot` field and to [ObdEventsApi.onOneShotResult]. */
@Suppress("ArrayInDataClass")
data class CxPollExchange(
    val signalId: String,
    val transport: ObdTransportStatusMessage,
    /** Set only when [transport] is [ObdTransportStatusMessage.OK]. */
    val responseText: String?,
    val rawBytes: ByteArray,
    val requestedAtEpochMs: Long,
    val receivedAtEpochMs: Long,
    val monotonicElapsedNs: Long,
    val durationNs: Long,
    val oneShot: Boolean = false,
)

/**
 * The module-setup commands an adapter is known to hold since its last reset, so a module switch
 * only sends the ones that differ. Commands are compared without whitespace and case, which an
 * ELM327 ignores. `ATSP`, `ATSH`, `ATFCSH`, `ATFCSD` and `ATFCSM` each remember the last value
 * applied. Receive filtering is one family: `ATCRA` rewrites the same filter and mask that
 * `ATCF`/`ATCM` set, so those two are always sent and an `ATCRA` is only known while neither was
 * applied after it. An applied `ATSP` forgets everything else: switching protocol performs a
 * protocol close, and the ELM327 datasheet only promises that headers survive it. Any other
 * command (`ATD`, `ATZ`, `ATCP`, STN filter commands, ...) may reset or change addressing, so
 * applying one forgets everything.
 */
private class AdapterSetupTracker {
    private enum class Family { PROTOCOL, HEADER, RECEIVE_FILTER, FLOW_CONTROL_HEADER, FLOW_CONTROL_DATA, FLOW_CONTROL_MODE }

    private val applied = mutableMapOf<Family, String>()

    fun isApplied(command: String): Boolean {
        val normalized = normalize(command)
        val family = familyOf(normalized) ?: return false
        return applied[family] == normalized
    }

    fun onApplied(command: String) {
        val normalized = normalize(command)
        when (val family = familyOf(normalized)) {
            null -> applied.clear()
            Family.PROTOCOL -> {
                applied.clear()
                applied[family] = normalized
            }
            Family.RECEIVE_FILTER ->
                if (normalized.startsWith("ATCRA")) applied[family] = normalized else applied.remove(family)
            else -> applied[family] = normalized
        }
    }

    fun clear() = applied.clear()

    private fun normalize(command: String) = command.filterNot { it.isWhitespace() }.uppercase()

    private fun familyOf(command: String): Family? = when {
        command.startsWith("ATSP") -> Family.PROTOCOL
        command.startsWith("ATSH") -> Family.HEADER
        command.startsWith("ATFCSH") -> Family.FLOW_CONTROL_HEADER
        command.startsWith("ATFCSD") -> Family.FLOW_CONTROL_DATA
        command.startsWith("ATFCSM") -> Family.FLOW_CONTROL_MODE
        // `ATCFC0`/`ATCFC1` switch flow control on or off, they are not a filter.
        command.startsWith("ATCFC") -> null
        command.startsWith("ATCRA") || command.startsWith("ATCF") || command.startsWith("ATCM") -> Family.RECEIVE_FILTER
        else -> null
    }
}

/**
 * Repeatedly issues every step of a compiled poll plan, respecting each step's own `intervalMs`
 * and the plan's global `maxReadsPerSecond`, and re-running a module's setup via [modules]
 * whenever the step about to run addresses a different module than the last one actually
 * written — an ELM327/STN adapter has exactly one selected module at a time; nothing else here
 * ever switches it back. A switch skips every setup command [AdapterSetupTracker] knows the
 * adapter already holds; anything that may have reset the adapter forgets that knowledge along
 * with the active module. Exactly one poll is ever in flight at a time (a single scheduling loop,
 * not one timer per step), which is what makes the "which module is active" bookkeeping safe
 * without its own lock. [stop] cancels the next scheduled poll and makes any later in-flight
 * result for this instance a no-op.
 *
 * Shared, unmodified, between the live view ([ObdApi.startLive]) and a recording
 * ([CxRecordingService]) — both need the identical compiled-plan-at-a-cadence behavior; only
 * their lifecycle differs (a live poller ends with the Flutter page that started it, a recording
 * poller outlives the whole Flutter engine), which this class has no opinion on at all. The
 * optional [sink]/[onConsecutiveFailuresExceeded]/[onIdleVehicleDetected] parameters exist for
 * the recording's extra requirements (buffering every exchange, ending on a connection that
 * stopped answering, recognizing a parked vehicle) and are simply left `null` by the live view.
 *
 * [enqueueOneShot] additionally lets a caller append plan-shaped, read-once work
 * ([ObdApi.enqueueOneShot] only ever calls this for a recording's poller, never the live view's)
 * that [scheduleNext] runs in any idle time and, while recurring steps keep the bus busy, between
 * recurring reads — a run of at most [MAX_ONE_SHOT_RUN] queued steps, so a recurring step is
 * never delayed by more than that many one-shot reads. An ordinary queued step that needs a
 * module switch waits until the recurring reads on the active module are through, for at most
 * [MAX_RECURRING_RUN] recurring reads; every other queued step runs after the next recurring
 * read.
 *
 * A step with [ObdStepMessage.followUpOf] is never scheduled itself: when the step it names
 * completes with a positive reply ([isPositiveReply]), it is queued as a priority one-shot, which
 * is how an ECU that answers only briefly after a probe gets its further reads within seconds
 * (a follow-up on a module that shuts a gated group waits like every read on it, see
 * [scheduleNext]).
 * A step with [ObdStepMessage.runOnce] is not a recurring entry either: [start] queues it once
 * as a priority one-shot, unless [runOnceLedger] says it was dealt with already. An attempt that
 * ends in a link-level outcome ([NOT_COUNTED_AS_RUN]) keeps it pending on this poller, queued again
 * after the next successful read or a resync, within the ledger's attempt budget. The follow-ups of
 * a run-once probe are tracked the same way.
 */
class CxPoller(
    private val session: CxCommandSession,
    private val clock: CxCommandClock,
    private val modules: Map<String, ObdModuleMessage>,
    /** The vehicle-read deadline for any module whose own [ObdModuleMessage.readDeadlineMs] is
     * `null` — see [readDeadlineMsFor]. */
    private val deadlineMs: Long,
    private val setupDeadlineMs: Long,
    maxReadsPerSecond: Int,
    /** Zero point [CxPollExchange.monotonicElapsedNs] values are relative to — the connection's
     * own `connect()` success instant, shared with [ObdLiveStateMessage.timebaseId] the same way
     * the whole product's monotonic timestamps pair with a `timebaseId`. */
    private val monotonicBaseNs: Long,
    /** Consecutive failed vehicle-read attempts before [onConsecutiveFailuresExceeded] fires —
     * the first failure already triggers [CxCommandSession]'s own resync; this is the budget for
     * a second one right after. [Int.MAX_VALUE] (the default) disables the check outright. */
    private val maxConsecutiveFailures: Int = Int.MAX_VALUE,
    /** What happens once [maxConsecutiveFailures] is reached —
     * [ObdConsecutiveFailuresPolicyMessage.endRecording] (the default) still stops this poller
     * and fires [onConsecutiveFailuresExceeded] as before; [ObdConsecutiveFailuresPolicyMessage.resyncAndContinue]
     * instead fires it without stopping, so polling keeps running through whatever resync
     * [CxCommandSession] already has in progress from the failures that ran the counter up —
     * unless that has now happened [maxResyncCyclesBeforeGivingUp] times in a row with no
     * successful read in between, at which point this cycle also stops the poller, same as
     * [ObdConsecutiveFailuresPolicyMessage.endRecording] does. */
    private val onConsecutiveFailuresPolicy: ObdConsecutiveFailuresPolicyMessage = ObdConsecutiveFailuresPolicyMessage.END_RECORDING,
    /** Under [ObdConsecutiveFailuresPolicyMessage.resyncAndContinue], how many times in a row
     * [maxConsecutiveFailures] is allowed to trip without an intervening successful read before
     * this poller gives up on resync alone and stops itself exactly like
     * [ObdConsecutiveFailuresPolicyMessage.endRecording] would — see [onFailure]. Meaningless
     * under any other policy. [Int.MAX_VALUE] (the default) disables the bound. */
    private val maxResyncCyclesBeforeGivingUp: Int = Int.MAX_VALUE,
    /** Stop and call [onIdleVehicleDetected] once every step has answered `NO DATA` for this
     * long — a parked vehicle whose bus went quiet, not a transport failure.
     * [Long.MAX_VALUE] (the default) disables the check. */
    private val idleVehicleStopAfterMs: Long = Long.MAX_VALUE,
    /** `null` disables the orphan watchdog entirely — a recording has no "is anyone still
     * asking" signal to measure itself against, unlike the live view's [ObdApi.liveState]. */
    private val lastQueryAtMsProvider: (() -> Long?)? = null,
    private val watchdogTimeoutMs: Long = 30_000L,
    private val onOrphaned: (() -> Unit)? = null,
    /** Fires once [maxConsecutiveFailures] is reached, with whether this firing also stopped
     * this poller — always `true` under [ObdConsecutiveFailuresPolicyMessage.endRecording];
     * under [ObdConsecutiveFailuresPolicyMessage.resyncAndContinue], `true` only once
     * [maxResyncCyclesBeforeGivingUp] is hit. The caller's own signal for whether to escalate to
     * a real reconnect, rather than having to read this poller's own stopped state back out
     * separately. */
    private val onConsecutiveFailuresExceeded: ((Boolean) -> Unit)? = null,
    private val onIdleVehicleDetected: (() -> Unit)? = null,
    private val sink: ((CxPollExchange) -> Unit)? = null,
    /** Upper bound on [oneShotQueueDepth] — [enqueueOneShot] rejects a batch outright, queuing
     * none of it, once accepting it would exceed this. */
    private val oneShotQueueCapacity: Int = DEFAULT_ONE_SHOT_QUEUE_CAPACITY,
    /** Once [QUIET_MODULE_NO_DATA_STREAK] recurring reads in a row on one module (or every one of
     * its steps, if it has fewer) answer `NO DATA`, that module's steps are held back for this
     * long, after which a single read probes whether it answers again. An ECU that went to sleep
     * (a parked or charging vehicle) otherwise costs a full adapter timeout per planned step.
     * `0` (the default) disables this, and a module with [ObdModuleMessage.exemptFromQuietBackoff]
     * is never held. */
    private val quietModuleBackoffMs: Long = 0L,
    /** The adapter timing (`ATAT`/`ATST`) the plan's init sequence leaves in place, see
     * [timingAfterInit]; restored when the poller switches from a module whose setup sets its
     * own timing to one whose setup does not. */
    private val timingDefaults: List<String> = timingAfterInit(emptyList()),
    /** What the recording this poller belongs to already did with its [ObdStepMessage.runOnce]
     * steps; the recording hands the same ledger to every poller it starts, which is what makes
     * such a step run once per recording rather than once per connection. */
    private val runOnceLedger: CxRunOnceLedger = CxRunOnceLedger(),
    /** The plan's [ObdPlanMessage.gatedGroups] with what is known about them, see
     * [scheduleNext]; the recording hands the same instance to every poller it starts. */
    gatedGroups: CxGatedGroups = CxGatedGroups(),
) {
    /** [lastRunAtMs] (`-1` until the first run) breaks ties in [scheduleNext] between two due
     * entries whose interval and deadline come out equal, in favour of the one that ran longest
     * ago — without it, whichever entry happens first in [entries] would win every such tie, so a
     * tie that keeps recurring would starve every entry behind it. */
    private class Entry(val step: ObdStepMessage, var nextDueAtMs: Long, var lastRunAtMs: Long = -1L)

    /** A queued one-shot step with the follow-ups to queue once it answers positively. */
    private class QueuedStep(val step: ObdStepMessage, val followUps: List<ObdStepMessage> = emptyList())

    /** The latest *successful* ([ObdTransportStatusMessage.OK]) exchange per signal — kept
     * separate from [latestExchanges] so a single transient transport failure never makes an
     * otherwise-fresh value disappear; [ObdApi.liveState] prefers this map and only falls back to
     * [latestExchanges] for a signal that has never once succeeded. */
    val latestSuccessful = ConcurrentHashMap<String, ObdSignalExchangeMessage>()
    val latestExchanges = ConcurrentHashMap<String, ObdSignalExchangeMessage>()

    /** Minimum spacing enforced between any two issued vehicle reads, regardless of which signal
     * — the plan's rate budget is across the whole plan, not per step. A `maxReadsPerSecond` of
     * `unlimitedMaxReadsPerSecond` (1000) or above is the caller's deliberate "no throttling"
     * sentinel (integer division floors it to exactly 0) and must stay literally unlimited, not
     * be floored to some minimum spacing here -- which also means [recordFailure] and
     * [reportOneShotFailure]'s own pacing of a connection that cannot actually write does not
     * apply under that setting; a caller choosing "unlimited" already accepted that trade-off. */
    private val minGlobalIntervalMs = (1000L / maxReadsPerSecond.coerceAtLeast(1))
    private var lastIssuedAtMs: Long? = null

    /** How long the last vehicle read took, the estimate for what one more read costs. */
    private var lastReadDurationMs = 0L

    private var consecutiveFailures = 0

    /** Consecutive times the [ObdConsecutiveFailuresPolicyMessage.resyncAndContinue] branch of
     * [onFailure] has fired without an intervening successful read — see
     * [maxResyncCyclesBeforeGivingUp]. Reset to `0` everywhere [consecutiveFailures] itself
     * resets on a successful exchange. */
    private var resyncCyclesSinceSuccess = 0
    private val moduleNoDataStreaks = mutableMapOf<String, Int>()
    private val moduleQuietUntilMs = mutableMapOf<String, Long>()
    private val noDataFlags = ConcurrentHashMap<String, Boolean>()
    private var allNoDataSinceMs: Long? = null

    @Volatile
    private var stopped = false

    /** True from the moment [scheduleNext] hands a recurring or one-shot step to [runEntry]/
     * [runOneShot] until that step's own completion path calls back in — the guard behind "exactly
     * one poll in flight". Without it, [enqueueOneShot] arriving mid-read would start the
     * still-due in-flight entry a second time (its `nextDueAtMs` only advances on completion), and
     * every such enqueue would add another parallel chain that can also switch the adapter's
     * module between another chain's setup and its read. */
    private var pollInFlight = false

    /** One-shot reads [scheduleNext] has started since the last recurring read, capped at
     * [MAX_ONE_SHOT_RUN]. Starts exhausted so a due recurring step goes first after [start]. */
    private var oneShotsSinceRecurring = MAX_ONE_SHOT_RUN

    /** Recurring reads [scheduleNext] has started since the last one-shot read, capped at
     * [MAX_RECURRING_RUN]: how long a queued step has been held back for the reads of one
     * module. */
    private var recurringSinceOneShot = 0

    /** True when the alternation in [scheduleNext] last picked shortest-interval-first, so its
     * next slot goes to the most overdue entry. */
    private var overdueSlotNext = false

    /** Riders [scheduleNext] has read since it last gave a slot to the alternation's own choice
     * or found no non-priority entry due: how often in a row a rider went ahead of a due entry
     * of another module. */
    private var ridersSinceLeader = 0

    /** When the first of those [ridersSinceLeader] riders was started. */
    private var ridersSinceMs = 0L

    /** The entries read in the run of recurring reads that is going on: the recurring reads on
     * the active module since the adapter was switched to it or since the poller last had
     * nothing to do. Empty once a read switched to another module or the adapter state was
     * forgotten. */
    private val recurringRun = mutableSetOf<Entry>()
    private var entries: List<Entry> = emptyList()

    /** The follow-up steps of each probe step of the plan, by the probe's `signalId`, in plan
     * order. */
    private var followUpsByProbe: Map<String, List<ObdStepMessage>> = emptyMap()

    /** The `signalId`s of the plan's run-once steps that have follow-ups. */
    private var runOnceProbeIds: Set<String> = emptySet()

    /** Run-once steps (and follow-ups of run-once probes) whose last attempt ended without a
     * counted result and that still have attempts left; queued again by [requeuePendingRunOnce]. */
    private val pendingRunOnce = mutableListOf<ObdStepMessage>()

    /** The one-shot [scheduleNext] handed out that has not completed yet, so [stop] can report it
     * instead of letting its late callback vanish. */
    private var inFlightOneShot: QueuedStep? = null
    private var activeModuleId: String? = null

    /** The setup [activeModuleId] was selected with. [enqueueOneShot] can replace a module's
     * setup while that module is active; its next read then needs the new one first. */
    private var activeModuleSetup: List<String>? = null
    private val adapterSetup = AdapterSetupTracker()

    private val gatedGroupsOfRecording = gatedGroups
    private val gatedGroups: Map<String, GatedGroupState> = gatedGroups.states

    /** What [gatedGroups] mean for a module: the group it belongs to and the groups a read on it
     * shuts. */
    private class Gating(val member: GatedGroupState?, val shuts: List<GatedGroupState>)

    /** [Gating] by module id, filled on demand and dropped whenever [enqueueOneShot] may have
     * changed a module. */
    private val gatingByModule = mutableMapOf<String, Gating>()

    /** Whether any module sets its own timing or a gated group sets one for first reads; until
     * then timing commands are never sent, so a plan without either runs exactly as before. */
    private var timingManaged = modules.values.any(::setsOwnTiming) || this.gatedGroups.values.any { it.firstReadTiming.isNotEmpty() }

    /** The timing commands the adapter is known to hold, `null` when unknown. */
    private var appliedTiming: List<String>? = null
    private var scheduledTask: CxScheduledTask? = null

    /** Steps queued by [enqueueOneShot], read exactly once each, in queue order — never one timer
     * per entry, the same single-scheduling-loop design [scheduleNext] already uses for
     * [entries]. */
    private val oneShotQueue = ArrayDeque<QueuedStep>()

    /** Modules [enqueueOneShot] introduced that were not already part of the original plan (or
     * that override one that was) — consulted by [moduleFor] alongside [modules] itself, which
     * stays whatever [start] was constructed with. */
    private val oneShotModuleOverrides = mutableMapOf<String, ObdModuleMessage>()

    /** Number of steps still waiting in [oneShotQueue] — what [CxRecordingService] reports as
     * [ObdRecordingStateMessage.oneShotQueueDepth]. */
    val oneShotQueueDepth: Int get() = oneShotQueue.size

    /** Begins polling [allSteps], except its follow-up steps, which only run once the step they
     * name answers positively, and its run-once steps, which are queued as priority one-shots in
     * plan order unless [runOnceLedger] already counts them as done. The follow-ups of a done
     * run-once probe that answered positively and have not been dealt with are queued too. Run-once
     * steps are not recurring entries, so they take no part in quiet-module backoff or
     * idle-vehicle detection.
     *
     * Steps sharing one interval start spread across it rather than all at once: a plan with many
     * long-interval steps would otherwise open every connection with one read of each of them
     * back to back. They are spread by module, not one by one, so that the steps of one module
     * are due together and [scheduleNext] reads them in one visit: each module's steps of that
     * interval are cut, in plan order, into chunks of at most [MAX_RECURRING_RUN], and a chunk
     * starts `intervalMs * i / n` after now, `i` being the position of the chunk's first step
     * among the `n` steps of that interval. The first chunk of an interval, and so a step whose
     * interval it shares with no other, is due immediately, and no step starts later than it
     * would if every step had its own position's offset. */
    fun start(allSteps: List<ObdStepMessage>) {
        forgetAdapterState()
        gatedGroupsOfRecording.onPollerStart()
        overdueSlotNext = false
        ridersSinceLeader = 0
        recurringSinceOneShot = 0
        val now = clock.now()
        val (followUps, others) = allSteps.partition { it.followUpOf != null }
        val (runOnce, steps) = others.partition { it.runOnce }
        followUpsByProbe = followUps.groupBy { it.followUpOf.orEmpty() }
        runOnceProbeIds = runOnce.map { it.signalId }.filter { it in followUpsByProbe }.toSet()
        pendingRunOnce.clear()
        val startOffsetsMs = LongArray(steps.size)
        for ((intervalMs, sameInterval) in steps.indices.groupBy { steps[it].intervalMs }) {
            val positions = sameInterval.withIndex().associate { (position, stepIndex) -> stepIndex to position }
            sameInterval.groupBy { steps[it].moduleId }.values
                .flatMap { it.chunked(MAX_RECURRING_RUN) }
                .forEach { chunk ->
                    val offsetMs = intervalMs * positions.getValue(chunk.first()) / sameInterval.size
                    chunk.forEach { startOffsetsMs[it] = offsetMs }
                }
        }
        entries = steps.mapIndexed { index, step -> Entry(step, now + startOffsetsMs[index]) }
        queuePriorityOneShots(runOnce.filter { !runOnceLedger.isDone(it.signalId) }, owesResult = true)
        queuePriorityOneShots(
            runOnce
                .filter { runOnceLedger.isDone(it.signalId) && runOnceLedger.isPositiveProbe(it.signalId) }
                .flatMap { followUpsByProbe[it.signalId].orEmpty() }
                .filter { !runOnceLedger.isDone(it.signalId) },
        )
        scheduleNext()
    }

    fun stop() {
        stopped = true
        forgetAdapterState()
        scheduledTask?.cancel()
        scheduledTask = null
        // A stopped poller never runs anything queued here again — see CxRecordingService's own
        // "queue cleared when the recording ends" requirement. Every step still waiting here was
        // already accepted by a prior enqueueOneShot call, so dropping it silently would break
        // that call's "exactly one result event" contract just as much as never reporting it at
        // all would. The same holds for the one in flight: its late callback returns early on
        // [stopped], so it is reported here, once.
        cancelInFlightOneShot()
        cancelQueuedOneShots()
    }

    /** Appends [steps] to [oneShotQueue], merging [modules] into [oneShotModuleOverrides] first
     * so a step addressing a module this poller does not already know the setup for (or one
     * whose setup the caller wants to override) still resolves via [moduleFor]. A
     * [ObdStepMessage.priority] step goes behind the priority steps already queued but ahead of
     * every other one, so a read that must follow another within seconds does not wait out a
     * long discovery backlog. Rejects the whole batch, queuing none of it, once
     * `oneShotQueue.size + steps.size` would exceed [oneShotQueueCapacity] — never a partial
     * enqueue, never a silent drop. A call after [stop] is also rejected this way: nothing is
     * left running here to ever read it back out. A [ObdStepMessage.followUpOf] step naming a
     * step of [steps] is not queued: it waits for that step's positive reply and does not count
     * against the capacity. */
    fun enqueueOneShot(modules: List<ObdModuleMessage>, steps: List<ObdStepMessage>): ObdOneShotEnqueueResultMessage {
        val (followUps, probes) = steps.partition { it.followUpOf != null }
        if (stopped || oneShotQueue.size + probes.size > oneShotQueueCapacity) {
            return ObdOneShotEnqueueResultMessage.QUEUE_FULL
        }
        modules.forEach { oneShotModuleOverrides[it.moduleId] = it }
        if (modules.isNotEmpty()) gatingByModule.clear()
        if (modules.any(::setsOwnTiming)) timingManaged = true
        fun queued(probe: ObdStepMessage) = QueuedStep(probe, followUps.filter { it.followUpOf == probe.signalId })
        val (priority, ordinary) = probes.partition { it.priority }
        insertPriorityOneShots(priority.map(::queued))
        oneShotQueue.addAll(ordinary.map(::queued))
        // Picks the new work up immediately, in whatever idle time is available right now,
        // rather than waiting for a scheduled wake-up this enqueue happened to arrive before. A
        // poll already in flight picks it up from its own completion instead.
        rescheduleIfIdle()
        return ObdOneShotEnqueueResultMessage.ACCEPTED
    }

    private fun rescheduleIfIdle() {
        if (pollInFlight) return
        scheduledTask?.cancel()
        scheduledTask = null
        scheduleNext()
    }

    private fun insertPriorityOneShots(steps: List<QueuedStep>) {
        val firstOrdinary = oneShotQueue.indexOfFirst { !it.step.priority }
        oneShotQueue.addAll(if (firstOrdinary < 0) oneShotQueue.size else firstOrdinary, steps)
    }

    /** Queues [steps] as priority one-shots, in the given order: the follow-ups of a probe that
     * just answered positively, or the run-once steps of a starting plan. Follow-ups of a plan
     * step already waiting are skipped; steps that [owesResult] — those of a host-enqueued probe
     * and run-once steps — each owe exactly one result, so none is skipped and, if the poller
     * has meanwhile stopped, they are reported as [ObdTransportStatusMessage.CANCELLED]. They
     * are dropped as a batch, each reported the same way, when the queue has no room: there is no
     * call to answer with [ObdOneShotEnqueueResultMessage.QUEUE_FULL] here. Never schedules — the
     * caller does so right after. */
    private fun queuePriorityOneShots(steps: List<ObdStepMessage>, owesResult: Boolean = false) {
        if (stopped) {
            if (owesResult) steps.forEach(::reportCancelled)
            return
        }
        val waiting = steps
            .filter { step ->
                owesResult || oneShotQueue.none { it.step.signalId == step.signalId && it.step.followUpOf == step.followUpOf }
            }
            .map { QueuedStep(it.copy(priority = true)) }
        if (oneShotQueue.size + waiting.size > oneShotQueueCapacity) {
            waiting.forEach { reportCancelled(it.step) }
            return
        }
        insertPriorityOneShots(waiting)
    }

    /** Resolves the follow-ups [enqueueOneShot] accepted together with a probe once that probe
     * is done: queued if [positive], otherwise reported cancelled, since they will never run. */
    private fun settleFollowUps(queued: QueuedStep, positive: Boolean) {
        if (queued.followUps.isEmpty()) return
        if (positive) queuePriorityOneShots(queued.followUps, owesResult = true) else queued.followUps.forEach(::reportCancelled)
    }

    /** Called after a resync attempt (success or failure) — a resync wipes the adapter's module
     * selection (`ATZ` resets the whole adapter), so every poller sharing this connection must
     * forget which module it last addressed and which setup the adapter holds, successful resync
     * or not. */
    fun resetActiveModule() {
        forgetAdapterState()
        if (requeuePendingRunOnce()) rescheduleIfIdle()
    }

    /** Queues the run-once steps that still await a counted result again, ahead of ordinary
     * one-shots; returns whether there were any. Called once the link has proven itself again: a
     * successful read, or a resync. */
    private fun requeuePendingRunOnce(): Boolean {
        if (stopped || pendingRunOnce.isEmpty()) return false
        val steps = pendingRunOnce.toList()
        pendingRunOnce.clear()
        queuePriorityOneShots(steps, owesResult = true)
        return true
    }

    /** A wrongly skipped `ATSH` would send the next read to the wrong ECU, so every path that
     * may have left the adapter in an unknown state forgets both. A run of recurring reads ends
     * with it: there is no active module left to stay on. */
    private fun forgetAdapterState() {
        activeModuleId = null
        activeModuleSetup = null
        recurringRun.clear()
        adapterSetup.clear()
        appliedTiming = null
    }

    /** Why [scheduleNext] chose a recurring entry. */
    private enum class PickRule { PRIORITY, OVERDUE_FIRST, SHORTEST_FIRST, RIDER }

    private class RecurringPick(val entry: Entry, val rule: PickRule)

    /** The one scheduling decision this whole class makes: whether to run a recurring entry, a
     * queued one-shot step, or merely arm a wake-up for whichever of those becomes possible
     * first. Always recomputed from scratch rather than trusting whatever an
     * earlier call decided — the only way [enqueueOneShot] can make freshly queued work run in
     * an idle gap that was already being waited out, and the only way a recurring step that
     * becomes due while a one-shot is running gets picked up the instant that one-shot's own
     * callback calls back in here, rather than only once the one-shot's own, unrelated interval
     * would have fired anyway. The decision is made for the first instant the global rate limit
     * allows a read; before that instant it only arms the wake-up for it.
     *
     * Leaders. An entry is due once its own `nextDueAtMs` and any quiet-module hold have passed.
     * Which due entry is served is decided over all modules. Recurring slots alternate between
     * two rules. Shortest-first: among the due entries the one with the shortest interval runs,
     * and among those the one with the earliest deadline (`nextDueAtMs + intervalMs`). When many
     * long-interval steps are due at once (every step right after [start], or a backlog whose
     * total read time exceeds its interval), running them in release order would hold every
     * short-interval step back for a whole round of them. Overdue-first: an entry that missed a
     * whole interval (`now - nextDueAtMs >= intervalMs`) gets the slot after every shortest-first
     * read, the one due longest first (ties: the one that ran longest ago). A long-interval step
     * that shortest-first alone would starve thus waits for at most about one interval plus a
     * bounded queue of other overdue entries, while short-interval steps keep at least every
     * other of these slots. With no overdue entry the slot is shortest-first again. [start]
     * resets the alternation. A due entry whose step is [ObdStepMessage.priority] preempts both
     * rules, the one latest relative to its interval first (ties: the one that ran longest ago),
     * and leaves the alternation untouched: a long backlog of overdue entries would otherwise
     * delay a core step by a multiple of its interval.
     *
     * Riders. Every module switch costs one BLE round trip per setup command, several times
     * what a read costs, so a visit to a module is used for more than the one entry that caused
     * it. While no priority entry is due and the alternation's choice is not on the active
     * module anyway, the slot goes to a rider instead: an entry of the active module that was
     * not read in this run yet (the recurring reads on that module since the adapter was
     * switched to it or the poller last had nothing to do) and is due or will be within
     * [slackMs], a priority entry first, then the one due earliest. Reading an entry that
     * little early is what keeps the steps of one module together: each is due again one
     * interval after its own read completed, so steps read back to back come due a read
     * duration apart, and the later ones would miss the visit the first one starts. An early
     * read does not move the entry's schedule forward ([advance]). Riders never touch the
     * alternation, and they are bounded three times over. A
     * run takes a rider only while it has fewer than [MAX_RECURRING_RUN] reads, which is also
     * what stops entries from chaining ever further ahead of their due time on an idle bus.
     * While a non-priority entry is due, at most [MAX_RECURRING_RUN]` - 1` riders in a row go
     * ahead of the alternation's choice, whatever modules they are on. And together they hold
     * that choice back by no more than its own [slackMs], one more read counted at the duration
     * of the last: a step may be read up to a tenth of its interval early as a rider, and
     * riders may make its turn that much late, so a step whose slack is shorter than a read is
     * not held back at all. Riders therefore delay a due priority entry by nothing, and the
     * alternation keeps deciding which module is visited.
     *
     * A queued one-shot step runs whenever nothing recurring is to be read, and otherwise after
     * a recurring read: a plan that keeps the bus busy (a long-interval backlog right after a
     * reconnect) would otherwise hold every queued step back until it drains, long past any
     * deadline the caller is waiting with. Only an ordinary one-shot that needs a module switch
     * is held back: while the next recurring read is an entry of the active module not read in
     * this run yet, for at most [MAX_RECURRING_RUN] recurring reads since the last one-shot. A
     * [ObdStepMessage.priority] one-shot (a follow-up, a run-once step) and one for the active
     * module take the slot after every recurring read. The first one-shot may switch module;
     * further queued steps follow it while the queue head addresses the module now active, up
     * to [MAX_ONE_SHOT_RUN] one-shots since the recurring read, always in queue order (see
     * [enqueueOneShot] for where a priority one-shot is queued).
     *
     * Gated groups. The modules of an [ObdGatedGroupMessage] answer only once the modules that
     * shut the group have not been read for [ObdGatedGroupMessage.settleMs], and not at all for
     * [ObdGatedGroupMessage.recoverMs] after the group was shut. All of the above therefore
     * only sees the entries and queued one-shots [gatedOut] lets through. A group has work
     * while one of its entries [isDue] or a one-shot for it is queued. With work, and from
     * `settleMs` before the group has recovered, the modules that shut it are held back, their
     * priority entries, one-shots and follow-ups included; other modules are read on. Once the
     * group is open, its burst has every slot: only its own entries and one-shots are read, a
     * queued one-shot of the group ahead of whatever else is queued, its entries ahead of its
     * ordinary one-shots, and its entries up to settle plus recovery time before they are due,
     * each once: the group cannot be read again any sooner. The burst ends when it has lasted [ObdGatedGroupMessage.maxOpenMs] (a read
     * in flight completes), when the group has had no work for [BURST_LINGER_MS] (long enough
     * for a host to queue the next batch on the last result), or with a read on the group that
     * drew no answer, which also cancels the one-shots queued for that module. Then the
     * recovery time starts and the held modules are read again. If the group answered in the
     * burst, the first read on one of them starts the recovery time anew: that read is what
     * shuts the group on the vehicle. Of several groups with work one in a burst goes first,
     * and a read that shuts a group ends its burst. The first read on each module of a burst
     * is preceded by [ObdGatedGroupMessage.firstReadSetup]. What is known about a group
     * outlives the poller, see [CxGatedGroups]. */
    private fun scheduleNext() {
        if (stopped || pollInFlight) return
        val earliestAllowedMs = lastIssuedAtMs?.let { it + minGlobalIntervalMs } ?: 0L
        val now = clock.now()
        val slotAtMs = maxOf(now, earliestAllowedMs)
        val bursting = updateGatedGroups(now, slotAtMs)
        fun heldUntilMs(entry: Entry) = moduleQuietUntilMs[entry.step.moduleId] ?: 0L
        val due = entries.filter { isDue(it, slotAtMs) && !gatedOut(it.step.moduleId, bursting) }
        if (due.all { it.step.priority }) ridersSinceLeader = 0
        val pick = leader(due, slotAtMs).let { leader ->
            val ridesFirst = leader == null || (leader.rule != PickRule.PRIORITY && leader.entry.step.moduleId != activeModuleId)
            (if (ridesFirst) rider(slotAtMs, heldBack = leader?.entry, bursting) else null) ?: leader
        }
        val queuedHead = oneShotQueue.firstOrNull { !gatedOut(it.step.moduleId, bursting) }
        val head = queuedHead?.step
        if (now < slotAtMs) {
            if (pick != null || head != null) {
                scheduledTask = clock.schedule(slotAtMs - now) { scheduleNext() }
                return
            }
        } else {
            val headOnActiveModule = head != null && head.moduleId == activeModuleId
            val sameModuleRun = oneShotsSinceRecurring < MAX_ONE_SHOT_RUN && headOnActiveModule
            val heldForRun = head != null && !head.priority && !headOnActiveModule &&
                recurringSinceOneShot < MAX_RECURRING_RUN && pick != null && continuesRun(pick.entry)
            // A burst is short: its entries are not left behind a backlog of one-shots.
            val entryFirst = bursting != null && pick != null && head != null && !head.priority
            if (queuedHead != null && !entryFirst && (pick == null || sameModuleRun || (oneShotsSinceRecurring == 0 && !heldForRun))) {
                scheduledTask = null
                pollInFlight = true
                oneShotsSinceRecurring = minOf(oneShotsSinceRecurring + 1, MAX_ONE_SHOT_RUN)
                recurringSinceOneShot = 0
                if (!headOnActiveModule) recurringRun.clear()
                oneShotQueue.remove(queuedHead)
                inFlightOneShot = queuedHead
                runOneShot(queuedHead)
                return
            }
            if (pick != null) {
                scheduledTask = null
                pollInFlight = true
                oneShotsSinceRecurring = 0
                recurringSinceOneShot = minOf(recurringSinceOneShot + 1, MAX_RECURRING_RUN)
                when (pick.rule) {
                    PickRule.PRIORITY -> Unit
                    PickRule.OVERDUE_FIRST -> {
                        overdueSlotNext = false
                        ridersSinceLeader = 0
                    }
                    PickRule.SHORTEST_FIRST -> {
                        overdueSlotNext = true
                        ridersSinceLeader = 0
                    }
                    PickRule.RIDER -> {
                        if (ridersSinceLeader == 0) ridersSinceMs = now
                        ridersSinceLeader++
                    }
                }
                if (pick.entry.step.moduleId != activeModuleId) recurringRun.clear()
                recurringRun.add(pick.entry)
                runEntry(pick.entry)
                return
            }
        }
        recurringRun.clear()
        // An entry that is due but gated out waits for its group, not for its own schedule.
        val entryWakeAtMs = entries
            .filter { !isDue(it, slotAtMs) || !gatedOut(it.step.moduleId, bursting) }
            .minOfOrNull { maxOf(it.nextDueAtMs, earliestAllowedMs, heldUntilMs(it)) }
        val wakeAtMs = listOfNotNull(entryWakeAtMs, gatedGroupWakeMs(now, slotAtMs)).minOrNull() ?: return
        scheduledTask = clock.schedule((wakeAtMs - now).coerceAtLeast(0L)) { scheduleNext() }
    }

    /** Brings [gatedGroups] up to date for a scheduling decision at [atMs], taken at [nowMs], and
     * returns the group whose burst that slot belongs to; `null` if no group is open with work.
     * See [scheduleNext]. */
    private fun updateGatedGroups(nowMs: Long, atMs: Long): GatedGroupState? {
        var continuing: GatedGroupState? = null
        var opening: GatedGroupState? = null
        for (group in gatedGroups.values) {
            val startedAtMs = group.burstStartedAtMs
            if (startedAtMs != null) {
                val spent = nowMs - startedAtMs >= group.config.maxOpenMs
                val idle = !hasWork(group, atMs) && nowMs - group.lastReadEndedAtMs >= BURST_LINGER_MS
                if (spent || idle) group.shut(nowMs)
            }
            val work = hasWork(group, atMs)
            val inBurst = group.burstStartedAtMs != null
            group.holdsShutters = inBurst || (work && atMs >= group.recoveredAtMs - group.config.settleMs)
            if (!work) continue
            if (inBurst) continuing = continuing ?: group else if (atMs >= group.opensAtMs) opening = opening ?: group
        }
        return continuing ?: opening
    }

    /** Whether [entry] may be read at [atMs] as far as its own schedule and the quiet-module
     * hold go. In the burst of its gated group it is also due [GatedGroupState.lookAheadMs]
     * before its time, once per burst: the group cannot be read again any sooner, and steps
     * that come due one after the other would otherwise each wait for a burst of their own. */
    private fun isDue(entry: Entry, atMs: Long): Boolean {
        if ((moduleQuietUntilMs[entry.step.moduleId] ?: 0L) > atMs) return false
        if (entry.nextDueAtMs <= atMs) return true
        if (gatedGroups.isEmpty()) return false
        val group = gatingOf(entry.step.moduleId).member ?: return false
        return group.burstStartedAtMs != null &&
            entry.step.signalId !in group.stepsRead &&
            entry.nextDueAtMs - group.lookAheadMs <= atMs
    }

    /** Whether something waits to be read on [group] at [atMs]: a queued one-shot or an entry
     * that [isDue]. */
    private fun hasWork(group: GatedGroupState, atMs: Long): Boolean =
        oneShotQueue.any { gatingOf(it.step.moduleId).member === group } ||
            entries.any { gatingOf(it.step.moduleId).member === group && isDue(it, atMs) }

    /** Whether a read on [moduleId] has to wait because of [gatedGroups], [bursting] being what
     * [updateGatedGroups] returned for the slot: another group's burst has the slot, the
     * module's own group is not in a burst, or the module would shut a group that holds its
     * shutters back. */
    private fun gatedOut(moduleId: String, bursting: GatedGroupState?): Boolean {
        if (gatedGroups.isEmpty()) return false
        val gating = gatingOf(moduleId)
        if (bursting != null) return gating.member !== bursting
        if (gating.member != null && gating.member.burstStartedAtMs == null) return true
        return gating.shuts.any { it.holdsShutters }
    }

    /** The next instant after [nowMs] at which a gated group changes what [gatedOut] says
     * without a read completing or an entry coming due: its burst is spent or has idled long
     * enough, the modules that shut it start being held, or it opens. `null` if there is none.
     * A group that holds its shutters without any such instant is looked at again after
     * [GATED_RECHECK_MS], so that it can never hold them for good. */
    private fun gatedGroupWakeMs(nowMs: Long, atMs: Long): Long? {
        val instants = gatedGroups.values.flatMap { group ->
            val startedAtMs = group.burstStartedAtMs
            when {
                startedAtMs != null -> listOf(startedAtMs + group.config.maxOpenMs, group.lastReadEndedAtMs + BURST_LINGER_MS)
                hasWork(group, atMs) -> listOf(group.recoveredAtMs - group.config.settleMs, group.opensAtMs)
                else -> emptyList()
            }
        }.filter { it > nowMs }
        return instants.minOrNull() ?: if (gatedGroups.values.any { it.holdsShutters }) nowMs + GATED_RECHECK_MS else null
    }

    /** [moduleId]'s part in [gatedGroups]. Each of the two roles is taken from
     * [oneShotModuleOverrides] and, where the module given there does not state it, from
     * [modules], like [readDeadlineMsFor]: a one-shot batch that addresses a module of the plan
     * again typically repeats its setup only, and a shutting module read as ungated would end a
     * burst. */
    private fun gatingOf(moduleId: String): Gating = gatingByModule.getOrPut(moduleId) {
        val override = oneShotModuleOverrides[moduleId]
        val planned = modules[moduleId]
        val member = (override?.gatedGroupId ?: planned?.gatedGroupId)?.let { gatedGroups[it] }
        val shuts = (override?.shutsGatedGroupIds ?: planned?.shutsGatedGroupIds).orEmpty()
        Gating(member, shuts.mapNotNull { gatedGroups[it] }.filter { it !== member })
    }

    /** Books a vehicle read on [moduleId] issued at [atMs] with [gatedGroups]: it starts or
     * continues the burst of the module's own group, and it shuts every group the module
     * shuts, for the whole recovery time if that group was answered since it was last shut. */
    private fun noteReadIssued(step: ObdStepMessage, atMs: Long, recurring: Boolean) {
        if (gatedGroups.isEmpty()) return
        val gating = gatingOf(step.moduleId)
        for (group in gating.shuts) {
            group.lastShuttingReadAtMs = atMs
            // Only a member of another group's burst can be read while this group is in one.
            if (group.answeredSinceShut || group.burstStartedAtMs != null) {
                group.answeredSinceShut = false
                group.shut(atMs)
            }
        }
        gating.member?.let { group ->
            if (group.burstStartedAtMs == null) group.burstStartedAtMs = atMs
            group.modulesRead.add(step.moduleId)
            if (recurring) group.stepsRead.add(step.signalId)
        }
    }

    /** Books the outcome of a vehicle read on [moduleId] with its gated group: an answer keeps
     * the burst going, anything else shuts the group. The one-shots still queued for that
     * module are then reported [ObdTransportStatusMessage.CANCELLED], with their follow-ups:
     * each would otherwise be tried on its own, one per recovery time, against an ECU that
     * most likely is not there to answer. */
    private fun noteReadCompleted(moduleId: String, answered: Boolean) {
        if (gatedGroups.isEmpty()) return
        val group = gatingOf(moduleId).member ?: return
        val now = clock.now()
        group.lastReadEndedAtMs = now
        group.answeredSinceShut = answered
        if (answered) return
        group.shut(now)
        val (dropped, kept) = oneShotQueue.partition { it.step.moduleId == moduleId }
        if (dropped.isEmpty()) return
        oneShotQueue.clear()
        oneShotQueue.addAll(kept)
        for (queued in dropped) {
            reportCancelled(queued.step)
            queued.followUps.forEach(::reportCancelled)
            if (isTrackedOnce(queued.step)) recordUncountedAttempt(queued.step)
        }
    }

    /** The entry of [due] that is served next when only what is due counts, whichever module it
     * is on, see [scheduleNext]; `null` if nothing is due. */
    private fun leader(due: List<Entry>, atMs: Long): RecurringPick? {
        val priority = due.filter { it.step.priority }
            .maxWithOrNull(compareBy({ (atMs - it.nextDueAtMs).toDouble() / it.step.intervalMs }, { -it.lastRunAtMs }))
        if (priority != null) return RecurringPick(priority, PickRule.PRIORITY)
        val overdue = if (overdueSlotNext) {
            due.filter { atMs - it.nextDueAtMs >= it.step.intervalMs }
                .minWithOrNull(compareBy({ it.nextDueAtMs }, { it.lastRunAtMs }))
        } else {
            null
        }
        if (overdue != null) return RecurringPick(overdue, PickRule.OVERDUE_FIRST)
        return due
            .minWithOrNull(compareBy({ it.step.intervalMs }, { it.nextDueAtMs + it.step.intervalMs }, { it.lastRunAtMs }))
            ?.let { RecurringPick(it, PickRule.SHORTEST_FIRST) }
    }

    /** The entry of the active module that may take the slot at [atMs] without having been
     * chosen by [leader], see [scheduleNext]: ahead of [heldBack], the alternation's choice on
     * another module, or with nothing due at all (`null`). `null` if there is no such entry,
     * one of the bounds on riders is reached or the active module is gated out for
     * [bursting]. */
    private fun rider(atMs: Long, heldBack: Entry?, bursting: GatedGroupState?): RecurringPick? {
        if (recurringRun.isEmpty() || recurringRun.size >= MAX_RECURRING_RUN) return null
        if (activeModuleId?.let { gatedOut(it, bursting) } == true) return null
        if (heldBack != null) {
            if (ridersSinceLeader >= MAX_RECURRING_RUN - 1) return null
            val heldBackMs = if (ridersSinceLeader == 0) 0L else atMs - ridersSinceMs
            if (heldBackMs + maxOf(lastReadDurationMs, minGlobalIntervalMs) > slackMs(heldBack.step)) return null
        }
        val heldUntilMs = moduleQuietUntilMs[activeModuleId] ?: 0L
        return entries
            .filter { continuesRun(it) && maxOf(it.nextDueAtMs - slackMs(it.step), heldUntilMs) <= atMs }
            .minWithOrNull(compareBy({ !it.step.priority }, { it.nextDueAtMs }, { it.lastRunAtMs }))
            ?.let { RecurringPick(it, PickRule.RIDER) }
    }

    /** Whether reading [entry] next keeps the run going: it is on the active module and was not
     * read in this run yet. */
    private fun continuesRun(entry: Entry) =
        recurringRun.isNotEmpty() && entry.step.moduleId == activeModuleId && entry !in recurringRun

    /** Moves [entry] one interval on after an attempt: from now, or from its due time if it was
     * read before that. An entry that keeps riding along early in the runs of a module-mate with
     * a slightly shorter interval would otherwise settle on that shorter interval for good. */
    private fun advance(entry: Entry) {
        entry.nextDueAtMs = maxOf(clock.now(), entry.nextDueAtMs) + entry.step.intervalMs
    }

    private fun runEntry(entry: Entry) {
        if (stopped) return
        val lastQuery = lastQueryAtMsProvider?.invoke()
        if (lastQuery != null && clock.now() - lastQuery > watchdogTimeoutMs) {
            stop()
            onOrphaned?.invoke()
            return
        }
        ensureModuleSelected(entry.step.moduleId) { ok ->
            if (stopped) return@ensureModuleSelected
            if (ok) {
                pollStep(entry)
            } else {
                // A failed module-setup step typically means the adapter is already mid-resync
                // (a `TIMEOUT` requires one) — issuing the read anyway would queue it behind
                // that resync and let it go out *after* `ATZ` resets everything to the default
                // header, i.e. as a functional broadcast to the whole bus, not the physically
                // addressed module this plan compiled. Recording a failure and waiting for the
                // next cycle is the only safe choice here.
                recordFailure(entry, ObdTransportStatusMessage.WRITE_FAILED)
            }
        }
    }

    private fun runOneShot(queued: QueuedStep) {
        if (stopped) return
        val step = queued.step
        ensureModuleSelected(step.moduleId) { ok ->
            if (stopped) return@ensureModuleSelected
            if (ok) pollOneShot(queued) else reportOneShotFailure(queued, ObdTransportStatusMessage.WRITE_FAILED)
        }
    }

    /** [moduleFor]'s module (the given or already-planned one — see [enqueueOneShot]'s own doc
     * comment) is re-selected via [runModuleSetup] only if it is not already the adapter's
     * active module with this very setup, or its gated group's first-read timing has to be
     * applied or taken back; shared by [runEntry] and [runOneShot] since a
     * one-shot step addresses its module exactly like a planned step does and must go through
     * the identical switch-then-run sequence, satisfying "a protocol switch between modules is
     * handled like planned modules" for one-shot steps too. */
    private fun ensureModuleSelected(moduleId: String, onDone: (Boolean) -> Unit) {
        val module = moduleFor(moduleId)
        if (module != null && (activeModuleId != module.moduleId || activeModuleSetup != module.setup || firstReadTimingChanged(module))) {
            runModuleSetup(module) { ok ->
                if (stopped) return@runModuleSetup
                // On failure, `activeModuleId` must not keep its *previous* value either — the
                // adapter is now left half-switched (some of this module's setup commands may
                // already have gone out), so neither the old nor the new module can be assumed
                // selected; the next poll re-sends setup for whatever module it needs next.
                activeModuleId = if (ok) module.moduleId else null
                activeModuleSetup = if (ok) module.setup else null
                onDone(ok)
            }
        } else {
            onDone(true)
        }
    }

    private fun moduleFor(moduleId: String): ObdModuleMessage? = oneShotModuleOverrides[moduleId] ?: modules[moduleId]

    /** The timing commands a read on [module] needs, empty while timing is not managed: its
     * gated group's [ObdGatedGroupMessage.firstReadSetup] for the first read on it in a burst,
     * else its own `ATAT`/`ATST` commands, else [timingDefaults]. */
    private fun wantedTiming(module: ObdModuleMessage): List<String> {
        if (!timingManaged) return emptyList()
        val ownTiming = module.setup.filter(::isAdapterTimingCommand)
        val group = if (gatedGroups.isEmpty()) null else gatingOf(module.moduleId).member
        if (group == null || group.firstReadTiming.isEmpty()) return ownTiming.ifEmpty { timingDefaults }
        if (module.moduleId !in group.modulesRead) return group.firstReadTiming
        // Taking the first-read timing back has to reset what the module itself leaves alone.
        val families = ownTiming.map(::timingFamily)
        return timingDefaults.filterNot { timingFamily(it) in families } + ownTiming
    }

    /** Whether [module], in a gated group with first-read timing, needs other timing than the
     * adapter holds: its first read of a burst, or the read after that. */
    private fun firstReadTimingChanged(module: ObdModuleMessage): Boolean {
        if (gatedGroups.isEmpty() || gatingOf(module.moduleId).member?.firstReadTiming.isNullOrEmpty()) return false
        return wantedTiming(module) != appliedTiming
    }

    /** [deadlineMs], unless [moduleId]'s own [ObdModuleMessage.readDeadlineMs] overrides it for
     * an ECU that genuinely needs longer than the rest of the plan budgets for. Checked on
     * [oneShotModuleOverrides] and [modules] separately, falling back from one to the other,
     * rather than through [moduleFor]'s single "whichever is registered" module: an
     * [enqueueOneShot] call addressing a module the original plan already tuned a deadline for
     * typically does not repeat that tuning (it only has a [ObdModuleMessage] at all because a
     * step addressing an unfamiliar module needs one for its setup) — resolving this from
     * [moduleFor]'s result alone would silently drop the plan's own deadline back to [deadlineMs]
     * the moment any one-shot step first addresses that module. */
    private fun readDeadlineMsFor(moduleId: String): Long =
        oneShotModuleOverrides[moduleId]?.readDeadlineMs
            ?: modules[moduleId]?.readDeadlineMs
            ?: deadlineMs

    /** Sends [module]'s setup commands the adapter does not already hold, then — while
     * [timingManaged] — its [wantedTiming], unless the adapter already holds exactly that.
     * Timing commands are kept out of [AdapterSetupTracker], which would treat them as a
     * possible reset. */
    private fun runModuleSetup(module: ObdModuleMessage, onDone: (Boolean) -> Unit) {
        val addressing = module.setup.filterNot(::isAdapterTimingCommand)
        val wantedTiming = wantedTiming(module)
        val timing = if (wantedTiming.isEmpty() || appliedTiming == wantedTiming) emptyList() else wantedTiming
        fun runTiming(from: Int) {
            if (from == timing.size) {
                if (timing.isNotEmpty()) appliedTiming = timing
                onDone(true)
                return
            }
            session.execute(timing[from], setupDeadlineMs) { result ->
                if (stopped) return@execute
                if (result.outcome == CxCommandOutcome.OK && result.responseText == "OK") {
                    runTiming(from + 1)
                } else {
                    forgetAdapterState()
                    onDone(false)
                }
            }
        }
        fun runNext(from: Int) {
            val index = (from until addressing.size).firstOrNull { !adapterSetup.isApplied(addressing[it]) }
            if (index == null) {
                if (timing.isNotEmpty()) appliedTiming = null
                runTiming(0)
                return
            }
            val command = addressing[index]
            session.execute(command, setupDeadlineMs) { result ->
                if (stopped) return@execute
                if (result.outcome == CxCommandOutcome.OK && result.responseText == "OK") {
                    adapterSetup.onApplied(command)
                    runNext(index + 1)
                } else {
                    forgetAdapterState()
                    onDone(false)
                }
            }
        }
        runNext(0)
    }

    private fun pollStep(entry: Entry) {
        if (stopped) return
        val requestedAtEpochMs = System.currentTimeMillis()
        val startNanos = SystemClock.elapsedRealtimeNanos()
        val issuedAtMs = clock.now()
        lastIssuedAtMs = issuedAtMs
        entry.lastRunAtMs = issuedAtMs
        noteReadIssued(entry.step, issuedAtMs, recurring = true)
        session.execute(entry.step.command, readDeadlineMsFor(entry.step.moduleId)) { result ->
            if (stopped) return@execute
            lastReadDurationMs = clock.now() - issuedAtMs
            val receivedAtEpochMs = System.currentTimeMillis()
            val nowNanos = SystemClock.elapsedRealtimeNanos()
            val monotonicElapsedNs = nowNanos - monotonicBaseNs
            val durationNs = nowNanos - startNanos
            val transport = toTransportStatusMessage(result.outcome)
            val exchange = ObdSignalExchangeMessage(
                signalId = entry.step.signalId,
                transport = transport,
                rawResponseText = result.responseText,
                requestedAtEpochMs = requestedAtEpochMs,
                receivedAtEpochMs = receivedAtEpochMs,
                monotonicElapsedNs = monotonicElapsedNs,
            )
            latestExchanges[entry.step.signalId] = exchange
            // Reported to the sink before any of the bookkeeping below that can itself end the
            // recording (a consecutive-failure or idle-vehicle callback can run synchronously
            // out of `onFailure()`/`updateIdleVehicleTracking()`) — this exact exchange is what
            // caused that outcome, and it must land in the buffer before the writer a reaction to
            // it might close, not after.
            sink?.invoke(
                CxPollExchange(
                    signalId = entry.step.signalId,
                    transport = transport,
                    responseText = result.responseText,
                    rawBytes = result.rawBytes.toByteArray(),
                    requestedAtEpochMs = requestedAtEpochMs,
                    receivedAtEpochMs = receivedAtEpochMs,
                    monotonicElapsedNs = monotonicElapsedNs,
                    durationNs = durationNs,
                ),
            )
            if (transport == ObdTransportStatusMessage.OK) {
                latestSuccessful[entry.step.signalId] = exchange
                consecutiveFailures = 0
                resyncCyclesSinceSuccess = 0
                requeuePendingRunOnce()
                followUpsByProbe[entry.step.signalId]?.let { followUps ->
                    if (isPositiveReply(entry.step, result.responseText)) queuePriorityOneShots(followUps)
                }
                noDataFlags[entry.step.signalId] = (result.responseText == "NO DATA")
                updateQuietModuleTracking(entry.step.moduleId, result.responseText == "NO DATA")
                updateIdleVehicleTracking()
            } else {
                // A TIMEOUT/OVERFLOW here starts `CxCommandSession`'s own quiet-wait-then-resync
                // cycle *immediately* (well before this poller's own next scheduled poll), which
                // ends by wiping the adapter's module selection (`ATZ`...). `activeModuleId` must
                // not keep claiming a module is still selected once that is possible — otherwise
                // the next step addressing the *same* module would skip setup entirely and its
                // already-dispatched read would go out as a bare `22xxxx` under whatever the
                // adapter resets to (`ATSP0` auto-detect, a functional broadcast header), not the
                // physically addressed module this plan compiled.
                forgetAdapterState()
                onFailure()
            }
            noteReadCompleted(entry.step.moduleId, answered = isAnswer(transport, result.responseText))
            advance(entry)
            pollInFlight = false
            if (!stopped) scheduleNext()
        }
    }

    /** Records [transport] as this [entry]'s latest attempt without ever writing to the bus —
     * used when a module-setup failure already makes the vehicle read itself unsafe to send
     * (see [runEntry]'s own doc comment on that case). Still counts as an issued attempt for
     * [lastIssuedAtMs]/[minGlobalIntervalMs] — a connection that cannot actually write (a BLE
     * link stall, a resync it cannot complete) would otherwise let every entry and the whole
     * [oneShotQueue] fail this way back to back, at CPU speed rather than the plan's own read
     * rate, burning the queue's entire backlog before the connection has had any real chance to
     * recover. */
    private fun recordFailure(entry: Entry, transport: ObdTransportStatusMessage) {
        val nowEpochMs = System.currentTimeMillis()
        val monotonicElapsedNs = SystemClock.elapsedRealtimeNanos() - monotonicBaseNs
        lastIssuedAtMs = clock.now()
        latestExchanges[entry.step.signalId] = ObdSignalExchangeMessage(
            signalId = entry.step.signalId,
            transport = transport,
            receivedAtEpochMs = nowEpochMs,
            monotonicElapsedNs = monotonicElapsedNs,
        )
        // Reported before `onFailure()`, the same order `pollStep` uses — a callback it
        // triggers can end the recording (and close its writer) before this exchange would
        // otherwise ever reach it.
        sink?.invoke(
            CxPollExchange(
                signalId = entry.step.signalId,
                transport = transport,
                responseText = null,
                rawBytes = ByteArray(0),
                requestedAtEpochMs = nowEpochMs,
                receivedAtEpochMs = nowEpochMs,
                monotonicElapsedNs = monotonicElapsedNs,
                durationNs = 0L,
            ),
        )
        onFailure()
        advance(entry)
        pollInFlight = false
        if (!stopped) scheduleNext()
    }

    /** [runOneShot]'s counterpart to [pollStep]: issues [step]'s command exactly once —
     * [ObdStepMessage.intervalMs] is never read, there is no `nextDueAtMs` to update, the step
     * is simply gone once this attempt resolves. A one-shot read counts towards
     * [maxConsecutiveFailures] on failure like any other vehicle read (it says exactly as much
     * about whether the connection is still trustworthy), but deliberately never towards
     * [noDataFlags]/[updateIdleVehicleTracking] — "every *planned* signal reads NO DATA" is a
     * statement about a parked vehicle's bus, which an ad hoc one-shot query has no bearing on
     * either way. */
    private fun pollOneShot(queued: QueuedStep) {
        if (stopped) return
        val step = queued.step
        val requestedAtEpochMs = System.currentTimeMillis()
        val startNanos = SystemClock.elapsedRealtimeNanos()
        val issuedAtMs = clock.now()
        lastIssuedAtMs = issuedAtMs
        noteReadIssued(step, issuedAtMs, recurring = false)
        session.execute(step.command, readDeadlineMsFor(step.moduleId)) { result ->
            if (stopped) return@execute
            lastReadDurationMs = clock.now() - issuedAtMs
            inFlightOneShot = null
            val receivedAtEpochMs = System.currentTimeMillis()
            val nowNanos = SystemClock.elapsedRealtimeNanos()
            val monotonicElapsedNs = nowNanos - monotonicBaseNs
            val durationNs = nowNanos - startNanos
            val transport = toTransportStatusMessage(result.outcome)
            if (shownLikePlannedStep(step)) {
                val exchange = ObdSignalExchangeMessage(
                    signalId = step.signalId,
                    transport = transport,
                    rawResponseText = result.responseText,
                    requestedAtEpochMs = requestedAtEpochMs,
                    receivedAtEpochMs = receivedAtEpochMs,
                    monotonicElapsedNs = monotonicElapsedNs,
                )
                latestExchanges[step.signalId] = exchange
                if (transport == ObdTransportStatusMessage.OK) latestSuccessful[step.signalId] = exchange
            }
            // Reported to the sink before the bookkeeping below, the same ordering `pollStep`
            // uses and for the same reason: a reaction to `onFailure()` below can itself end the
            // recording, and this exchange must already be in the buffer by then.
            sink?.invoke(
                CxPollExchange(
                    signalId = step.signalId,
                    transport = transport,
                    responseText = result.responseText,
                    rawBytes = result.rawBytes.toByteArray(),
                    requestedAtEpochMs = requestedAtEpochMs,
                    receivedAtEpochMs = receivedAtEpochMs,
                    monotonicElapsedNs = monotonicElapsedNs,
                    durationNs = durationNs,
                    oneShot = true,
                ),
            )
            if (transport == ObdTransportStatusMessage.OK) {
                consecutiveFailures = 0
                resyncCyclesSinceSuccess = 0
                requeuePendingRunOnce()
            } else {
                // Same reasoning as `pollStep`'s own branch: a resync this failure can trigger
                // wipes the adapter's module selection.
                forgetAdapterState()
                onFailure()
            }
            noteReadCompleted(step.moduleId, answered = isAnswer(transport, result.responseText))
            val positive = transport == ObdTransportStatusMessage.OK && isPositiveReply(step, result.responseText)
            if (isTrackedOnce(step)) {
                if (transport in NOT_COUNTED_AS_RUN) {
                    recordUncountedAttempt(step)
                } else {
                    runOnceLedger.markDone(step.signalId)
                    if (step.runOnce && positive) {
                        runOnceLedger.markPositiveProbe(step.signalId)
                        followUpsByProbe[step.signalId]?.let { queuePriorityOneShots(it) }
                    }
                }
            }
            settleFollowUps(queued, positive)
            pollInFlight = false
            if (!stopped) scheduleNext()
        }
    }

    /** [runOneShot]'s counterpart to [recordFailure] — a one-shot step's module-setup failure,
     * reported the same way: no write to the bus, no `nextDueAtMs` bookkeeping (there is none
     * for a one-shot step), the step is simply gone either way. Paced the same way too — see
     * [recordFailure]'s own doc comment on why this still updates [lastIssuedAtMs]. */
    private fun reportOneShotFailure(queued: QueuedStep, transport: ObdTransportStatusMessage) {
        val step = queued.step
        inFlightOneShot = null
        val nowEpochMs = System.currentTimeMillis()
        val monotonicElapsedNs = SystemClock.elapsedRealtimeNanos() - monotonicBaseNs
        lastIssuedAtMs = clock.now()
        if (shownLikePlannedStep(step)) {
            latestExchanges[step.signalId] = ObdSignalExchangeMessage(
                signalId = step.signalId,
                transport = transport,
                receivedAtEpochMs = nowEpochMs,
                monotonicElapsedNs = monotonicElapsedNs,
            )
        }
        sink?.invoke(
            CxPollExchange(
                signalId = step.signalId,
                transport = transport,
                responseText = null,
                rawBytes = ByteArray(0),
                requestedAtEpochMs = nowEpochMs,
                receivedAtEpochMs = nowEpochMs,
                monotonicElapsedNs = monotonicElapsedNs,
                durationNs = 0L,
                oneShot = true,
            ),
        )
        if (isTrackedOnce(step)) recordUncountedAttempt(step)
        settleFollowUps(queued, positive = false)
        onFailure()
        pollInFlight = false
        if (!stopped) scheduleNext()
    }

    /** Whether [step] is shown by the live view like a planned step although it runs as a
     * one-shot. */
    private fun shownLikePlannedStep(step: ObdStepMessage) = step.followUpOf != null || step.runOnce

    /** Whether [runOnceLedger] tracks [step]: a run-once step, or a follow-up of one. */
    private fun isTrackedOnce(step: ObdStepMessage) = step.runOnce || step.followUpOf?.let { it in runOnceProbeIds } == true

    /** Books an attempt at [step] that ended without a counted result; while the ledger still
     * allows another one, [step] waits for [requeuePendingRunOnce]. */
    private fun recordUncountedAttempt(step: ObdStepMessage) {
        if (runOnceLedger.recordUncountedAttempt(step.signalId)) pendingRunOnce.add(step)
    }

    /** Reports the one-shot [scheduleNext] handed out that never completed as
     * [ObdTransportStatusMessage.CANCELLED], with the follow-ups waiting on it. */
    private fun cancelInFlightOneShot() {
        val queued = inFlightOneShot ?: return
        inFlightOneShot = null
        reportCancelled(queued.step)
        queued.followUps.forEach(::reportCancelled)
        if (isTrackedOnce(queued.step)) runOnceLedger.recordUncountedAttempt(queued.step.signalId)
    }

    /** Reports every step still waiting in [oneShotQueue] as [ObdTransportStatusMessage.CANCELLED]
     * (no raw data, [CxPollExchange.oneShot] `true`) and empties it — called from [stop], the one
     * place that ever discards queued one-shot work outright, so a step [enqueueOneShot] already
     * accepted never simply vanishes regardless of *why* this poller stopped (a caller-requested
     * stop, the recording ending, an idle-vehicle or consecutive-failure callback that itself
     * calls [stop]). The follow-ups waiting on a queued probe are reported too. */
    private fun cancelQueuedOneShots() {
        while (oneShotQueue.isNotEmpty()) {
            val queued = oneShotQueue.removeFirst()
            reportCancelled(queued.step)
            queued.followUps.forEach(::reportCancelled)
        }
    }

    private fun reportCancelled(step: ObdStepMessage) {
        val nowEpochMs = System.currentTimeMillis()
        val monotonicElapsedNs = SystemClock.elapsedRealtimeNanos() - monotonicBaseNs
        sink?.invoke(
            CxPollExchange(
                signalId = step.signalId,
                transport = ObdTransportStatusMessage.CANCELLED,
                responseText = null,
                rawBytes = ByteArray(0),
                requestedAtEpochMs = nowEpochMs,
                receivedAtEpochMs = nowEpochMs,
                monotonicElapsedNs = monotonicElapsedNs,
                durationNs = 0L,
                oneShot = true,
            ),
        )
    }

    /** Common bookkeeping for any non-OK poll attempt, module-setup failure included: counts
     * towards [maxConsecutiveFailures] and, once over it, reports out — the connection itself is
     * left for the caller to tear down or retry, this class only notices. Under
     * [ObdConsecutiveFailuresPolicyMessage.endRecording] that also stops this poller, same as
     * before. Under [ObdConsecutiveFailuresPolicyMessage.resyncAndContinue] the counter merely
     * resets and polling keeps running — [CxCommandSession] already started its own resync off
     * the first of these failures, long before this threshold was even reached — unless that has
     * now happened [maxResyncCyclesBeforeGivingUp] times running with no successful read in
     * between, in which case this cycle also stops the poller before reporting out, same as
     * [ObdConsecutiveFailuresPolicyMessage.endRecording]: resync alone has had its fair chance
     * and a real reconnect is owed instead. */
    private fun onFailure() {
        consecutiveFailures++
        allNoDataSinceMs = null
        if (consecutiveFailures >= maxConsecutiveFailures && !stopped) {
            consecutiveFailures = 0
            if (onConsecutiveFailuresPolicy == ObdConsecutiveFailuresPolicyMessage.RESYNC_AND_CONTINUE) {
                resyncCyclesSinceSuccess++
                val gaveUp = resyncCyclesSinceSuccess >= maxResyncCyclesBeforeGivingUp
                if (gaveUp) {
                    resyncCyclesSinceSuccess = 0
                    stop()
                }
                onConsecutiveFailuresExceeded?.invoke(gaveUp)
            } else {
                stop()
                onConsecutiveFailuresExceeded?.invoke(true)
            }
        }
    }

    private fun updateQuietModuleTracking(moduleId: String, noData: Boolean) {
        if (quietModuleBackoffMs <= 0L || modules[moduleId]?.exemptFromQuietBackoff == true) return
        if (!noData) {
            moduleNoDataStreaks.remove(moduleId)
            moduleQuietUntilMs.remove(moduleId)
            return
        }
        val streak = (moduleNoDataStreaks[moduleId] ?: 0) + 1
        moduleNoDataStreaks[moduleId] = streak
        val moduleStepCount = entries.count { it.step.moduleId == moduleId }
        if (streak >= minOf(QUIET_MODULE_NO_DATA_STREAK, moduleStepCount)) {
            moduleQuietUntilMs[moduleId] = clock.now() + quietModuleBackoffMs
        }
    }

    private fun updateIdleVehicleTracking() {
        val allNoData = entries.isNotEmpty() && entries.all { noDataFlags[it.step.signalId] == true }
        if (!allNoData) {
            allNoDataSinceMs = null
            return
        }
        val since = allNoDataSinceMs
        if (since == null) {
            allNoDataSinceMs = clock.now()
            return
        }
        if (clock.now() - since >= idleVehicleStopAfterMs && !stopped) {
            stop()
            onIdleVehicleDetected?.invoke()
        }
    }

    private fun toTransportStatusMessage(outcome: CxCommandOutcome): ObdTransportStatusMessage = when (outcome) {
        CxCommandOutcome.OK -> ObdTransportStatusMessage.OK
        CxCommandOutcome.TIMEOUT -> ObdTransportStatusMessage.TIMEOUT
        CxCommandOutcome.OVERFLOW -> ObdTransportStatusMessage.OVERFLOW
        CxCommandOutcome.DISCONNECTED -> ObdTransportStatusMessage.DISCONNECTED
        CxCommandOutcome.REJECTED_BY_GUARD -> ObdTransportStatusMessage.REJECTED_BY_GUARD
        CxCommandOutcome.WRITE_FAILED -> ObdTransportStatusMessage.WRITE_FAILED
        CxCommandOutcome.CANCELLED -> ObdTransportStatusMessage.CANCELLED
        // A resync-specific outcome landing here would be a logic error elsewhere (pollStep only
        // ever executes plain vehicle-read steps, never a resync step) — collapsed to the closest
        // honest transport status rather than crashing on an exhaustive `when`.
        CxCommandOutcome.UNEXPECTED_RESPONSE,
        CxCommandOutcome.QUIET_PERIOD_EXPIRED,
        CxCommandOutcome.RESYNC_NOT_CONFIGURED,
        -> ObdTransportStatusMessage.TIMEOUT
    }

    companion object {
        const val DEFAULT_ONE_SHOT_QUEUE_CAPACITY = 4096
        const val QUIET_MODULE_NO_DATA_STREAK = 3

        /** ELM327 power-on defaults: adaptive timing on (`ATAT1`), response timeout `32` hex
         * (about 200 ms). */
        private const val DEFAULT_ADAPTIVE_TIMING = "ATAT1"
        private const val DEFAULT_RESPONSE_TIMEOUT = "ATST32"

        private fun normalized(command: String) = command.filterNot { it.isWhitespace() }.uppercase()

        private fun setsOwnTiming(module: ObdModuleMessage) = module.setup.any(::isAdapterTimingCommand)

        /** `ATAT` or `ATST`, whichever the timing command [command] is. */
        private fun timingFamily(command: String) = normalized(command).take(4)

        /** Whether a completed read drew anything from an ECU, be it a negative response: a
         * line of hex frame bytes, which no adapter message (`NO DATA`, `CAN ERROR`, `?`) is. */
        private fun isAnswer(transport: ObdTransportStatusMessage, responseText: String?) =
            transport == ObdTransportStatusMessage.OK &&
                responseText.orEmpty().lineSequence().map { line -> line.filterNot { it.isWhitespace() } }
                    .any { line -> line.length >= 4 && line.all { it in '0'..'9' || it in 'A'..'F' || it in 'a'..'f' } }

        /** How long a burst on a gated group outlasts its work, see [scheduleNext]. */
        const val BURST_LINGER_MS = 300L

        /** See [gatedGroupWakeMs]. */
        private const val GATED_RECHECK_MS = 1_000L

        /** The adapter timing a reset followed by [init] leaves: [init]'s last `ATAT` and `ATST`,
         * the ELM327 defaults for whichever it does not send. */
        fun timingAfterInit(init: List<String>): List<String> {
            val commands = init.map(::normalized)
            return listOf(
                commands.lastOrNull { it.startsWith("ATAT") } ?: DEFAULT_ADAPTIVE_TIMING,
                commands.lastOrNull { it.startsWith("ATST") } ?: DEFAULT_RESPONSE_TIMEOUT,
            )
        }

        /** Most one-shot reads [scheduleNext] runs back to back while a recurring step is due. */
        const val MAX_ONE_SHOT_RUN = 4

        /** The number of reads up to which a run on one module takes riders, the most recurring
         * reads an ordinary one-shot waits for, and the size of the chunks in which [start]
         * makes the steps of one module due together; one less is the most riders in a row
         * that go ahead of a due entry of another module. See [scheduleNext]. */
        const val MAX_RECURRING_RUN = 8

        /** The slack of a step's schedule is this fraction of its interval. */
        private const val SLACK_INTERVAL_DIVISOR = 10

        /** Upper bound of [slackMs], which a long interval's tenth would exceed. */
        private const val MAX_SLACK_MS = 5_000L

        /** How far [step]'s schedule may give way to the reads of a run, see [scheduleNext]:
         * how long before it is due the step may be read as a rider, and how long riders may
         * hold back its own turn. */
        private fun slackMs(step: ObdStepMessage): Long =
            minOf(step.intervalMs / SLACK_INTERVAL_DIVISOR, MAX_SLACK_MS)

        /** Outcomes of a run-once step that say nothing about the vehicle: the link or the adapter
         * write failed, or the poller stopped. The step does not count as run. */
        internal val NOT_COUNTED_AS_RUN = setOf(
            ObdTransportStatusMessage.DISCONNECTED,
            ObdTransportStatusMessage.WRITE_FAILED,
            ObdTransportStatusMessage.CANCELLED,
        )
    }
}
