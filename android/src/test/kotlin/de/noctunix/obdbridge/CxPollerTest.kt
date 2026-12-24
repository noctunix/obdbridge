package de.noctunix.obdbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.json.JSONObject
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Records every written command and, when a reply is configured for it, feeds it straight back
 * into [session] as a BLE notification — enough to drive a whole module-setup + vehicle-read
 * cycle through [CxPoller] without any real adapter. A command with no configured reply (an
 * absent key, or an explicit `null`) is left to time out against [clock] instead. */
private class ScriptedTransport(private val responseFor: (String) -> String?) : CxCommandTransport {
    lateinit var session: CxCommandSession
    val writes = mutableListOf<String>()

    override fun write(bytes: ByteArray): Boolean {
        val command = String(bytes, Charsets.US_ASCII).removeSuffix("\r")
        writes.add(command)
        val response = responseFor(command) ?: return true
        session.onNotification("$response\r>".toByteArray())
        return true
    }
}

/** Like [ScriptedTransport], but a vehicle-read reply listed in [held] is only delivered once
 * [release] is called — so a test can act while that read is still in flight. */
private class HeldTransport(private val responseFor: (String) -> String?, private val held: Set<String>) : CxCommandTransport {
    lateinit var session: CxCommandSession
    val writes = mutableListOf<String>()
    private val pending = ArrayDeque<String>()

    override fun write(bytes: ByteArray): Boolean {
        val command = String(bytes, Charsets.US_ASCII).removeSuffix("\r")
        writes.add(command)
        val response = responseFor(command) ?: return true
        if (command in held) {
            pending.addLast(response)
        } else {
            session.onNotification("$response\r>".toByteArray())
        }
        return true
    }

    fun release() {
        while (pending.isNotEmpty()) session.onNotification("${pending.removeFirst()}\r>".toByteArray())
    }
}

/** Like [ScriptedTransport], but writes of the commands in [unwritable] fail the way a dead link
 * does, [responseFor] can be swapped mid-test, and [afterWrite] runs once a command was
 * written and answered. */
private class FlakyTransport(var responseFor: (String) -> String?) : CxCommandTransport {
    lateinit var session: CxCommandSession
    val writes = mutableListOf<String>()
    val unwritable = mutableSetOf<String>()
    var afterWrite: (String) -> Unit = {}

    override fun write(bytes: ByteArray): Boolean {
        val command = String(bytes, Charsets.US_ASCII).removeSuffix("\r")
        writes.add(command)
        if (command in unwritable) return false
        responseFor(command)?.let { session.onNotification("$it\r>".toByteArray()) }
        afterWrite(command)
        return true
    }
}

/** Answers every vehicle read only [readDurationMs] of [clock] time after it was written (module
 * setup at once), so each read occupies the bus for a while the way a real one does.
 * [readDurationOf] can give a single read its own duration and [replyOf] its own answer. Keeps
 * the request header the adapter holds, so every read can be checked against the module it was
 * meant for. */
private class DelayedTransport(
    private val clock: FakeClock,
    private val readDurationMs: Long,
    private val readDurationOf: (String) -> Long? = { null },
    private val replyOf: (String) -> String? = { null },
) : CxCommandTransport {
    lateinit var session: CxCommandSession
    val writes = mutableListOf<String>()

    /** Every read with the request header it went out under and the time it was written. */
    val readsUnderHeader = mutableListOf<Triple<String, String?, Long>>()
    private var header: String? = null

    override fun write(bytes: ByteArray): Boolean {
        val command = String(bytes, Charsets.US_ASCII).removeSuffix("\r")
        writes.add(command)
        if (command.startsWith("22")) {
            readsUnderHeader.add(Triple(command, header, clock.now()))
            val reply = replyOf(command) ?: "62${command.drop(2)}00"
            clock.schedule(readDurationOf(command) ?: readDurationMs) { session.onNotification("$reply\r>".toByteArray()) }
        } else {
            if (command.startsWith("ATSH")) header = command.removePrefix("ATSH")
            session.onNotification("OK\r>".toByteArray())
        }
        return true
    }
}

/** Same shape as `CxCommandSessionTest`'s own fake clock: fires whichever still-pending entry is
 * due soonest, not in scheduling order. */
private class FakeClock : CxCommandClock {
    private class Entry(val dueAt: Long, val action: () -> Unit) {
        var cancelled = false
    }

    private val entries = mutableListOf<Entry>()
    private var currentTime = 0L

    override fun now(): Long = currentTime

    override fun schedule(delayMs: Long, action: () -> Unit): CxScheduledTask {
        val entry = Entry(currentTime + delayMs, action)
        entries.add(entry)
        return object : CxScheduledTask {
            override fun cancel() {
                entry.cancelled = true
            }
        }
    }

    /** Moves time forward without firing anything — for a test that needs time to pass while a
     * read is still in flight, before any scheduled entry is due. */
    fun advanceTo(time: Long) {
        check(entries.none { !it.cancelled && it.dueAt < time }) { "an entry is due before $time" }
        currentTime = time
    }

    fun fireNextDue() {
        val entry = entries.filter { !it.cancelled }.minByOrNull { it.dueAt } ?: error("nothing scheduled")
        currentTime = entry.dueAt
        entries.remove(entry)
        entry.action()
    }
}

/** Fires up to [maxSteps] scheduled entries in due order, stopping early once nothing is left
 * scheduled — the poll/resync/quiet-period cycle this drives can in principle run forever (a
 * live/recording poller reschedules itself after every cycle), so every test bounds it rather
 * than draining to exhaustion. */
private fun drive(clock: FakeClock, maxSteps: Int = 50, until: () -> Boolean = { false }) {
    for (i in 0 until maxSteps) {
        if (until()) return
        try {
            clock.fireNextDue()
        } catch (e: IllegalStateException) {
            return
        }
    }
}

private val moduleA = ObdModuleMessage(moduleId = "m1", protocol = 6L, setup = listOf("ATSP6"), exemptFromQuietBackoff = false)
private val moduleB = ObdModuleMessage(moduleId = "m2", protocol = 6L, setup = listOf("ATSP6", "ATSH720"), exemptFromQuietBackoff = false)
private val stepA = ObdStepMessage(signalId = "sigA", moduleId = "m1", command = "222AB8", responseHeader = "77A", intervalMs = 1000L, priority = false, runOnce = false)
private val stepB = ObdStepMessage(signalId = "sigB", moduleId = "m1", command = "222AF7", responseHeader = "77A", intervalMs = 1000L, priority = false, runOnce = false)
private val oneShotStepA = ObdStepMessage(signalId = "oneShotA", moduleId = "m1", command = "222AC0", responseHeader = "77A", intervalMs = 0L, priority = false, runOnce = false)
private val oneShotStepB = ObdStepMessage(signalId = "oneShotB", moduleId = "m2", command = "222AD0", responseHeader = "720", intervalMs = 0L, priority = false, runOnce = false)

private fun longIntervalSteps(count: Int, intervalMs: Long, priority: Boolean = false) = (0 until count).map {
    ObdStepMessage(
        signalId = "long$it",
        moduleId = "m1",
        command = "22%04X".format(0x1000 + it),
        responseHeader = "77A",
        intervalMs = intervalMs,
        priority = priority, runOnce = false,
    )
}

/** The six-command setup an app plan compiles for one module, see `buildModuleSetupCommands`. */
private fun appModule(moduleId: String, requestHeader: String, responseHeader: String) = ObdModuleMessage(
    moduleId = moduleId,
    protocol = 6L,
    setup = listOf("ATSP6", "ATSH$requestHeader", "ATCRA$responseHeader", "ATFCSH$requestHeader", "ATFCSD300000", "ATFCSM1"),
    exemptFromQuietBackoff = false,
)

private fun appModuleSetup(requestHeader: String, responseHeader: String) = appModule("", requestHeader, responseHeader).setup

/** Robolectric is needed because [CxPoller] calls `SystemClock.elapsedRealtimeNanos()`, whose
 * stub in `android.jar` throws "not mocked" on a plain JVM. */
@RunWith(RobolectricTestRunner::class)
class CxPollerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun buildPoller(
        responses: MutableMap<String, String?>,
        clock: FakeClock,
        maxConsecutiveFailures: Int = Int.MAX_VALUE,
        onConsecutiveFailuresPolicy: ObdConsecutiveFailuresPolicyMessage = ObdConsecutiveFailuresPolicyMessage.END_RECORDING,
        maxResyncCyclesBeforeGivingUp: Int = Int.MAX_VALUE,
        idleVehicleStopAfterMs: Long = Long.MAX_VALUE,
        onConsecutiveFailuresExceeded: ((Boolean) -> Unit)? = null,
        onIdleVehicleDetected: (() -> Unit)? = null,
        sink: ((CxPollExchange) -> Unit)? = null,
        oneShotQueueCapacity: Int = CxPoller.DEFAULT_ONE_SHOT_QUEUE_CAPACITY,
        quietModuleBackoffMs: Long = 0L,
        module: ObdModuleMessage = moduleA,
    ): CxPoller {
        val transport = ScriptedTransport { command -> responses[command] }
        val session = CxCommandSession(transport, clock)
        transport.session = session
        return CxPoller(
            session = session,
            clock = clock,
            modules = mapOf("m1" to module),
            deadlineMs = 2000L,
            setupDeadlineMs = 2000L,
            maxReadsPerSecond = 10,
            monotonicBaseNs = 0L,
            maxConsecutiveFailures = maxConsecutiveFailures,
            onConsecutiveFailuresPolicy = onConsecutiveFailuresPolicy,
            maxResyncCyclesBeforeGivingUp = maxResyncCyclesBeforeGivingUp,
            idleVehicleStopAfterMs = idleVehicleStopAfterMs,
            onConsecutiveFailuresExceeded = onConsecutiveFailuresExceeded,
            onIdleVehicleDetected = onIdleVehicleDetected,
            sink = sink,
            oneShotQueueCapacity = oneShotQueueCapacity,
            quietModuleBackoffMs = quietModuleBackoffMs,
        )
    }

    /** Runs [steps] over a [DelayedTransport] taking 100 ms per read until [untilMs], with
     * [oneShots] (and their [oneShotModules]) enqueued right after start, and returns every
     * completed read as its signal id and completion time. */
    private fun readsOverDelayedTransport(
        steps: List<ObdStepMessage>,
        untilMs: Long,
        oneShots: List<ObdStepMessage> = emptyList(),
        oneShotModules: List<ObdModuleMessage> = emptyList(),
        readDurationMs: Long = 100L,
        refillOneShots: Boolean = false,
        maxSteps: Int = 10_000,
    ): List<Pair<String, Long>> {
        val clock = FakeClock()
        val transport = DelayedTransport(clock, readDurationMs = readDurationMs)
        val session = CxCommandSession(transport, clock)
        transport.session = session
        val reads = mutableListOf<Pair<String, Long>>()
        var pollerRef: CxPoller? = null
        val poller = CxPoller(
            session = session,
            clock = clock,
            modules = mapOf("m1" to moduleA),
            deadlineMs = 2000L,
            setupDeadlineMs = 2000L,
            maxReadsPerSecond = 10,
            monotonicBaseNs = 0L,
            sink = {
                reads.add(it.signalId to clock.now())
                if (refillOneShots && it.signalId.startsWith("oneShot")) {
                    pollerRef?.enqueueOneShot(oneShotModules, oneShots.filter { step -> step.signalId == it.signalId })
                }
            },
        )
        pollerRef = poller
        poller.start(steps)
        if (oneShots.isNotEmpty()) poller.enqueueOneShot(oneShotModules, oneShots)
        drive(clock, maxSteps = maxSteps, until = { clock.now() >= untilMs })
        poller.stop()
        return reads
    }

    @Test
    fun runsModuleSetupOnceThenReportsEverySuccessfulExchangeToTheSink() {
        val clock = FakeClock()
        val exchanges = mutableListOf<CxPollExchange>()
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK", "222AB8" to "622AB80005E3")
        val poller = buildPoller(responses, clock, sink = { exchanges.add(it) })

        poller.start(listOf(stepA))

        assertEquals(1, exchanges.size)
        assertEquals("sigA", exchanges.single().signalId)
        assertEquals(ObdTransportStatusMessage.OK, exchanges.single().transport)
        assertEquals("622AB80005E3", exchanges.single().responseText)
    }

    @Test
    fun aFailedExchangeIsReportedToTheSinkTooWithNoResponseText() {
        val clock = FakeClock()
        val exchanges = mutableListOf<CxPollExchange>()
        // ATSP6 succeeds, but the vehicle read itself gets no reply at all -> times out.
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK", "222AB8" to null)
        val poller = buildPoller(responses, clock, sink = { exchanges.add(it) })

        poller.start(listOf(stepA))
        drive(clock, until = { exchanges.isNotEmpty() })

        assertEquals(1, exchanges.size)
        assertEquals(ObdTransportStatusMessage.TIMEOUT, exchanges.single().transport)
        assertEquals(null, exchanges.single().responseText)
    }

    /** Exercises [CxPoller]'s own consecutive-failure counter in isolation, independent of
     * [CxCommandSession]'s resync machinery — no resync sequence is configured here, so the
     * "failure" this drives past the deadline is a queued-command timeout on an already-blocked
     * session, not the "one resync attempt, then the session gives up" path a real adapter
     * would go through. [CxRecordingService] wires both together; this test is only about the
     * counter itself. */
    @Test
    fun consecutiveFailuresAcrossPollsStopThePollerAndFireTheCallbackExactlyOnce() {
        val clock = FakeClock()
        // Every vehicle read times out; module setup always succeeds.
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK", "222AB8" to null)
        var exceededCalls = 0
        val poller = buildPoller(
            responses,
            clock,
            maxConsecutiveFailures = 2,
            onConsecutiveFailuresExceeded = { _ -> exceededCalls++ },
        )

        poller.start(listOf(stepA))
        drive(clock, until = { exceededCalls > 0 })

        assertEquals(1, exceededCalls)
    }

    @Test
    fun oneSuccessfulReadResetsTheConsecutiveFailureCounter() {
        val clock = FakeClock()
        // Every odd vehicle-read attempt times out, every even one succeeds — a real reset
        // test, not merely a run of successes that never gave the counter a chance to climb at
        // all: if a single success did not actually reset it, this alternation would reach the
        // limit (2) within the first few cycles.
        var attempt = 0
        val transport = ScriptedTransport { command ->
            when (command) {
                "ATSP6" -> "OK"
                // A timed-out vehicle read leaves `CxCommandSession` permanently blocked until a
                // resync actually completes (its own documented behavior) — configured below so
                // the alternation can ever reach a second real attempt at all, not because this
                // test cares about resync content itself.
                "ATZ" -> "OK"
                "222AB8" -> {
                    attempt++
                    if (attempt % 2 == 1) null else "OK"
                }
                else -> null
            }
        }
        val session = CxCommandSession(transport, clock)
        transport.session = session
        session.configureResync(listOf(CxResyncStep("ATZ") { true }), 2000L)
        var exceededCalls = 0
        val poller = CxPoller(
            session = session,
            clock = clock,
            modules = mapOf("m1" to moduleA),
            deadlineMs = 2000L,
            setupDeadlineMs = 2000L,
            maxReadsPerSecond = 10,
            monotonicBaseNs = 0L,
            maxConsecutiveFailures = 2,
            onConsecutiveFailuresExceeded = { _ -> exceededCalls++ },
        )

        poller.start(listOf(stepA))
        drive(clock, maxSteps = 200)

        assertEquals("a success in between must reset the counter, not merely delay tripping it", 0, exceededCalls)
        assertTrue("the alternation must actually have run multiple attempts", attempt >= 6)
    }

    @Test
    fun resyncAndContinueFiresTheCallbackWithoutStoppingThePoller() {
        val clock = FakeClock()
        // Every vehicle read times out; module setup always succeeds, so the counter climbs
        // without end once CxCommandSession's own resync is never actually configured here —
        // this test is only about the poller continuing to run past the threshold, the resync
        // sequence itself is CxCommandSession's own concern (see CxPollerTest's other tests).
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK", "222AB8" to null)
        var exceededCalls = 0
        val poller = buildPoller(
            responses,
            clock,
            maxConsecutiveFailures = 2,
            onConsecutiveFailuresPolicy = ObdConsecutiveFailuresPolicyMessage.RESYNC_AND_CONTINUE,
            onConsecutiveFailuresExceeded = { _ -> exceededCalls++ },
        )

        poller.start(listOf(stepA))
        drive(clock, maxSteps = 100, until = { exceededCalls > 0 })

        assertTrue("the threshold must still fire the callback", exceededCalls > 0)
        // A stopped poller rejects every further enqueueOneShot call outright (see
        // `enqueueOneShot`'s own `stopped ||` check) — accepted here is this test's proof that
        // resyncAndContinue never called `stop()` for hitting the budget.
        assertEquals(
            ObdOneShotEnqueueResultMessage.ACCEPTED,
            poller.enqueueOneShot(emptyList(), listOf(oneShotStepA)),
        )
    }

    @Test
    fun resyncAndContinueGivesUpAndStopsAfterTheConfiguredNumberOfCycles() {
        val clock = FakeClock()
        // No resync sequence is configured here, so after the very first vehicle-read timeout
        // `CxCommandSession` stays permanently blocked: every later "failure" is actually a
        // queued command (module setup, then the read) timing out on its own queue deadline,
        // never reaching the transport again — this test is only about the poller's own
        // give-up-after-N-cycles counting, not `CxCommandSession`'s resync mechanics (see
        // `consecutiveFailuresAcrossPollsStopThePollerAndFireTheCallbackExactlyOnce`'s own
        // comment on the same point).
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK", "222AB8" to null)
        var exceededCalls = 0
        var lastFiringStoppedThePoller = false
        val poller = buildPoller(
            responses,
            clock,
            maxConsecutiveFailures = 2,
            onConsecutiveFailuresPolicy = ObdConsecutiveFailuresPolicyMessage.RESYNC_AND_CONTINUE,
            maxResyncCyclesBeforeGivingUp = 2,
            onConsecutiveFailuresExceeded = { stopped ->
                exceededCalls++
                lastFiringStoppedThePoller = stopped
            },
        )

        poller.start(listOf(stepA))
        drive(clock, maxSteps = 200, until = { lastFiringStoppedThePoller })

        assertTrue("the give-up cycle must report that it stopped the poller", lastFiringStoppedThePoller)
        assertEquals("the callback fires once per cycle, including the give-up cycle", 2, exceededCalls)
        // A stopped poller rejects every further enqueueOneShot call outright (see
        // `enqueueOneShot`'s own `stopped ||` check) — confirms the poller is actually stopped,
        // not just that the callback claimed so.
        assertEquals(
            ObdOneShotEnqueueResultMessage.QUEUE_FULL,
            poller.enqueueOneShot(emptyList(), listOf(oneShotStepA)),
        )
    }

    @Test
    fun aSuccessfulReadBetweenResyncCyclesResetsTheGiveUpCounterToo() {
        val clock = FakeClock()
        // Two failures (hits the threshold once), one success, then two more failures (hits it
        // a second time) — with only one hit ever following a success, the give-up bound of 2
        // must never be reached, proving the streak actually resets rather than merely slowing
        // its climb.
        var attempt = 0
        val transport = ScriptedTransport { command ->
            when (command) {
                "ATSP6" -> "OK"
                // A timed-out vehicle read leaves `CxCommandSession` permanently blocked until a
                // resync actually completes (its own documented behavior) — configured so the
                // session can ever dispatch a second real attempt at all, not because this test
                // cares about resync content itself.
                "ATZ" -> "OK"
                "222AB8" -> {
                    attempt++
                    if (attempt == 3) "OK" else null
                }
                else -> null
            }
        }
        val session = CxCommandSession(transport, clock)
        transport.session = session
        session.configureResync(listOf(CxResyncStep("ATZ") { true }), 2000L)
        var exceededCalls = 0
        var lastFiringStoppedThePoller = false
        val poller = CxPoller(
            session = session,
            clock = clock,
            modules = mapOf("m1" to moduleA),
            deadlineMs = 2000L,
            setupDeadlineMs = 2000L,
            maxReadsPerSecond = 10,
            monotonicBaseNs = 0L,
            maxConsecutiveFailures = 2,
            onConsecutiveFailuresPolicy = ObdConsecutiveFailuresPolicyMessage.RESYNC_AND_CONTINUE,
            maxResyncCyclesBeforeGivingUp = 2,
            onConsecutiveFailuresExceeded = { stopped ->
                exceededCalls++
                lastFiringStoppedThePoller = stopped
            },
        )

        poller.start(listOf(stepA))
        drive(clock, maxSteps = 200, until = { exceededCalls >= 2 })

        assertEquals("both threshold hits must still fire", 2, exceededCalls)
        assertTrue("a success must actually have run between the two hits", attempt >= 5)
        assertFalse(
            "a success between the two hits must reset the give-up streak",
            lastFiringStoppedThePoller,
        )
        // A stopped poller rejects every further enqueueOneShot call outright — accepted here
        // is this test's own proof that the poller is genuinely still running, not just that the
        // callback's own argument claimed so.
        assertEquals(
            ObdOneShotEnqueueResultMessage.ACCEPTED,
            poller.enqueueOneShot(emptyList(), listOf(oneShotStepA)),
        )
    }

    @Test
    fun allStepsAnsweringNoDataForTheConfiguredDurationFiresIdleVehicleDetected() {
        val clock = FakeClock()
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK", "222AB8" to "NO DATA", "222AF7" to "NO DATA")
        var idleCalls = 0
        val poller = buildPoller(
            responses,
            clock,
            idleVehicleStopAfterMs = 5000L,
            onIdleVehicleDetected = { idleCalls++ },
        )

        poller.start(listOf(stepA, stepB))
        drive(clock, maxSteps = 200, until = { idleCalls > 0 })

        assertEquals(1, idleCalls)
    }

    private fun readsPerStepWhileSilent(module: ObdModuleMessage, untilMs: Long): Map<String, Int> {
        val steps = longIntervalSteps(4, 30_000L)
        val clock = FakeClock()
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK")
        steps.forEach { responses[it.command] = "NO DATA" }
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = buildPoller(
            responses,
            clock,
            sink = { exchanges.add(it) },
            quietModuleBackoffMs = 120_000L,
            module = module,
        )

        poller.start(steps)
        drive(clock, maxSteps = 2_000, until = { clock.now() >= untilMs })

        return exchanges.groupingBy { it.signalId }.eachCount()
    }

    @Test
    fun anExemptModuleKeepsItsCadenceWhileAnotherIsHeldBackForTheSameNoData() {
        val held = readsPerStepWhileSilent(moduleA, untilMs = 600_000L)
        val exempt = readsPerStepWhileSilent(moduleA.copy(exemptFromQuietBackoff = true), untilMs = 600_000L)

        assertTrue("a plain module is held, got $held", held.values.all { it <= 6 })
        assertTrue("an exempt module runs every 30 s, got $exempt", exempt.size == 4 && exempt.values.all { it >= 19 })
    }

    @Test
    fun anExemptModulesNoDataStillCountsForTheIdleVehicleStop() {
        val clock = FakeClock()
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK", "222AB8" to "NO DATA", "222AF7" to "NO DATA")
        var idleCalls = 0
        val poller = buildPoller(
            responses,
            clock,
            idleVehicleStopAfterMs = 5000L,
            quietModuleBackoffMs = 60_000L,
            onIdleVehicleDetected = { idleCalls++ },
            module = moduleA.copy(exemptFromQuietBackoff = true),
        )

        poller.start(listOf(stepA, stepB))
        drive(clock, maxSteps = 200, until = { idleCalls > 0 })

        assertEquals(1, idleCalls)
    }

    @Test
    fun aSingleRealValueAmongNoDataAnswersNeverCountsAsIdle() {
        val clock = FakeClock()
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK", "222AB8" to "NO DATA", "222AF7" to "622AF700")
        var idleCalls = 0
        val poller = buildPoller(
            responses,
            clock,
            idleVehicleStopAfterMs = 1000L,
            onIdleVehicleDetected = { idleCalls++ },
        )

        poller.start(listOf(stepA, stepB))
        drive(clock, maxSteps = 100)

        assertEquals("sigB answers real data every cycle, so the vehicle is never all-NO-DATA", 0, idleCalls)
    }

    @Test
    fun enqueueingWhileARecurringReadIsInFlightNeverStartsASecondPoll() {
        val clock = FakeClock()
        val responses = mapOf("ATSP6" to "OK", "222AB8" to "622AB80005E3", "222AC0" to "622AC0FF")
        val transport = HeldTransport({ responses[it] }, held = setOf("222AB8"))
        val session = CxCommandSession(transport, clock)
        transport.session = session
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = CxPoller(
            session = session,
            clock = clock,
            modules = mapOf("m1" to moduleA),
            deadlineMs = 2000L,
            setupDeadlineMs = 2000L,
            maxReadsPerSecond = 10,
            monotonicBaseNs = 0L,
            sink = { exchanges.add(it) },
        )

        poller.start(listOf(stepA))
        // stepA's read is written and still waiting for its reply, past the global rate-limit
        // spacing — the way a real read takes longer than `1000 / maxReadsPerSecond`.
        clock.advanceTo(300L)
        poller.enqueueOneShot(emptyList(), listOf(oneShotStepA))
        poller.enqueueOneShot(emptyList(), listOf(oneShotStepA.copy(signalId = "oneShotA2")))
        transport.release()
        drive(clock, maxSteps = 20, until = { exchanges.size >= 3 || clock.now() >= 900L })

        assertEquals(
            "one recurring read per interval, however many batches arrived while it was in flight",
            1,
            transport.writes.count { it == "222AB8" },
        )
        assertEquals(listOf("sigA", "oneShotA", "oneShotA2"), exchanges.map { it.signalId })
    }

    @Test
    fun aModuleAnsweringOnlyNoDataIsHeldBackAndProbedOncePerBackoff() {
        val clock = FakeClock()
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK", "222AB8" to "NO DATA", "222AF7" to "NO DATA")
        val readAt = mutableListOf<Long>()
        val poller = buildPoller(responses, clock, sink = { readAt.add(clock.now()) }, quietModuleBackoffMs = 60_000L)

        poller.start(listOf(stepA, stepB))
        drive(clock, maxSteps = 200, until = { readAt.size >= 8 })

        // With only two steps, both answering NO DATA once already makes the module quiet; from
        // then on a single probe per backoff instead of both steps every second. stepB shares
        // stepA's module and interval, so it starts with it and is read right behind it.
        assertEquals(listOf(0L, 100L, 60_100L, 120_100L, 180_100L, 240_100L, 300_100L, 360_100L), readAt)
    }

    @Test
    fun aSilentModuleIsHeldAfterThreeNoDataReadsOfOneVisitNotAfterAllItsSteps() {
        val steps = longIntervalSteps(5, 30_000L)
        val clock = FakeClock()
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK")
        steps.forEach { responses[it.command] = "NO DATA" }
        val readAt = mutableListOf<Long>()
        val poller = buildPoller(responses, clock, sink = { readAt.add(clock.now()) }, quietModuleBackoffMs = 120_000L)

        poller.start(steps)
        drive(clock, maxSteps = 200, until = { readAt.size >= 5 })

        assertEquals(listOf(0L, 100L, 200L, 120_200L, 240_200L), readAt)
    }

    @Test
    fun aQuietModuleResumesItsNormalScheduleOnceItAnswersAgain() {
        val clock = FakeClock()
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK", "222AB8" to "NO DATA", "222AF7" to "NO DATA")
        val readAt = mutableListOf<Long>()
        val poller = buildPoller(responses, clock, sink = { readAt.add(clock.now()) }, quietModuleBackoffMs = 60_000L)

        poller.start(listOf(stepA, stepB))
        drive(clock, until = { readAt.size >= 3 })
        val quietSince = clock.now()

        responses["222AB8"] = "622AB80005E3"
        responses["222AF7"] = "622AF700"
        drive(clock, maxSteps = 400, until = { clock.now() >= quietSince + 120_000L })

        val afterQuiet = readAt.drop(3)
        assertEquals("nothing runs until the backoff ends", quietSince + 60_000L, afterQuiet.first())
        assertTrue(
            "both steps must be back on their 1 s interval after the probe, got ${afterQuiet.size} reads",
            afterQuiet.size >= 100,
        )
    }

    @Test
    fun anAnswerOnTheSameModuleBreaksTheNoDataStreak() {
        val clock = FakeClock()
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK", "222AB8" to "NO DATA", "222AF7" to "622AF700")
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = buildPoller(responses, clock, sink = { exchanges.add(it) }, quietModuleBackoffMs = 60_000L)

        poller.start(listOf(stepA, stepB))
        drive(clock, maxSteps = 400, until = { clock.now() >= 30_000L })

        assertTrue("sigB keeps answering, so the module never goes quiet", exchanges.count { it.signalId == "sigA" } >= 25)
    }

    @Test
    fun noDataNeverHoldsAModuleBackWhenTheBackoffIsDisabled() {
        val clock = FakeClock()
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK", "222AB8" to "NO DATA", "222AF7" to "NO DATA")
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = buildPoller(responses, clock, sink = { exchanges.add(it) })

        poller.start(listOf(stepA, stepB))
        drive(clock, maxSteps = 400, until = { clock.now() >= 30_000L })

        assertTrue(exchanges.size >= 50)
    }

    @Test
    fun aQueuedOneShotRunsWhileTheOnlyRecurringModuleIsQuiet() {
        val clock = FakeClock()
        val responses = mutableMapOf<String, String?>(
            "ATSP6" to "OK",
            "222AB8" to "NO DATA",
            "222AF7" to "NO DATA",
            "222AC0" to "622AC0FF",
        )
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = buildPoller(responses, clock, sink = { exchanges.add(it) }, quietModuleBackoffMs = 60_000L)

        poller.start(listOf(stepA, stepB))
        drive(clock, until = { exchanges.size >= 3 })
        val quietSince = clock.now()
        poller.enqueueOneShot(emptyList(), listOf(oneShotStepA))
        drive(clock, maxSteps = 5, until = { exchanges.size > 3 })

        assertEquals("oneShotA", exchanges.last().signalId)
        assertTrue("the one-shot must not wait out the quiet module's backoff", clock.now() < quietSince + 1_000L)
    }

    @Test
    fun stoppingBeforeTheNextScheduledPollPreventsItFromEverRunning() {
        val clock = FakeClock()
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK", "222AB8" to "OK")
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = buildPoller(responses, clock, sink = { exchanges.add(it) })

        poller.start(listOf(stepA))
        // The first cycle already resolved synchronously (the scripted transport replies
        // in-line) — this is the one real exchange this test expects.
        assertEquals(1, exchanges.size)

        poller.stop()
        // The next poll cycle (one interval later) is cancelled scheduled work, not yet fired;
        // draining every remaining scheduled task must not produce a second exchange.
        drive(clock, maxSteps = 50)

        assertEquals("stop() must prevent every later poll, not just pause it", 1, exchanges.size)
    }

    @Test
    fun aQueuedOneShotStepRunsOnceInTheIdleGapWithoutDelayingTheNextRecurringPoll() {
        val clock = FakeClock()
        val responses = mutableMapOf<String, String?>(
            "ATSP6" to "OK",
            "222AB8" to "622AB80005E3",
            "222AC0" to "622AC0FF",
        )
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = buildPoller(responses, clock, sink = { exchanges.add(it) })

        poller.start(listOf(stepA))
        // The first stepA cycle resolves synchronously; stepA is next due at t=1000.
        assertEquals(1, exchanges.size)

        val result = poller.enqueueOneShot(emptyList(), listOf(oneShotStepA))
        assertEquals(ObdOneShotEnqueueResultMessage.ACCEPTED, result)

        drive(clock, until = { exchanges.size >= 2 })
        assertEquals(2, exchanges.size)
        val oneShotExchange = exchanges[1]
        assertEquals("oneShotA", oneShotExchange.signalId)
        assertTrue(oneShotExchange.oneShot)
        assertEquals(ObdTransportStatusMessage.OK, oneShotExchange.transport)
        assertEquals(0, poller.oneShotQueueDepth)

        drive(clock, maxSteps = 50, until = { exchanges.size >= 3 })
        assertEquals("the recurring stepA cycle must still run at its own due time", 3, exchanges.size)
        val secondStepA = exchanges[2]
        assertEquals("sigA", secondStepA.signalId)
        assertFalse(secondStepA.oneShot)
    }

    @Test
    fun aOneShotStepAddressingADifferentModuleRunsThatModulesSetupFirst() {
        val clock = FakeClock()
        val responses = mutableMapOf<String, String?>(
            "ATSP6" to "OK",
            "ATSH720" to "OK",
            "222AB8" to "622AB80005E3",
            "222AD0" to "622AD0FF",
        )
        val writes = mutableListOf<String>()
        val transport = ScriptedTransport { command ->
            writes.add(command)
            responses[command]
        }
        val session = CxCommandSession(transport, clock)
        transport.session = session
        val poller = CxPoller(
            session = session,
            clock = clock,
            modules = mapOf("m1" to moduleA),
            deadlineMs = 2000L,
            setupDeadlineMs = 2000L,
            maxReadsPerSecond = 10,
            monotonicBaseNs = 0L,
        )

        poller.start(listOf(stepA))
        val result = poller.enqueueOneShot(listOf(moduleB), listOf(oneShotStepB))
        assertEquals(ObdOneShotEnqueueResultMessage.ACCEPTED, result)
        drive(clock, until = { writes.contains("222AD0") })

        assertTrue("moduleB's setup must run before its one-shot step", writes.containsAll(listOf("ATSH720", "222AD0")))
        assertTrue("ATSH720 must precede the step it sets up for", writes.indexOf("ATSH720") < writes.indexOf("222AD0"))
    }

    /** Reproduces the field reports behind the writeFailed floods: once a module needs its setup
     * re-run and the transport cannot actually write (a real adapter would be this unwritable
     * for as long as a BLE link drop or a stuck GATT queue lasts), [CxPoller] must not drain the
     * *entire* one-shot backlog as instant failures in one synchronous call — that is CPU time,
     * not time actually spent waiting on anything, and it burns through recording time the
     * connection could otherwise use once it is actually writable again. */
    @Test
    fun aPersistentWriteFailureMustNotDrainTheWholeOneShotQueueInOneSynchronousBurst() {
        val clock = FakeClock()
        val transport = object : CxCommandTransport {
            override fun write(bytes: ByteArray): Boolean = false
        }
        val session = CxCommandSession(transport, clock)
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = CxPoller(
            session = session,
            clock = clock,
            modules = mapOf("m1" to moduleA),
            deadlineMs = 2000L,
            setupDeadlineMs = 2000L,
            maxReadsPerSecond = 10,
            monotonicBaseNs = 0L,
            sink = { exchanges.add(it) },
        )
        poller.start(emptyList())
        val batch = (0 until 1000).map { oneShotStepA.copy(signalId = "s$it") }

        poller.enqueueOneShot(emptyList(), batch)

        assertTrue(
            "a persistently unwritable connection must not fail the whole queue before any " +
                "time passes to let the connection actually recover, got ${exchanges.size} of " +
                "${batch.size} resolved at clock time ${clock.now()}",
            exchanges.size < batch.size,
        )
    }

    @Test
    fun aModulesOwnReadDeadlineOverridesThePlanDefaultForASlowEcu() {
        val clock = FakeClock()
        val slowModule = moduleA.copy(readDeadlineMs = 8000L)
        val transport = object : CxCommandTransport {
            lateinit var session: CxCommandSession

            override fun write(bytes: ByteArray): Boolean {
                val command = String(bytes, Charsets.US_ASCII).removeSuffix("\r")
                when (command) {
                    "ATSP6" -> session.onNotification("OK\r>".toByteArray())
                    // Answers only after the plan's own 2 s default has already elapsed, but
                    // within this module's own 8 s override -- an ECU repeatedly extending
                    // P2* with NRC 0x78 (responsePending), modelled here as a plain late reply.
                    "222AB8" -> clock.schedule(5000L) {
                        session.onNotification("622AB80005E3\r>".toByteArray())
                    }
                }
                return true
            }
        }
        val session = CxCommandSession(transport, clock)
        transport.session = session
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = CxPoller(
            session = session,
            clock = clock,
            modules = mapOf("m1" to slowModule),
            deadlineMs = 2000L,
            setupDeadlineMs = 2000L,
            maxReadsPerSecond = 10,
            monotonicBaseNs = 0L,
            sink = { exchanges.add(it) },
        )

        poller.start(listOf(stepA))
        drive(clock, maxSteps = 50, until = { exchanges.isNotEmpty() })

        assertEquals(1, exchanges.size)
        assertEquals(
            "the module's own longer deadline must let a reply later than the plan default through",
            ObdTransportStatusMessage.OK,
            exchanges.single().transport,
        )
    }

    @Test
    fun aOneShotStepReenqueuingAPlanModuleWithoutRepeatingItsReadDeadlineKeepsThePlansOwnValue() {
        val clock = FakeClock()
        val slowModule = moduleA.copy(readDeadlineMs = 8000L)
        // The caller enqueueing oneShotStepA addresses "m1" again with a fresh ObdModuleMessage
        // that never repeats readDeadlineMs -- exactly what happens when a generic caller builds
        // one from scratch for a module it already knows the setup for, like
        // `BridgeReadExecutor._toBridgeModule` does for every one-shot read.
        val oneShotModuleOverride = ObdModuleMessage(moduleId = "m1", protocol = 6L, setup = listOf("ATSP6"), exemptFromQuietBackoff = false)
        val transport = object : CxCommandTransport {
            lateinit var session: CxCommandSession

            override fun write(bytes: ByteArray): Boolean {
                val command = String(bytes, Charsets.US_ASCII).removeSuffix("\r")
                when (command) {
                    "ATSP6" -> session.onNotification("OK\r>".toByteArray())
                    "222AC0" -> clock.schedule(5000L) {
                        session.onNotification("622AC0FF\r>".toByteArray())
                    }
                }
                return true
            }
        }
        val session = CxCommandSession(transport, clock)
        transport.session = session
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = CxPoller(
            session = session,
            clock = clock,
            modules = mapOf("m1" to slowModule),
            deadlineMs = 2000L,
            setupDeadlineMs = 2000L,
            maxReadsPerSecond = 10,
            monotonicBaseNs = 0L,
            sink = { exchanges.add(it) },
        )

        poller.start(emptyList())
        poller.enqueueOneShot(listOf(oneShotModuleOverride), listOf(oneShotStepA))
        drive(clock, maxSteps = 50, until = { exchanges.isNotEmpty() })

        assertEquals(1, exchanges.size)
        assertEquals(
            "re-registering m1's setup without repeating readDeadlineMs must not lose it",
            ObdTransportStatusMessage.OK,
            exchanges.single().transport,
        )
    }

    @Test
    fun aOneShotStepWhoseModuleSetupFailsStillReportsExactlyOneResult() {
        val clock = FakeClock()
        val responses = mutableMapOf<String, String?>(
            "ATSP6" to "OK",
            // moduleB's own setup command never answers — the one-shot step addressing it must
            // not simply vanish just because the setup it needed never completed.
            "ATSH720" to null,
            "222AB8" to "622AB80005E3",
        )
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = buildPoller(responses, clock, sink = { exchanges.add(it) })

        poller.start(listOf(stepA))
        assertEquals(1, exchanges.size)

        val result = poller.enqueueOneShot(listOf(moduleB), listOf(oneShotStepB))
        assertEquals(ObdOneShotEnqueueResultMessage.ACCEPTED, result)
        drive(clock, maxSteps = 100, until = { exchanges.size >= 2 })

        assertEquals(2, exchanges.size)
        val failed = exchanges[1]
        assertEquals("oneShotB", failed.signalId)
        assertTrue(failed.oneShot)
        assertEquals(ObdTransportStatusMessage.WRITE_FAILED, failed.transport)
        assertEquals(null, failed.responseText)
        assertEquals(0, poller.oneShotQueueDepth)
    }

    @Test
    fun enqueueOneShotRejectsTheWholeBatchOnceItWouldExceedCapacity() {
        val clock = FakeClock()
        // stepA's own cycle issues at t=0 and sets the global rate-limit floor to t=100 — the
        // window this test relies on so that the batch below sits in the queue unexamined,
        // rather than one entry being dispatched (and dequeued) the instant it is enqueued.
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK", "222AB8" to "OK")
        val poller = buildPoller(responses, clock, oneShotQueueCapacity = 2)
        poller.start(listOf(stepA))

        val first = poller.enqueueOneShot(emptyList(), listOf(oneShotStepA, oneShotStepA))
        assertEquals(ObdOneShotEnqueueResultMessage.ACCEPTED, first)
        assertEquals(2, poller.oneShotQueueDepth)

        val second = poller.enqueueOneShot(emptyList(), listOf(oneShotStepA))
        assertEquals(
            "a batch that would exceed capacity must be rejected whole, not partially queued",
            ObdOneShotEnqueueResultMessage.QUEUE_FULL,
            second,
        )
        assertEquals(2, poller.oneShotQueueDepth)
    }

    @Test
    fun stoppingThePollerReportsEveryQueuedOneShotStepAsCancelledRatherThanDroppingIt() {
        val clock = FakeClock()
        // Same rate-limit window as above, so the queued one-shot below is still sitting
        // unexamined in the queue when `stop()` runs, not already dispatched.
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK", "222AB8" to "OK", "222AC0" to "OK")
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = buildPoller(responses, clock, sink = { exchanges.add(it) })
        poller.start(listOf(stepA))

        poller.enqueueOneShot(emptyList(), listOf(oneShotStepA))
        assertEquals(1, poller.oneShotQueueDepth)

        poller.stop()

        assertEquals(0, poller.oneShotQueueDepth)
        assertEquals(
            "a stopped poller must never run work left in the one-shot queue — the only " +
                "other exchange here is stepA's own synchronous first cycle",
            2,
            exchanges.size,
        )
        val cancelled = exchanges[1]
        assertEquals("oneShotA", cancelled.signalId)
        assertTrue(cancelled.oneShot)
        assertEquals(ObdTransportStatusMessage.CANCELLED, cancelled.transport)
        assertEquals(null, cancelled.responseText)
        assertEquals(0, cancelled.rawBytes.size)
        assertEquals(
            ObdOneShotEnqueueResultMessage.QUEUE_FULL,
            poller.enqueueOneShot(emptyList(), listOf(oneShotStepA)),
        )
    }

    @Test
    fun aShortIntervalStepKeepsItsCadenceWhileManyLongIntervalStepsAreDueAtStart() {
        // stepA (1 s) listed after 50 steps at 60 s.
        val reads = readsOverDelayedTransport(longIntervalSteps(50, intervalMs = 60_000L) + stepA, untilMs = 60_000L)
        val shortReads = reads.filter { it.first == "sigA" }.map { it.second }
        val gaps = shortReads.zipWithNext { a, b -> b - a }

        assertTrue("the short step must not wait for every long step, first read at ${shortReads.first()}", shortReads.first() <= 200L)
        assertTrue("the short step must keep its 1 s cadence, got gaps $gaps", gaps.all { it <= 1200L })
        val longReads = reads.filter { it.first.startsWith("long") }.groupBy({ it.first }, { it.second })
        assertEquals("every long step is still read", 50, longReads.size)
        // The last chunk's visit may take steps of the first chunk along, a little before they are
        // due again.
        assertTrue(
            "a second read comes at most the lookahead before the interval is over, got $longReads",
            longReads.values.all { it.size == 1 || (it.size == 2 && it[1] - it[0] >= 55_000L) },
        )
    }

    @Test
    fun stepsOfOneModuleSharingAnIntervalStartTogether() {
        val reads = readsOverDelayedTransport(longIntervalSteps(4, intervalMs = 4_000L), untilMs = 3_900L)

        assertEquals(
            listOf("long0" to 100L, "long1" to 200L, "long2" to 300L, "long3" to 400L),
            reads,
        )
    }

    @Test
    fun aModulesStepsSharingAnIntervalStartInChunksSpreadAcrossIt() {
        val reads = readsOverDelayedTransport(longIntervalSteps(20, intervalMs = 20_000L), untilMs = 19_900L)

        val expected = (0 until 20).map { "long$it" to (it / CxPoller.MAX_RECURRING_RUN) * 8_000L + (it % CxPoller.MAX_RECURRING_RUN + 1) * 100L }
        assertEquals("chunks of ${CxPoller.MAX_RECURRING_RUN} start at 0 s, 8 s and 16 s", expected, reads)
    }

    private val ecuA = appModule("p1", requestHeader = "710", responseHeader = "77A")
    private val ecuB = appModule("p2", requestHeader = "711", responseHeader = "77B")
    private val ecuC = appModule("p3", requestHeader = "712", responseHeader = "77C")

    private fun stepOn(
        module: ObdModuleMessage,
        signalId: String,
        did: Int,
        intervalMs: Long,
        priority: Boolean = false,
        followUpOf: String? = null,
        runOnce: Boolean = false,
    ) = ObdStepMessage(
        signalId = signalId,
        moduleId = module.moduleId,
        command = "22%04X".format(did),
        responseHeader = "77A",
        intervalMs = intervalMs,
        priority = priority,
        runOnce = runOnce,
        followUpOf = followUpOf,
    )

    /** [count] steps on [module] that are all due at once at start: no two share an interval. */
    private fun dueAtStart(module: ObdModuleMessage, prefix: String, count: Int) =
        (0 until count).map { stepOn(module, "$prefix$it", 0x4000 + it, intervalMs = 600_000L + it) }

    /** A single-frame positive answer to [command] from the responder [stepOn] names. */
    private fun framedPositiveReply(command: String): String {
        val message = "62" + command.drop(2) + "0102"
        return "77A" + "%02X".format(message.length / 2) + message
    }

    /** A poller for several ECUs over a [DelayedTransport] (100 ms per read unless
     * [readDurationOf] says otherwise) that records every completed read with its completion
     * time. */
    private class EcuRun(
        modules: List<ObdModuleMessage>,
        maxReadsPerSecond: Int = 10,
        quietModuleBackoffMs: Long = 0L,
        readDurationOf: (String) -> Long? = { null },
        replyOf: (String) -> String? = { null },
        gatedGroups: CxGatedGroups = CxGatedGroups(),
        val clock: FakeClock = FakeClock(),
    ) {
        val transport = DelayedTransport(clock, readDurationMs = 100L, readDurationOf = readDurationOf, replyOf = replyOf)
        val reads = mutableListOf<Pair<String, Long>>()
        val exchanges = mutableListOf<CxPollExchange>()
        val poller: CxPoller

        /** What the poller's orphan watchdog sees as the time of the last query. */
        var lastQueryAtMs: () -> Long? = { null }
        var orphaned = 0

        init {
            val session = CxCommandSession(transport, clock)
            transport.session = session
            poller = CxPoller(
                session = session,
                clock = clock,
                modules = modules.associateBy { it.moduleId },
                deadlineMs = 2000L,
                setupDeadlineMs = 2000L,
                maxReadsPerSecond = maxReadsPerSecond,
                monotonicBaseNs = 0L,
                quietModuleBackoffMs = quietModuleBackoffMs,
                lastQueryAtMsProvider = { lastQueryAtMs() },
                onOrphaned = { orphaned++ },
                sink = {
                    reads.add(it.signalId to clock.now())
                    exchanges.add(it)
                },
                gatedGroups = gatedGroups,
            )
        }

        /** When every read of [command] was written. */
        fun issuedAt(command: String) = transport.readsUnderHeader.filter { it.first == command }.map { it.third }

        /** When every read under [requestHeader] was written. */
        fun issuedUnder(requestHeader: String) = transport.readsUnderHeader.filter { it.second == requestHeader }.map { it.third }

        val readOrder: List<String> get() = reads.map { it.first }

        fun timesOf(signalId: String) = reads.filter { it.first == signalId }.map { it.second }

        fun driveUntil(timeMs: Long) = drive(clock, maxSteps = 1_000_000, until = { clock.now() >= timeMs })

        fun driveUntilReads(count: Int) = drive(clock, maxSteps = 1_000_000, until = { reads.size >= count })

        /** How often the adapter was switched to the module with [requestHeader]. */
        fun switchesTo(requestHeader: String) = transport.writes.count { it == "ATSH$requestHeader" }
    }

    @Test
    fun sameIntervalStepsOfOneModuleAreReadInOneVisitWithTheModuleSetupSentOnce() {
        val run = EcuRun(listOf(ecuA, ecuB))
        val onA = (0 until 3).map { stepOn(ecuA, "a$it", 0x4000 + it, intervalMs = 30_000L) }
        val onB = (0 until 3).map { stepOn(ecuB, "b$it", 0x4100 + it, intervalMs = 30_000L) }

        run.poller.start(onA + onB)
        run.driveUntilReads(21)
        run.poller.stop()

        // ECU B's steps start half an interval after ECU A's: four visits to A, three to B.
        val visitA = listOf("a0", "a1", "a2")
        val visitB = listOf("b0", "b1", "b2")
        assertEquals(
            "each ECU's steps stay together, visit after visit",
            List(3) { visitA + visitB }.flatten() + visitA,
            run.readOrder,
        )
        assertEquals(
            "the first visit to each ECU sends its setup once for all three reads",
            appModuleSetup("710", "77A") + listOf("224000", "224001", "224002") +
                listOf("ATSH711", "ATCRA77B", "ATFCSH711", "224100", "224101", "224102"),
            run.transport.writes.take(15),
        )
        assertEquals("one switch per visit, not one per read", 4 to 3, run.switchesTo("710") to run.switchesTo("711"))
    }

    @Test
    fun stepsThatDriftedApartByAReadDurationAreReadInOneVisitAgain() {
        // a1's first read takes 1.5 s, so a1 and a2 come due that much later than a0 from then on
        // while one-shots for the other ECU wait for every free slot.
        var slowReads = 1
        val run = EcuRun(listOf(ecuA, ecuB), readDurationOf = { command -> if (command == "224001" && slowReads-- > 0) 1_500L else null })
        val onA = (0 until 3).map { stepOn(ecuA, "a$it", 0x4000 + it, intervalMs = 30_000L) }
        val oneShots = (0 until 1_500).map { oneShotOn(ecuB, "o$it", 0x5000 + it) }

        run.poller.start(onA)
        run.poller.enqueueOneShot(emptyList(), oneShots)
        run.driveUntil(125_000L)
        run.poller.stop()

        val recurringAt = run.reads.filter { it.first.startsWith("a") }
        assertEquals(listOf("a0" to 100L, "a1" to 1_600L, "a2" to 1_700L), recurringAt.take(3))
        for ((cycle, visit) in recurringAt.drop(3).chunked(3).withIndex()) {
            assertEquals("cycle ${cycle + 2}", listOf("a0", "a1", "a2"), visit.map { it.first })
            assertEquals("cycle ${cycle + 2}: read back to back, got $visit", 200L, visit.last().second - visit.first().second)
        }
        assertEquals(15, recurringAt.size)
        assertEquals("one visit per cycle", 5, run.switchesTo("710"))
    }

    @Test
    fun aStepReadEarlyInARunDoesNotEndUpOnAShorterInterval() {
        // b (10 s) may ride along up to 1 s early whenever a (9 s) is read just before it is due.
        val run = EcuRun(listOf(ecuA))
        val a = stepOn(ecuA, "a", 0x4000, intervalMs = 9_000L)
        val b = stepOn(ecuA, "b", 0x4001, intervalMs = 10_000L)

        run.poller.start(listOf(a, b))
        run.driveUntil(1_000_000L)
        run.poller.stop()

        val bAt = run.reads.filter { it.first == "b" }.map { it.second }
        val gaps = bAt.zipWithNext { earlier, later -> later - earlier }
        assertTrue("b must have been read early at least once, shortest gap ${gaps.min()}", gaps.any { it < 10_000L })
        assertTrue("b read ${bAt.size} times in 1000 s", bAt.size in 95..101)
        assertTrue("no gap may fall short of the interval by more than the lookahead, shortest gap ${gaps.min()}", gaps.all { it >= 9_000L })
    }

    @Test
    fun theRunCapHandsTheSlotToAWaitingOneShot() {
        val run = EcuRun(listOf(ecuA, ecuB))
        val oneShots = (0 until 6).map { oneShotOn(ecuB, "o$it", 0x5000 + it) }

        run.poller.start(dueAtStart(ecuA, "r", 12))
        run.poller.enqueueOneShot(emptyList(), oneShots)
        run.driveUntilReads(18)
        run.poller.stop()

        assertEquals(
            (0 until 8).map { "r$it" } + listOf("o0", "o1", "o2", "o3") + (8 until 12).map { "r$it" } + listOf("o4", "o5"),
            run.readOrder,
        )
        assertEquals("two visits to each ECU", 2, run.switchesTo("711"))
    }

    @Test
    fun aRunEndsForAOneShotOnceItsModuleHasNothingLeftToRead() {
        val run = EcuRun(listOf(ecuA, ecuB))

        run.poller.start(dueAtStart(ecuA, "r", 3))
        run.poller.enqueueOneShot(emptyList(), listOf(oneShotOn(ecuB, "o0", 0x5000)))
        run.driveUntilReads(4)
        run.poller.stop()

        assertEquals(listOf("r0", "r1", "r2", "o0"), run.readOrder)
    }

    @Test
    fun aOneShotForTheActiveModuleDoesNotWaitForTheRunAndNeedsNoSwitch() {
        val run = EcuRun(listOf(ecuA, ecuB))
        val oneShots = (0 until 6).map { oneShotOn(ecuA, "o$it", 0x5000 + it) }

        run.poller.start(dueAtStart(ecuA, "r", 12))
        run.poller.enqueueOneShot(emptyList(), oneShots)
        run.driveUntilReads(10)
        run.poller.stop()

        assertEquals(listOf("r0", "o0", "o1", "o2", "o3", "r1", "o4", "o5", "r2", "r3"), run.readOrder.take(10))
        assertEquals(appModuleSetup("710", "77A"), run.transport.writes.filter { it.startsWith("AT") })
    }

    @Test
    fun aDuePriorityStepOfAnotherModuleInterruptsTheReadsOnTheActiveModule() {
        val run = EcuRun(listOf(ecuA, ecuB))
        val core = stepOn(ecuB, "core", 0x4100, intervalMs = 500L, priority = true)

        run.poller.start(dueAtStart(ecuA, "r", 40) + core)
        run.driveUntilReads(19)
        run.poller.stop()

        // Due again 500 ms after its read completed, it takes the very next slot.
        val order = run.readOrder.map { if (it == "core") it else "R" }
        val between = List(5) { "R" }
        assertEquals(listOf("core") + between + "core" + between + "core" + between + "core", order)
        assertEquals(listOf(100L, 700L, 1_300L, 1_900L), run.timesOf("core"))
    }

    @Test
    fun aSingleStepThatIsAlwaysDueStillYieldsToOneShotsAfterEveryRead() {
        // 200 ms between reads: the step is due again before the next read may go out.
        val run = EcuRun(listOf(ecuA, ecuB), maxReadsPerSecond = 5)
        val oneShots = (0 until 8).map { oneShotOn(ecuB, "o$it", 0x5000 + it) }

        run.poller.start(listOf(stepOn(ecuA, "fast", 0x4000, intervalMs = 50L)))
        run.poller.enqueueOneShot(emptyList(), oneShots)
        run.driveUntilReads(11)
        run.poller.stop()

        assertEquals(
            listOf("fast", "o0", "o1", "o2", "o3", "fast", "o4", "o5", "o6", "o7", "fast"),
            run.readOrder,
        )
    }

    @Test
    fun aSingleModulePlanNeverRunsMoreThanAChunkBackToBackEvenWithTheNextChunkInReach() {
        // Twelve chunks 5 s apart: once a chunk is read, the next one is due within the 5 s a
        // step may be read early.
        val reads = readsOverDelayedTransport(longIntervalSteps(96, intervalMs = 60_000L), untilMs = 130_000L)
        var burst = 1
        var longestBurst = 1
        for (gap in reads.zipWithNext { a, b -> b.second - a.second }) {
            burst = if (gap <= 100L) burst + 1 else 1
            longestBurst = maxOf(longestBurst, burst)
        }

        assertEquals(CxPoller.MAX_RECURRING_RUN, longestBurst)
        assertEquals("every step once per minute", 96 * 2 + 16, reads.size)
    }

    @Test
    fun aStepIsNeverReadMoreThanFiveSecondsEarlyHoweverLongItsInterval() {
        fun secondReadOfTheLongStep(leadIntervalMs: Long): Long {
            val run = EcuRun(listOf(ecuA))
            run.poller.start(listOf(stepOn(ecuA, "lead", 0x4000, leadIntervalMs), stepOn(ecuA, "long", 0x4001, intervalMs = 100_000L)))
            run.driveUntil(101_000L)
            run.poller.stop()
            return run.timesOf("long")[1]
        }

        // The long step is due again at 100.2 s; a tenth of its interval would be 10 s.
        assertEquals("4.5 s early: read right behind the lead step", 95_800L, secondReadOfTheLongStep(leadIntervalMs = 95_500L))
        assertEquals("6 s early: read when it is due", 100_300L, secondReadOfTheLongStep(leadIntervalMs = 94_000L))
    }

    @Test
    fun aStepWhoseIntervalNoOtherStepSharesIsDueAtStartWhateverItsInterval() {
        val run = EcuRun(listOf(ecuA, ecuB))
        val shared = (0 until 10).map { stepOn(ecuA, "a$it", 0x4000 + it, intervalMs = 60_000L) }
        val odometer = stepOn(ecuB, "odometer", 0x4100, intervalMs = 86_400_000L)
        val hourly = stepOn(ecuA, "hourly", 0x4200, intervalMs = 3_600_000L)

        run.poller.start(shared + odometer + hourly)
        run.driveUntilReads(10)
        run.poller.stop()

        // Only the reads due with them go first: the shared interval's first chunk of eight.
        assertEquals((0 until 8).map { "a$it" } + listOf("hourly", "odometer"), run.readOrder)
        assertEquals("no start offset, at ${run.reads.last().second}", 1_000L, run.reads.last().second)
    }

    @Test
    fun theFirstStepsOfEveryIntervalAreDueAtStartHoweverTheModulesAreInterleaved() {
        val run = EcuRun(listOf(ecuA, ecuB))
        val minute = listOf(
            stepOn(ecuB, "m_b0", 0x4100, intervalMs = 60_000L),
            stepOn(ecuA, "m_a0", 0x4000, intervalMs = 60_000L),
            stepOn(ecuA, "m_a1", 0x4001, intervalMs = 60_000L),
            stepOn(ecuB, "m_b1", 0x4101, intervalMs = 60_000L),
        )
        val tenMinutes = listOf(
            stepOn(ecuA, "t_a0", 0x4010, intervalMs = 600_000L),
            stepOn(ecuB, "t_b0", 0x4110, intervalMs = 600_000L),
            stepOn(ecuA, "t_a1", 0x4011, intervalMs = 600_000L),
        )

        run.poller.start(minute + tenMinutes)
        run.driveUntilReads(4)
        run.poller.stop()

        // The chunk holding an interval's first step starts at once: m_b0 with m_b1, t_a0 with t_a1.
        assertEquals(setOf("m_b0", "m_b1", "t_a0", "t_a1"), run.readOrder.toSet())
        assertEquals("all four back to back from the start", 400L, run.reads.last().second)
    }

    @Test
    fun aModulesOnlyStepOfASharedIntervalStartsNoLaterThanItsOwnPositionInTheInterval() {
        val run = EcuRun(listOf(ecuA, ecuB))
        val onA = (0 until 9).map { stepOn(ecuA, "a$it", 0x4000 + it, intervalMs = 10_000L) }
        val lone = stepOn(ecuB, "lone", 0x4100, intervalMs = 10_000L)

        // Second of ten steps: 10 s * 1 / 10 = 1 s, although only three chunks share the interval.
        run.poller.start(listOf(onA.first(), lone) + onA.drop(1))
        run.driveUntil(9_900L)
        run.poller.stop()

        val firstReadAt = run.reads.groupBy({ it.first }, { it.second }).mapValues { it.value.first() }
        assertEquals("issued at 1 s, read 100 ms later", 1_100L, firstReadAt.getValue("lone"))
        assertEquals("a0's chunk of eight starts at once", 800L, firstReadAt.getValue("a7"))
        assertEquals("the ninth step of ECU A keeps its own position's offset", 9_100L, firstReadAt.getValue("a8"))
    }

    /** When a 5 s step on ECU B is read in two minutes while [busyCount] steps of ECU A, each a
     * whole interval late all the time, keep the bus busy. */
    private fun slowStepBehindABusyModule(busyCount: Int, busyIntervalMs: Long): List<Long> {
        val run = EcuRun(listOf(ecuA, ecuB))
        val busy = (0 until busyCount).map { stepOn(ecuA, "a$it", 0x4000 + it, busyIntervalMs) }
        run.poller.start(busy + stepOn(ecuB, "slow", 0x4100, intervalMs = 5_000L))
        run.driveUntil(120_000L)
        run.poller.stop()
        return run.timesOf("slow")
    }

    @Test
    fun aLongStepOfAnotherModuleGetsItsOverdueSlotBehindAnEvenOrAnOddNumberOfBusySteps() {
        for ((busyCount, busyIntervalMs) in listOf(7 to 300L, 8 to 300L, 12 to 400L, 16 to 500L)) {
            val times = slowStepBehindABusyModule(busyCount, busyIntervalMs)

            assertTrue(
                "$busyCount busy steps: the 5 s step was read ${times.size}x, at $times",
                times.size >= 11 && maxGapMs(times, 120_000L) <= 11_000L,
            )
        }
    }

    @Test
    fun aLongStepGetsItsOverdueSlotWhileTwoOtherModulesWithOverdueStepsTakeTurns() {
        val run = EcuRun(listOf(ecuA, ecuB, ecuC))
        val busy = (0 until 8).flatMap {
            listOf(stepOn(ecuA, "a$it", 0x4000 + it, intervalMs = 300L), stepOn(ecuC, "c$it", 0x4200 + it, intervalMs = 300L))
        }

        // The adapter keeps changing between ECU A and ECU C, so runs stay short and their steps
        // could ride along ahead of ECU B's step, which has 500 ms of slack.
        run.poller.start(busy + stepOn(ecuB, "slow", 0x4100, intervalMs = 5_000L))
        run.driveUntil(120_000L)
        run.poller.stop()

        val times = run.timesOf("slow")
        // Overdue 10 s after each read, then at most its slack and a few reads behind.
        assertTrue("the 5 s step was read ${times.size}x, at $times", times.size >= 10 && maxGapMs(times, 120_000L) <= 12_000L)
    }

    @Test
    fun ridersNeverDelayADuePriorityStepOfAnotherModule() {
        val run = EcuRun(listOf(ecuA, ecuB))
        val core = stepOn(ecuB, "core", 0x4100, intervalMs = 1_250L, priority = true)
        val onA = (0 until 6).map { stepOn(ecuA, "a$it", 0x4000 + it, intervalMs = 900L) }

        // The priority step is due again at 1.35 s, in the middle of ECU A's second visit, and
        // has slack for one more read.
        run.poller.start(listOf(core) + onA)
        run.driveUntilReads(14)
        run.poller.stop()

        assertEquals(
            listOf("core", "a0", "a1", "a2", "a3", "a4", "a5", "a0", "a1", "a2", "core", "a3", "a4", "a5"),
            run.readOrder,
        )
        assertEquals(listOf(100L, 1_500L), run.timesOf("core"))
    }

    @Test
    fun aShortPriorityStepDoesNotTieTheScheduleToItsModule() {
        val run = EcuRun(listOf(ecuA, ecuB))
        val core = stepOn(ecuA, "core", 0x4000, intervalMs = 500L, priority = true)
        val backlog = (0 until 20).map { stepOn(ecuA, "a$it", 0x4001 + it, intervalMs = 1_000L) }

        run.poller.start(listOf(core) + backlog + stepOn(ecuB, "b", 0x4100, intervalMs = 1_000L))
        run.driveUntil(120_000L)
        run.poller.stop()

        val counts = run.reads.groupingBy { it.first }.eachCount()
        assertEquals("the priority step keeps its 500 ms", 200, counts["core"])
        assertTrue("ECU B's step shares the rest with 20 steps of ECU A, read ${counts["b"]}x", (counts["b"] ?: 0) >= 40)
        assertTrue("got $counts", backlog.all { (counts[it.signalId] ?: 0) >= 40 })
    }

    @Test
    fun twoModulesWithABacklogShareTheBusNextToAShortPriorityStep() {
        val run = EcuRun(listOf(ecuA, ecuB))
        val core = stepOn(ecuA, "core", 0x4000, intervalMs = 500L, priority = true)
        val onA = (0 until 20).map { stepOn(ecuA, "a$it", 0x4001 + it, intervalMs = 1_000L) }
        val onB = (0 until 20).map { stepOn(ecuB, "b$it", 0x4100 + it, intervalMs = 1_000L) }

        run.poller.start(listOf(core) + onA + onB)
        run.driveUntil(120_000L)
        run.poller.stop()

        val counts = run.reads.groupingBy { it.first }.eachCount()
        assertEquals(200, counts["core"])
        assertTrue("every step of both ECUs gets its share, got $counts", (onA + onB).all { (counts[it.signalId] ?: 0) >= 20 })
    }

    /** When a 1 s step on ECU B is read in two minutes next to 50 steps of ECU A that need 5 s
     * of reads per 2 s interval. */
    private fun shortStepNextToOverdueSteps(priority: Boolean): List<Long> {
        val run = EcuRun(listOf(ecuA, ecuB))
        val overdue = (0 until 50).map { stepOn(ecuA, "a$it", 0x4000 + it, intervalMs = 2_000L) }
        run.poller.start(overdue + stepOn(ecuB, "short", 0x4100, intervalMs = 1_000L, priority = priority))
        run.driveUntil(120_000L)
        run.poller.stop()
        assertTrue("no step of ECU A may starve", overdue.all { run.timesOf(it.signalId).size >= 20 })
        return run.timesOf("short")
    }

    @Test
    fun aShortStepOfAnotherModuleKeepsItsCadenceWhileLongStepsAreOverdue() {
        val times = shortStepNextToOverdueSteps(priority = false)

        assertTrue("read ${times.size}x", times.size >= 95)
        assertTrue("longest gap ${maxGapMs(times, 120_000L)} ms", maxGapMs(times, 120_000L) <= 1_400L)
    }

    @Test
    fun aPriorityStepOfAnotherModuleKeepsItsIntervalWhileLongStepsAreOverdue() {
        val times = shortStepNextToOverdueSteps(priority = true)

        // Due 1 s after its read completed, read in the next slot: every 1.1 s.
        assertTrue("read ${times.size}x", times.size >= 109)
        assertTrue("longest gap ${maxGapMs(times, 120_000L)} ms", maxGapMs(times, 120_000L) <= 1_100L)
    }

    @Test
    fun aPriorityStepKeepsItsIntervalNextToASurveyOfAnotherModuleAndTakesItsModuleMatesAlong() {
        val run = EcuRun(listOf(ecuA, ecuB, ecuC), maxReadsPerSecond = 5)
        val survey = (0 until 400).map { stepOn(ecuA, "a$it", 0x4400 + it, intervalMs = 60_000L) }
        val core = stepOn(ecuB, "core", 0x4300, intervalMs = 1_000L, priority = true)
        val mates = (0 until 3).map { stepOn(ecuB, "b$it", 0x4100 + it, intervalMs = 5_000L) }

        run.poller.start(survey + core + mates + stepOn(ecuC, "odometer", 0x4200, intervalMs = 600_000L))
        run.driveUntil(600_000L)
        run.poller.stop()

        val counts = run.reads.groupingBy { it.first }.eachCount()
        assertEquals("due 1 s after its read, read in the next 200 ms slot", 500, counts["core"])
        assertTrue("the 5 s steps of its ECU, got $counts", mates.all { (counts[it.signalId] ?: 0) >= 110 })
        assertTrue("the survey keeps its share", survey.all { (counts[it.signalId] ?: 0) >= 5 })
        assertTrue(
            "the 5 s steps ride along with the priority step instead of costing visits of their own, ${run.switchesTo("711")} switches",
            run.switchesTo("711") <= 510,
        )
    }

    @Test
    fun stepsOfTheActiveModuleRideAlongBeforeTheScheduleMovesToAnotherModule() {
        val run = EcuRun(listOf(ecuA, ecuB))

        // Shortest interval first alone would go a0, b0, a1, b1, a2: a switch before every read.
        run.poller.start(
            listOf(
                stepOn(ecuA, "a0", 0x4000, intervalMs = 10_000L),
                stepOn(ecuB, "b0", 0x4100, intervalMs = 11_000L),
                stepOn(ecuA, "a1", 0x4001, intervalMs = 12_000L),
                stepOn(ecuB, "b1", 0x4101, intervalMs = 13_000L),
                stepOn(ecuA, "a2", 0x4002, intervalMs = 14_000L),
            ),
        )
        run.driveUntilReads(5)
        run.poller.stop()

        assertEquals(listOf("a0", "a1", "a2", "b0", "b1"), run.readOrder)
        assertEquals(1 to 1, run.switchesTo("710") to run.switchesTo("711"))
    }

    @Test
    fun atMostSevenRidersInARowGoAheadOfADueStepOfAnotherModuleHoweverOftenTheModuleChanges() {
        val run = EcuRun(listOf(ecuA, ecuB, ecuC))
        fun waiting(module: ObdModuleMessage, prefix: String, did: Int, intervalMs: Long) =
            (0 until 10).map { stepOn(module, "$prefix$it", did + it, intervalMs + it) }

        // The two priority steps pull the adapter back and forth between ECU A and ECU C, so no
        // run gets long, and both ECUs have due steps to take along. ECU B's step has the
        // shortest interval of the others and 5 s of slack.
        run.poller.start(
            listOf(
                stepOn(ecuA, "coreA", 0x4000, intervalMs = 300L, priority = true),
                stepOn(ecuC, "coreC", 0x4200, intervalMs = 300L, priority = true),
            ) + waiting(ecuA, "a", 0x4010, intervalMs = 200_000L) + waiting(ecuC, "c", 0x4210, intervalMs = 300_000L) +
                stepOn(ecuB, "b", 0x4100, intervalMs = 100_000L),
        )
        run.driveUntil(3_000L)
        run.poller.stop()

        val ahead = run.readOrder.takeWhile { it != "b" }
        assertTrue("riders of both ECUs, in $ahead", ahead.any { it.startsWith("a") } && ahead.any { it.startsWith("c") })
        assertEquals("riders ahead of ECU B's step, in $ahead", CxPoller.MAX_RECURRING_RUN - 1, ahead.count { !it.startsWith("core") })
        assertEquals(listOf(1_600L), run.timesOf("b"))
    }

    @Test
    fun ridersHoldTheTurnOfAStepOfAnotherModuleBackByNoMoreThanATenthOfItsInterval() {
        fun readOrder(intervalOnEcuBMs: Long): List<String> {
            val run = EcuRun(listOf(ecuA, ecuB))
            // a0 is read first, then it is b's turn while a1..a3 are due on the active ECU.
            run.poller.start(
                listOf(stepOn(ecuA, "a0", 0x4000, intervalMs = 900L), stepOn(ecuB, "b", 0x4100, intervalOnEcuBMs)) +
                    (1..3).map { stepOn(ecuA, "a$it", 0x4000 + it, intervalMs = 5_000L + it) },
            )
            run.driveUntilReads(5)
            run.poller.stop()
            return run.readOrder.take(5)
        }

        assertEquals("100 ms of slack: one 100 ms read", listOf("a0", "a1", "b", "a2", "a3"), readOrder(intervalOnEcuBMs = 1_000L))
        assertEquals("200 ms of slack: two reads", listOf("a0", "a1", "a2", "b", "a3"), readOrder(intervalOnEcuBMs = 2_000L))
        assertEquals("no slack for a read: none", listOf("a0", "b", "a1", "a2", "a3"), readOrder(intervalOnEcuBMs = 950L))
    }

    @Test
    fun aFollowUpOnAnotherModuleThanItsProbeRunsRightAfterTheProbe() {
        for ((maxReadsPerSecond, followUpAtMs) in listOf(10 to 200L, 2 to 600L)) {
            val run = EcuRun(listOf(ecuA, ecuB), maxReadsPerSecond = maxReadsPerSecond, replyOf = { framedPositiveReply(it) })
            val onA = listOf(stepOn(ecuA, "probe", 0x4000, intervalMs = 60_000L)) +
                (1 until 8).map { stepOn(ecuA, "a$it", 0x4000 + it, intervalMs = 60_000L) }

            run.poller.start(onA + stepOn(ecuB, "followUp", 0x4100, intervalMs = 0L, followUpOf = "probe"))
            run.driveUntilReads(3)
            run.poller.stop()

            assertEquals(
                "$maxReadsPerSecond reads/s: not behind the probe's seven module-mates",
                listOf("probe" to 100L, "followUp" to followUpAtMs),
                run.reads.take(2),
            )
        }
    }

    @Test
    fun followUpsBeyondOneOneShotRunDoNotWaitForARunOnAnotherModule() {
        val run = EcuRun(listOf(ecuA, ecuB), replyOf = { framedPositiveReply(it) })
        val followUps = (0 until 6).map { stepOn(ecuA, "fu$it", 0x4200 + it, intervalMs = 0L, followUpOf = "probe") }
        val onB = (0 until 12).map { stepOn(ecuB, "b$it", 0x4100 + it, intervalMs = 600_000L + it) }

        run.poller.start(listOf(stepOn(ecuA, "probe", 0x4000, intervalMs = 60_000L)) + followUps + onB)
        run.driveUntilReads(10)
        run.poller.stop()

        assertEquals(
            listOf("probe", "fu0", "fu1", "fu2", "fu3", "b0", "fu4", "fu5", "b1", "b2"),
            run.readOrder.take(10),
        )
        assertEquals(listOf(800L), run.timesOf("fu5").take(1))
    }

    @Test
    fun aRunOnceStepRunsAfterTheFirstRecurringReadNotAfterItsModuleMates() {
        val run = EcuRun(listOf(ecuA, ecuB))

        run.poller.start(dueAtStart(ecuA, "r", 5) + stepOn(ecuB, "once", 0x4100, intervalMs = 0L, runOnce = true))
        run.driveUntilReads(6)
        run.poller.stop()

        assertEquals(listOf("r0", "once", "r1", "r2", "r3", "r4"), run.readOrder)
    }

    @Test
    fun theWatchdogStopsThePollerInTheMiddleOfARun() {
        val run = EcuRun(listOf(ecuA))
        run.lastQueryAtMs = { if (run.reads.size < 4) run.clock.now() else 0L }

        run.poller.start((0 until 3).map { stepOn(ecuA, "a$it", 0x4000 + it, intervalMs = 60_000L) })
        run.driveUntil(200_000L)

        assertEquals(listOf("a0", "a1", "a2", "a0"), run.readOrder)
        assertEquals(1, run.orphaned)
        assertEquals(4, run.transport.readsUnderHeader.size)
    }

    private class WaitingRider(val clock: FakeClock, val poller: CxPoller, val transport: ScriptedTransport) {
        val writesBefore = transport.writes.size
        val writesSince: List<String> get() = transport.writes.drop(writesBefore)
    }

    /** A poller that has just read `lead` on ECU A at 10 s and armed the wake-up for the next
     * slot, 100 ms later, to read `rider` along, which is not due for another 600 ms. */
    private fun pollerWithARiderWaitingForItsSlot(): WaitingRider {
        val clock = FakeClock()
        val (poller, transport) = setupTrackingPoller(listOf(ecuA, ecuB), clock)
        poller.start(listOf(stepOn(ecuA, "lead", 0x4000, intervalMs = 10_000L), stepOn(ecuA, "rider", 0x4001, intervalMs = 10_500L)))
        drive(clock, until = { transport.writes.count { it == "224000" } == 2 })
        assertEquals(10_000L, clock.now())
        return WaitingRider(clock, poller, transport)
    }

    @Test
    fun aRiderIsReadInTheNextSlotWithoutAnySetup() {
        val waiting = pollerWithARiderWaitingForItsSlot()

        drive(waiting.clock, until = { waiting.writesSince.isNotEmpty() })

        assertEquals(listOf("224001"), waiting.writesSince)
        assertEquals(10_100L, waiting.clock.now())
    }

    @Test
    fun forgettingTheAdapterStateWhileARiderWaitsEndsTheRun() {
        val waiting = pollerWithARiderWaitingForItsSlot()

        waiting.poller.resetActiveModule()
        drive(waiting.clock, until = { "224001" in waiting.writesSince })

        assertEquals("read when it is due, with the whole setup", appModuleSetup("710", "77A") + "224001", waiting.writesSince)
        assertEquals(10_600L, waiting.clock.now())
    }

    @Test
    fun stoppingWhileARiderWaitsCancelsItsRead() {
        val waiting = pollerWithARiderWaitingForItsSlot()

        waiting.poller.stop()
        drive(waiting.clock, maxSteps = 50)

        assertEquals(emptyList<String>(), waiting.writesSince)
    }

    @Test
    fun anOrdinaryOneShotForAnotherModuleQueuedWhileARiderWaitsRunsBehindIt() {
        val waiting = pollerWithARiderWaitingForItsSlot()

        waiting.poller.enqueueOneShot(emptyList(), listOf(oneShotOn(ecuB, "o", 0x5000)))
        drive(waiting.clock, until = { "225000" in waiting.writesSince })

        assertEquals(listOf("224001", "ATSH711", "ATCRA77B", "ATFCSH711", "225000"), waiting.writesSince)
    }

    @Test
    fun aPriorityOneShotForAnotherModuleQueuedWhileARiderWaitsRunsFirstAndEndsTheRun() {
        val waiting = pollerWithARiderWaitingForItsSlot()

        waiting.poller.enqueueOneShot(emptyList(), listOf(oneShotOn(ecuB, "o", 0x5000).copy(priority = true)))
        drive(waiting.clock, until = { "224001" in waiting.writesSince })

        assertEquals(
            listOf("ATSH711", "ATCRA77B", "ATFCSH711", "225000", "ATSH710", "ATCRA77A", "ATFCSH710", "224001"),
            waiting.writesSince,
        )
        assertEquals("the rider is read when it is due, a visit of its own", 10_600L, waiting.clock.now())
    }

    @Test
    fun aFailedReadEndsTheRunAndTheNextReadOfTheModuleGetsItsWholeSetupAgain() {
        val clock = FakeClock()
        val transport = ScriptedTransport { command ->
            when {
                command == "224001" -> null
                command.startsWith("AT") -> "OK"
                else -> "62${command.drop(2)}00"
            }
        }
        val session = CxCommandSession(transport, clock)
        transport.session = session
        var poller: CxPoller? = null
        // The owner of a poller forgets the adapter state after every resync step, see
        // `CxPoller.resetActiveModule`.
        session.configureResync(listOf(CxResyncStep("ATZ") { true }), 2000L) { poller?.resetActiveModule() }
        poller = CxPoller(
            session = session,
            clock = clock,
            modules = mapOf(ecuA.moduleId to ecuA),
            deadlineMs = 2000L,
            setupDeadlineMs = 2000L,
            maxReadsPerSecond = 10,
            monotonicBaseNs = 0L,
        )

        poller.start((0 until 3).map { stepOn(ecuA, "r$it", 0x4000 + it, intervalMs = 5_000L) })
        drive(clock, until = { "ATZ" in transport.writes })
        val from = transport.writes.indexOf("ATZ") + 1
        drive(clock, maxSteps = 500, until = { transport.writes.drop(from).any { it.startsWith("22") } })

        assertEquals(listOf("224000", "224001"), transport.writes.take(from).filter { it.startsWith("22") })
        assertEquals(appModuleSetup("710", "77A") + "224002", transport.writesUntil("224002", from))
    }

    @Test
    fun aFailedSetupOfTheNextModuleIsReportedWithoutItsReadAndTheFormerModuleIsSetUpAgain() {
        val clock = FakeClock()
        val exchanges = mutableListOf<CxPollExchange>()
        val (poller, transport) = setupTrackingPoller(listOf(ecuA, ecuB), clock, overrides = mapOf("ATCRA77B" to "?"), sink = { exchanges.add(it) })

        poller.start(
            listOf(
                stepOn(ecuA, "a0", 0x4000, intervalMs = 10_000L),
                stepOn(ecuB, "b0", 0x4100, intervalMs = 10_500L),
                stepOn(ecuA, "a1", 0x4001, intervalMs = 11_000L),
            ),
        )
        drive(clock, until = { exchanges.size >= 3 })
        val from = transport.writes.size
        drive(clock, until = { transport.writes.drop(from).contains("224000") })

        assertEquals(
            listOf(
                "a0" to ObdTransportStatusMessage.OK,
                "a1" to ObdTransportStatusMessage.OK,
                "b0" to ObdTransportStatusMessage.WRITE_FAILED,
            ),
            exchanges.take(3).map { it.signalId to it.transport },
        )
        assertFalse("224100" in transport.writes.take(from))
        assertEquals(appModuleSetup("710", "77A") + "224000", transport.writesUntil("224000", from))
    }

    @Test
    fun randomPlansOnThreeModulesKeepEveryStepServedAddressedAndPaced() {
        val ecus = listOf(ecuA, ecuB, ecuC)
        val headerOf = mapOf("p1" to "710", "p2" to "711", "p3" to "712")
        val intervals = listOf(1_000L, 1_500L, 2_000L, 3_000L, 5_000L, 10_000L, 30_000L)
        val untilMs = 300_000L
        for (seed in 1L..40L) {
            val random = java.util.Random(seed)
            val maxReadsPerSecond = listOf(5, 10, 1000)[random.nextInt(3)]
            val slotMs = maxOf(100L, 1000L / maxReadsPerSecond)
            val ordinary = (0 until 3 + random.nextInt(28)).map {
                stepOn(ecus[random.nextInt(3)], "s$it", 0x4000 + it, intervals[random.nextInt(intervals.size)])
            }
            val core = (0 until random.nextInt(3)).map {
                stepOn(ecus[random.nextInt(3)], "core$it", 0x4800 + it, intervalMs = 5_000L * (it + 1), priority = true)
            }
            val steps = (ordinary + core).shuffled(random)
            val oneShots = (0 until random.nextInt(25)).map {
                random.nextInt(120_000).toLong() to oneShotOn(ecus[random.nextInt(3)], "o$it", 0x5000 + it).copy(priority = random.nextInt(4) == 0)
            }
            val moduleOf = (steps + oneShots.map { it.second }).associate { it.command to it.moduleId }
            val run = EcuRun(ecus, maxReadsPerSecond = maxReadsPerSecond)

            run.poller.start(steps)
            oneShots.forEach { (atMs, oneShot) -> run.clock.schedule(atMs) { run.poller.enqueueOneShot(emptyList(), listOf(oneShot)) } }
            run.driveUntil(untilMs)
            run.poller.stop()

            for ((command, header, atMs) in run.transport.readsUnderHeader) {
                assertEquals("seed $seed: $command at $atMs ms under the wrong header", headerOf.getValue(moduleOf.getValue(command)), header)
            }
            val readWrittenAt = run.transport.readsUnderHeader.map { it.third }
            assertTrue("seed $seed: rate limit", readWrittenAt.zipWithNext { a, b -> b - a }.all { it >= 1000L / maxReadsPerSecond })
            for ((_, oneShot) in oneShots) {
                assertEquals("seed $seed: ${oneShot.signalId} read exactly once", 1, run.timesOf(oneShot.signalId).size)
            }
            for (step in steps) {
                val times = run.timesOf(step.signalId)
                val allowedEarlyMs = minOf(step.intervalMs / 10, 5_000L)
                assertTrue(
                    "seed $seed: ${step.signalId} @${step.intervalMs} read at $times",
                    times.zipWithNext { a, b -> b - a }.all { it >= step.intervalMs - allowedEarlyMs },
                )
                // Two intervals until it counts as overdue, then every other step may go first
                // with a full run of riders behind an alternation slot of each rule.
                val windowMs = 2 * step.intervalMs + (steps.size * 2L * CxPoller.MAX_RECURRING_RUN + 100) * slotMs
                assertTrue(
                    "seed $seed: ${step.signalId} @${step.intervalMs} on ${step.moduleId} went unread for ${maxGapMs(times, untilMs)} ms of $windowMs, ${steps.size} steps at $maxReadsPerSecond reads/s",
                    maxGapMs(times, untilMs) <= windowMs,
                )
            }
        }
    }


    /** A poller over [modules] whose transport answers every adapter command `OK` (or what
     * [overrides] says, `null` for no reply) and every read with a positive response. */
    private fun setupTrackingPoller(
        modules: List<ObdModuleMessage>,
        clock: FakeClock,
        overrides: Map<String, String?> = emptyMap(),
        configureResync: Boolean = false,
        timingDefaults: List<String> = CxPoller.timingAfterInit(emptyList()),
        sink: ((CxPollExchange) -> Unit)? = null,
        gatedGroups: List<ObdGatedGroupMessage> = emptyList(),
    ): Pair<CxPoller, ScriptedTransport> {
        val transport = ScriptedTransport { command ->
            when {
                command in overrides -> overrides[command]
                command.startsWith("AT") -> "OK"
                else -> "62${command.drop(2)}00"
            }
        }
        val session = CxCommandSession(transport, clock)
        transport.session = session
        if (configureResync) session.configureResync(listOf(CxResyncStep("ATZ") { true }), 2000L)
        val poller = CxPoller(
            session = session,
            clock = clock,
            modules = modules.associateBy { it.moduleId },
            deadlineMs = 2000L,
            setupDeadlineMs = 2000L,
            maxReadsPerSecond = 10,
            monotonicBaseNs = 0L,
            timingDefaults = timingDefaults,
            sink = sink,
            gatedGroups = CxGatedGroups(gatedGroups),
        )
        return poller to transport
    }

    /** Writes from the one at [from] up to and including the next write of [read]. */
    private fun ScriptedTransport.writesUntil(read: String, from: Int): List<String> {
        val end = (from until writes.size).first { writes[it] == read }
        return writes.subList(from, end + 1).toList()
    }

    @Test
    fun aModuleSwitchThatOnlyChangesTheHeaderSendsOnlyTheDifferingCommands() {
        val clock = FakeClock()
        val first = appModule("p1", requestHeader = "710", responseHeader = "77A")
        val second = appModule("p2", requestHeader = "711", responseHeader = "77A")
        val (poller, transport) = setupTrackingPoller(listOf(first, second), clock)
        val recurring = ObdStepMessage(signalId = "r", moduleId = "p1", command = "222AB8", responseHeader = "77A", intervalMs = 1000L, priority = false, runOnce = false)
        val oneShot = ObdStepMessage(signalId = "o", moduleId = "p2", command = "222AC0", responseHeader = "77A", intervalMs = 0L, priority = false, runOnce = false)

        poller.start(listOf(recurring))
        assertEquals(appModuleSetup("710", "77A") + "222AB8", transport.writes)

        poller.enqueueOneShot(emptyList(), listOf(oneShot))
        var from = transport.writes.size
        drive(clock, until = { "222AC0" in transport.writes })
        assertEquals(listOf("ATSH711", "ATFCSH711", "222AC0"), transport.writesUntil("222AC0", from))

        from = transport.writes.size
        drive(clock, until = { transport.writes.drop(from).contains("222AB8") })
        assertEquals(listOf("ATSH710", "ATFCSH710", "222AB8"), transport.writesUntil("222AB8", from))
    }

    @Test
    fun aOneShotBatchThatReplacesTheSetupOfTheActiveModuleGetsItsOwnSetupBeforeItsRead() {
        val clock = FakeClock()
        val (poller, transport) = setupTrackingPoller(listOf(appModule("p1", requestHeader = "710", responseHeader = "77A")), clock)
        val recurring = ObdStepMessage(signalId = "r", moduleId = "p1", command = "222AB8", responseHeader = "77A", intervalMs = 1000L, priority = false, runOnce = false)
        val oneShot = ObdStepMessage(signalId = "o", moduleId = "p1", command = "222AC0", responseHeader = "77B", intervalMs = 0L, priority = false, runOnce = false)

        poller.start(listOf(recurring))
        assertEquals(appModuleSetup("710", "77A") + "222AB8", transport.writes)

        poller.enqueueOneShot(listOf(appModule("p1", requestHeader = "711", responseHeader = "77B")), listOf(oneShot))
        val from = transport.writes.size
        drive(clock, until = { "222AC0" in transport.writes })

        assertEquals(listOf("ATSH711", "ATCRA77B", "ATFCSH711", "222AC0"), transport.writesUntil("222AC0", from))
    }

    private fun slowModule() = appModule("t", requestHeader = "70B", responseHeader = "775").let {
        it.copy(setup = it.setup + listOf("ATAT0", "ATST7D"))
    }

    @Test
    fun aModuleWithItsOwnTimingGetsItAndTheNextModuleGetsTheInitTimingBack() {
        val clock = FakeClock()
        val normal = appModule("p1", requestHeader = "710", responseHeader = "77A")
        val (poller, transport) = setupTrackingPoller(
            listOf(normal),
            clock,
            timingDefaults = CxPoller.timingAfterInit(listOf("ATZ", "ATE0", "ATST19")),
        )
        val recurring = ObdStepMessage(signalId = "r", moduleId = "p1", command = "222AB8", responseHeader = "77A", intervalMs = 1000L, priority = false, runOnce = false)
        val oneShot = ObdStepMessage(signalId = "o", moduleId = "t", command = "2218A0", responseHeader = "775", intervalMs = 0L, priority = false, runOnce = false)

        poller.start(listOf(recurring))
        assertEquals("no timing before a module asks for its own", appModuleSetup("710", "77A") + "222AB8", transport.writes)

        poller.enqueueOneShot(listOf(slowModule()), listOf(oneShot))
        var from = transport.writes.size
        drive(clock, until = { "2218A0" in transport.writes })
        assertEquals(
            listOf("ATSH70B", "ATCRA775", "ATFCSH70B", "ATAT0", "ATST7D", "2218A0"),
            transport.writesUntil("2218A0", from),
        )

        from = transport.writes.size
        drive(clock, until = { transport.writes.drop(from).contains("222AB8") })
        assertEquals(
            listOf("ATSH710", "ATCRA77A", "ATFCSH710", "ATAT1", "ATST19", "222AB8"),
            transport.writesUntil("222AB8", from),
        )

        from = transport.writes.size
        drive(clock, until = { transport.writes.drop(from).contains("222AB8") })
        assertEquals("an unchanged module resends nothing", listOf("222AB8"), transport.writesUntil("222AB8", from))
    }

    @Test
    fun timingIsResentAfterTheAdapterStateWasForgotten() {
        val clock = FakeClock()
        val normal = appModule("p1", requestHeader = "710", responseHeader = "77A")
        val (poller, transport) = setupTrackingPoller(listOf(normal, slowModule()), clock)
        val recurring = ObdStepMessage(signalId = "r", moduleId = "p1", command = "222AB8", responseHeader = "77A", intervalMs = 1000L, priority = false, runOnce = false)

        poller.start(listOf(recurring))
        assertEquals(appModuleSetup("710", "77A") + listOf("ATAT1", "ATST32", "222AB8"), transport.writes)

        poller.resetActiveModule()
        val from = transport.writes.size
        drive(clock, until = { transport.writes.drop(from).contains("222AB8") })
        assertEquals(
            appModuleSetup("710", "77A") + listOf("ATAT1", "ATST32", "222AB8"),
            transport.writesUntil("222AB8", from),
        )
    }

    @Test
    fun timingAfterInitTakesInitsLastTimingCommandsElseTheElmDefaults() {
        assertEquals(listOf("ATAT1", "ATST32"), CxPoller.timingAfterInit(listOf("ATZ", "ATE0")))
        assertEquals(listOf("ATAT2", "ATST19"), CxPoller.timingAfterInit(listOf("AT AT2", "ATST4B", "atst19")))
    }

    @Test
    fun theWholeSetupIsSentAgainAfterResetActiveModule() {
        val clock = FakeClock()
        val module = appModule("p1", requestHeader = "710", responseHeader = "77A")
        val (poller, transport) = setupTrackingPoller(listOf(module), clock)
        val recurring = ObdStepMessage(signalId = "r", moduleId = "p1", command = "222AB8", responseHeader = "77A", intervalMs = 1000L, priority = false, runOnce = false)

        poller.start(listOf(recurring))
        poller.resetActiveModule()
        val from = transport.writes.size
        drive(clock, until = { transport.writes.drop(from).contains("222AB8") })

        assertEquals(appModuleSetup("710", "77A") + "222AB8", transport.writesUntil("222AB8", from))
    }

    @Test
    fun theWholeSetupIsSentAgainAfterASetupCommandFails() {
        val clock = FakeClock()
        val first = appModule("p1", requestHeader = "710", responseHeader = "77A")
        val second = appModule("p2", requestHeader = "720", responseHeader = "728")
        val (poller, transport) = setupTrackingPoller(listOf(first, second), clock, overrides = mapOf("ATCRA728" to "?"))
        val recurring = ObdStepMessage(signalId = "r", moduleId = "p1", command = "222AB8", responseHeader = "77A", intervalMs = 1000L, priority = false, runOnce = false)
        val oneShot = ObdStepMessage(signalId = "o", moduleId = "p2", command = "222AC0", responseHeader = "728", intervalMs = 0L, priority = false, runOnce = false)

        poller.start(listOf(recurring))
        poller.enqueueOneShot(emptyList(), listOf(oneShot))
        drive(clock, until = { "ATCRA728" in transport.writes })
        val from = transport.writes.size
        drive(clock, until = { transport.writes.drop(from).contains("222AB8") })

        assertFalse("the one-shot read must not go out after its setup failed", "222AC0" in transport.writes)
        assertEquals(appModuleSetup("710", "77A") + "222AB8", transport.writesUntil("222AB8", from))
    }

    @Test
    fun theWholeSetupIsSentAgainAfterAFailedVehicleRead() {
        val clock = FakeClock()
        val module = appModule("p1", requestHeader = "710", responseHeader = "77A")
        val (poller, transport) = setupTrackingPoller(listOf(module), clock, overrides = mapOf("222AB8" to null), configureResync = true)
        val recurring = ObdStepMessage(signalId = "r", moduleId = "p1", command = "222AB8", responseHeader = "77A", intervalMs = 1000L, priority = false, runOnce = false)

        poller.start(listOf(recurring))
        drive(clock, until = { "ATZ" in transport.writes })
        val from = transport.writes.size
        drive(clock, until = { transport.writes.drop(from).contains("222AB8") })

        assertEquals(appModuleSetup("710", "77A") + "222AB8", transport.writesUntil("222AB8", from))
    }

    @Test
    fun filterAndMaskAreAlwaysSentAndInvalidateAKnownReceiveAddress() {
        val clock = FakeClock()
        val filtered = ObdModuleMessage(moduleId = "f", protocol = 6L, setup = listOf("ATSP6", "ATSH710", "ATCF77A", "ATCMFFF"), exemptFromQuietBackoff = false)
        val app = appModule("a", requestHeader = "710", responseHeader = "77A")
        val (poller, transport) = setupTrackingPoller(listOf(filtered, app), clock)
        val recurring = ObdStepMessage(signalId = "r", moduleId = "f", command = "222AB8", responseHeader = "77A", intervalMs = 1000L, priority = false, runOnce = false)
        val oneShot = { id: String -> ObdStepMessage(signalId = id, moduleId = "a", command = "222AC0", responseHeader = "77A", intervalMs = 0L, priority = false, runOnce = false) }

        poller.start(listOf(recurring))
        assertEquals(listOf("ATSP6", "ATSH710", "ATCF77A", "ATCMFFF", "222AB8"), transport.writes)

        poller.enqueueOneShot(emptyList(), listOf(oneShot("o1")))
        var from = transport.writes.size
        drive(clock, until = { transport.writes.drop(from).contains("222AC0") })
        assertEquals(
            listOf("ATCRA77A", "ATFCSH710", "ATFCSD300000", "ATFCSM1", "222AC0"),
            transport.writesUntil("222AC0", from),
        )

        from = transport.writes.size
        drive(clock, until = { transport.writes.drop(from).contains("222AB8") })
        assertEquals(listOf("ATCF77A", "ATCMFFF", "222AB8"), transport.writesUntil("222AB8", from))

        poller.enqueueOneShot(emptyList(), listOf(oneShot("o2")))
        from = transport.writes.size
        drive(clock, until = { transport.writes.drop(from).contains("222AC0") })
        assertEquals(
            "an ATCRA is sent again once ATCF/ATCM replaced its filter",
            listOf("ATCRA77A", "222AC0"),
            transport.writesUntil("222AC0", from),
        )
    }

    /** Runs [oneShots] against a recurring plan that keeps the bus busy (50 long steps x 100 ms =
     * 5 s of reads per 4 s interval, all on m1) and returns the first [count] reads, every
     * recurring one collapsed to `R`. */
    private fun busyBusReadOrder(oneShots: List<ObdStepMessage>, count: Int): List<String> =
        readsOverDelayedTransport(
            longIntervalSteps(50, intervalMs = 4_000L) + stepA,
            untilMs = 30_000L,
            oneShots = oneShots,
            oneShotModules = listOf(moduleB),
        ).take(count).map { if (it.first.startsWith("long") || it.first == "sigA") "R" else it.first }

    private fun oneShotOn(module: ObdModuleMessage, signalId: String, did: Int) = ObdStepMessage(
        signalId = signalId,
        moduleId = module.moduleId,
        command = "22%04X".format(did),
        responseHeader = "77A",
        intervalMs = 0L,
        priority = false, runOnce = false,
    )

    @Test
    fun queuedOneShotsRunInCappedRunsBetweenRecurringReadsThatKeepTheBusBusy() {
        val oneShots = (0 until 10).map { oneShotOn(moduleA, "oneShot$it", 0x3000 + it) }
        val reads = readsOverDelayedTransport(
            longIntervalSteps(50, intervalMs = 4_000L) + stepA,
            untilMs = 30_000L,
            oneShots = oneShots,
        )
        val oneShotDone = reads.filter { it.first.startsWith("oneShot") }
        val firstThirteen = reads.take(13).map { if (it.first.startsWith("oneShot")) "O" else "R" }

        assertEquals(10, oneShotDone.size)
        assertEquals(
            "runs of at most ${CxPoller.MAX_ONE_SHOT_RUN} one-shots between recurring reads",
            "R O O O O R O O O O R O O".split(" "),
            firstThirteen,
        )
        assertTrue("the last one-shot finishes within 13 reads, at ${oneShotDone.last().second}", oneShotDone.last().second <= 1_300L)
    }

    @Test
    fun aRunOfSameModuleOneShotsStopsAtTheCapThenTheDueRecurringStepRuns() {
        val oneShots = (0 until 6).map { oneShotOn(moduleA, "a$it", 0x3000 + it) }

        assertEquals(
            listOf("R", "a0", "a1", "a2", "a3", "R", "a4", "a5"),
            busyBusReadOrder(oneShots, count = 8),
        )
    }

    @Test
    fun aOneShotRunEndsEarlyWhenTheQueueHeadSwitchesModule() {
        val oneShots = listOf(
            oneShotOn(moduleA, "a1", 0x3001),
            oneShotOn(moduleA, "a2", 0x3002),
            oneShotOn(moduleB, "b1", 0x3101),
            oneShotOn(moduleB, "b2", 0x3102),
            oneShotOn(moduleA, "a3", 0x3003),
        )

        assertEquals(
            "an ordinary one-shot that needs a module switch waits for the recurring reads on the active module, the one-shot run then continues on its module",
            listOf("R", "a1", "a2") + List(CxPoller.MAX_RECURRING_RUN) { "R" } + listOf("b1", "b2", "R", "a3"),
            busyBusReadOrder(oneShots, count = 15),
        )
    }

    @Test
    fun aOneShotRunNeverReordersTheQueueToStayOnTheActiveModule() {
        val oneShots = listOf(
            oneShotOn(moduleA, "a1", 0x3001),
            oneShotOn(moduleB, "b1", 0x3101),
            oneShotOn(moduleA, "a2", 0x3002),
            oneShotOn(moduleA, "a3", 0x3003),
        )

        assertEquals(
            listOf("R", "a1") + List(CxPoller.MAX_RECURRING_RUN) { "R" } + listOf("b1", "R", "a2", "a3"),
            busyBusReadOrder(oneShots, count = 14),
        )
    }

    @Test
    fun priorityOneShotsOvertakeTheQueuedBacklogAndKeepTheirOwnOrder() {
        val clock = FakeClock()
        val transport = DelayedTransport(clock, readDurationMs = 100L)
        val session = CxCommandSession(transport, clock)
        transport.session = session
        val reads = mutableListOf<String>()
        val poller = CxPoller(
            session = session,
            clock = clock,
            modules = mapOf("m1" to moduleA),
            deadlineMs = 2000L,
            setupDeadlineMs = 2000L,
            maxReadsPerSecond = 10,
            monotonicBaseNs = 0L,
            sink = { reads.add(it.signalId) },
        )
        poller.start(longIntervalSteps(50, intervalMs = 4_000L) + stepA)
        poller.enqueueOneShot(emptyList(), (0 until 40).map { oneShotOn(moduleA, "a$it", 0x3000 + it) })
        drive(clock, until = { reads.size >= 5 })

        val urgent = { id: String, did: Int -> oneShotOn(moduleB, id, did).copy(priority = true) }
        poller.enqueueOneShot(listOf(moduleB), listOf(urgent("p1", 0x3101), urgent("p2", 0x3102)))
        poller.enqueueOneShot(listOf(moduleB), listOf(urgent("q1", 0x3103)))
        val from = reads.size
        drive(clock, until = { "q1" in reads })
        poller.stop()

        val after = reads.drop(from)
        val p1 = after.indexOf("p1")
        assertTrue("p1 must run within two reads of being queued, got $after", p1 in 0..2)
        assertEquals(listOf("p1", "p2", "q1"), after.subList(p1, p1 + 3))
        val backlogAhead = after.take(p1).count { it.startsWith("a") }
        assertTrue("at most the one-shot already in flight may precede p1, got $after", backlogAhead <= 1)
    }

    @Test
    fun aLongIntervalStepStillRunsWhenShorterStepsAndOneShotsFillEverySlot() {
        // 300 steps at 180 s start 600 ms apart, so one is due at every slot; 300 ms reads plus one
        // refilled one-shot per slot leave the bus saturated.
        val oneShots = (0 until 4).map { oneShotOn(moduleA, "oneShot$it", 0x3000 + it) }
        val slow = ObdStepMessage(signalId = "slow", moduleId = "m1", command = "222FFF", responseHeader = "77A", intervalMs = 600_000L, priority = false, runOnce = false)
        val reads = readsOverDelayedTransport(
            listOf(slow) + longIntervalSteps(300, intervalMs = 180_000L),
            untilMs = 1_500_000L,
            oneShots = oneShots,
            readDurationMs = 300L,
            refillOneShots = true,
        )
        val slowReads = reads.filter { it.first == "slow" }.map { it.second }

        assertTrue("the 600 s step must run again within two intervals, got $slowReads", slowReads.any { it in 600_000L..1_200_000L })
    }

    @Test
    fun shortIntervalStepsKeepAtLeastHalfTheRecurringSlotsWhileManyLongStepsAreOverdue() {
        // Eight 1 s steps would take 80% of the bus on their own and 50 long steps overload the rest,
        // so overdue long steps are always waiting; shortest-first alone would give the short steps
        // every slot.
        val reads = readsOverDelayedTransport(
            longIntervalSteps(50, intervalMs = 4_000L) + shortSteps(8),
            untilMs = 60_000L,
        )
        val recurring = reads.filter { it.second >= 8_000L }
        val shortShare = recurring.count { it.first.startsWith("short") }.toDouble() / recurring.size

        assertTrue("short steps got only $shortShare of the recurring slots", shortShare >= 0.45)
        assertTrue("long steps must keep getting slots, got ${1 - shortShare}", shortShare <= 0.65)
    }

    private fun shortSteps(count: Int) = (0 until count).map {
        ObdStepMessage(signalId = "short$it", moduleId = "m1", command = "22%04X".format(0x2000 + it), responseHeader = "77A", intervalMs = 1_000L, priority = false, runOnce = false)
    }

    @Test
    fun overloadedLongIntervalStepsAreAllStillReadWhileAShortStepKeepsItsCadence() {
        // 50 long steps x 100 ms = 5 s of reads per 4 s interval: more than the bus can serve.
        val reads = readsOverDelayedTransport(longIntervalSteps(50, intervalMs = 4_000L) + stepA, untilMs = 60_000L)
        val longCounts = reads.filter { it.first.startsWith("long") }.groupingBy { it.first }.eachCount()
        val shortReads = reads.filter { it.first == "sigA" }.map { it.second }
        val shortGaps = shortReads.zipWithNext { a, b -> b - a }

        assertEquals(50, longCounts.size)
        assertTrue("no long step may starve, got $longCounts", longCounts.values.all { it >= 8 })
        assertTrue("the short step must run from the start, first read at ${shortReads.first()}", shortReads.first() <= 200L)
        assertTrue("the short step must keep its 1 s cadence, got gaps $shortGaps", shortGaps.all { it <= 1200L })
    }

    /** A saturated bus: [surveyCount] 320 s steps that are always overdue, a continuously
     * refilled one-shot queue, and the given core steps. Returns the read times of every core
     * step by signal id. */
    private fun coreStepReadTimes(core: List<ObdStepMessage>, untilMs: Long): Map<String, List<Long>> {
        val oneShots = (0 until 4).map { oneShotOn(moduleA, "oneShot$it", 0x3000 + it) }
        val reads = readsOverDelayedTransport(
            core + longIntervalSteps(800, intervalMs = 320_000L),
            untilMs = untilMs,
            oneShots = oneShots,
            readDurationMs = 200L,
            refillOneShots = true,
            maxSteps = 400_000,
        )
        return reads.filter { r -> core.any { it.signalId == r.first } }
            .groupBy({ it.first }, { it.second })
    }

    private fun coreStep(id: String, did: Int, intervalMs: Long, priority: Boolean) =
        ObdStepMessage(signalId = id, moduleId = "m1", command = "22%04X".format(did), responseHeader = "77A", intervalMs = intervalMs, priority = priority, runOnce = false)

    private fun maxGapMs(times: List<Long>, untilMs: Long) = (listOf(0L) + times + untilMs).zipWithNext { a, b -> b - a }.max()

    @Test
    fun aPriorityStepIsReadWithinItsIntervalAmongManyOverdueSteps() {
        val hour = 3_600_000L
        val reads = coreStepReadTimes(listOf(coreStep("core600", 0x2F00, 600_000L, priority = true)), hour)

        val gap = maxGapMs(reads.getValue("core600"), hour)
        assertTrue("the 600 s priority step went unread for $gap ms", gap <= 720_000L)
    }

    @Test
    fun priorityStepsKeepTheirCadenceAmongManyOverdueSteps() {
        val hour = 3_600_000L
        val core = (0 until 3).map { coreStep("core60_$it", 0x2F10 + it, 60_000L, priority = true) }
        val reads = coreStepReadTimes(core, hour)

        for (step in core) {
            val gap = maxGapMs(reads.getValue(step.signalId), hour)
            assertTrue("${step.signalId} went unread for $gap ms", gap <= 90_000L)
        }
    }

    @Test
    fun withoutThePriorityFlagACoreStepIsScheduledLikeAnyOtherStep() {
        val hour = 3_600_000L
        val reads = coreStepReadTimes(listOf(coreStep("core600", 0x2F00, 600_000L, priority = false)), hour)

        val gap = maxGapMs(reads.getValue("core600"), hour)
        assertTrue("without the flag the step is expected to wait behind overdue steps, gap $gap ms", gap > 720_000L)
    }

    private val probe = ObdStepMessage(signalId = "probe", moduleId = "m1", command = "2218A0", responseHeader = "775", intervalMs = 120_000L, priority = false, runOnce = false)

    private fun followUp(signalId: String, command: String, moduleId: String = "m1") =
        ObdStepMessage(signalId = signalId, moduleId = moduleId, command = command, responseHeader = "775", intervalMs = 1_000L, priority = false, runOnce = false, followUpOf = "probe")

    private val tp1 = followUp("tp1", "2218A1")
    private val tp2 = followUp("tp2", "2218A2")
    private val tp3 = followUp("tp3", "2218A3")

    /** A single-frame positive answer from responder 775 to [command] carrying [payloadHex]. */
    private fun positiveReply(command: String, payloadHex: String = "0102"): String {
        val message = "62" + command.drop(2) + payloadHex
        return "775" + "%02X".format(message.length / 2) + message
    }

    private fun followUpReply(responses: Map<String, String?>): (String) -> String? = { command ->
        when {
            command in responses -> responses[command]
            command.startsWith("AT") -> "OK"
            else -> positiveReply(command)
        }
    }

    private fun followUpPoller(
        clock: FakeClock,
        session: CxCommandSession,
        oneShotQueueCapacity: Int = CxPoller.DEFAULT_ONE_SHOT_QUEUE_CAPACITY,
        runOnceLedger: CxRunOnceLedger = CxRunOnceLedger(),
        sink: (CxPollExchange) -> Unit,
    ) = CxPoller(
        session = session,
        clock = clock,
        modules = mapOf("m1" to moduleA, "m2" to moduleB),
        deadlineMs = 2000L,
        setupDeadlineMs = 2000L,
        maxReadsPerSecond = 10,
        monotonicBaseNs = 0L,
        oneShotQueueCapacity = oneShotQueueCapacity,
        runOnceLedger = runOnceLedger,
        sink = sink,
    )

    private class FollowUpRun(
        val clock: FakeClock,
        val poller: CxPoller,
        val transport: ScriptedTransport,
        val exchanges: MutableList<CxPollExchange>,
    ) {
        val reads: List<String> get() = transport.writes.filterNot { it.startsWith("AT") }
    }

    private fun followUpRun(
        responses: Map<String, String?> = emptyMap(),
        oneShotQueueCapacity: Int = CxPoller.DEFAULT_ONE_SHOT_QUEUE_CAPACITY,
        runOnceLedger: CxRunOnceLedger = CxRunOnceLedger(),
        onExchange: (CxPollExchange) -> Unit = {},
    ): FollowUpRun {
        val clock = FakeClock()
        val transport = ScriptedTransport(followUpReply(responses))
        val session = CxCommandSession(transport, clock)
        transport.session = session
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = followUpPoller(clock, session, oneShotQueueCapacity, runOnceLedger) {
            exchanges.add(it)
            onExchange(it)
        }
        return FollowUpRun(clock, poller, transport, exchanges)
    }

    @Test
    fun aPositiveProbeQueuesItsFollowUpsAsPriorityOneShotsAheadOfTheBacklogInPlanOrder() {
        val clock = FakeClock()
        val transport = HeldTransport(followUpReply(emptyMap()), held = setOf("2218A0"))
        val session = CxCommandSession(transport, clock)
        transport.session = session
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = followUpPoller(clock, session) { exchanges.add(it) }

        poller.start(listOf(probe, tp1, tp2, tp3))
        poller.enqueueOneShot(emptyList(), listOf(oneShotStepA, oneShotStepA.copy(signalId = "oneShotC", command = "222AC1")))
        transport.release()
        drive(clock, until = { exchanges.size >= 6 })
        poller.stop()

        assertEquals(listOf("probe", "tp1", "tp2", "tp3", "oneShotA", "oneShotC"), exchanges.map { it.signalId })
        assertEquals(listOf(false, true, true, true, true, true), exchanges.map { it.oneShot })
        assertEquals(listOf("2218A0", "2218A1", "2218A2", "2218A3", "222AC0", "222AC1"), transport.writes.filterNot { it.startsWith("AT") })
        assertTrue(exchanges.all { it.transport == ObdTransportStatusMessage.OK })
    }

    @Test
    fun aProbeAnswerThatIsNotAPositiveReplyQueuesNoFollowUps() {
        val answers = mapOf(
            "no data" to "NO DATA",
            "negative response" to "775037F2231",
            "positive without payload" to "775036218A0",
            "positive for another identifier" to "775056218A10102",
            "response pending only" to "775037F2278",
            "adapter error" to "CAN ERROR",
            "timeout" to null,
        )
        for ((name, answer) in answers) {
            val run = followUpRun(mapOf("2218A0" to answer))

            run.poller.start(listOf(probe, tp1, tp2, tp3))
            drive(run.clock, maxSteps = 200, until = { run.clock.now() >= 300_000L })
            run.poller.stop()

            assertEquals("$name: only the probe may be read", listOf("2218A0"), run.reads.distinct())
            assertEquals("$name: nothing queued", 0, run.poller.oneShotQueueDepth)
        }
    }

    @Test
    fun followUpsNeverRunOnTheirOwnSchedule() {
        val run = followUpRun(mapOf("2218A0" to "NO DATA"))

        run.poller.start(listOf(probe, tp1, tp2))
        drive(run.clock, maxSteps = 500, until = { run.clock.now() >= 1_200_000L })
        run.poller.stop()

        assertTrue("the probe must have run repeatedly", run.reads.count { it == "2218A0" } >= 5)
        assertEquals(listOf("2218A0"), run.reads.distinct())
    }

    @Test
    fun aFollowUpAlreadyWaitingIsNotQueuedASecondTime() {
        val run = followUpRun()
        val shortProbe = probe.copy(intervalMs = 100L)
        val onOtherModule = followUp("tp2", "2218A2", moduleId = "m2")

        run.poller.start(listOf(shortProbe, tp1, onOtherModule))
        drive(run.clock, until = { run.exchanges.count { it.signalId == "probe" } == 2 })

        assertEquals("tp2 still waits behind the second probe, tp1 is queued again", 2, run.poller.oneShotQueueDepth)
        drive(run.clock, until = { run.exchanges.size >= 4 })
        run.poller.stop()
        assertEquals(listOf("probe", "tp1", "probe", "tp2"), run.exchanges.take(4).map { it.signalId })
    }

    @Test
    fun aPositiveOneShotProbeQueuesItsFollowUpsAheadOfTheOtherQueuedOneShots() {
        val run = followUpRun()
        val oneShotProbe = probe.copy(intervalMs = 0L)

        run.poller.start(emptyList())
        run.poller.enqueueOneShot(emptyList(), listOf(oneShotProbe, oneShotStepA, tp1, tp2))
        drive(run.clock, until = { run.exchanges.size >= 4 })
        run.poller.stop()

        assertEquals(listOf("probe", "tp1", "tp2", "oneShotA"), run.exchanges.map { it.signalId })
        assertTrue(run.exchanges.all { it.oneShot })
    }

    @Test
    fun aOneShotProbeWithoutAPositiveReplyReportsItsBatchFollowUpsCancelledAtOnce() {
        val answers = mapOf(
            "no data" to "NO DATA",
            "negative response" to "775037F2231",
            "timeout" to null,
        )
        for ((name, answer) in answers) {
            val run = followUpRun(mapOf("2218A0" to answer))

            run.poller.start(emptyList())
            run.poller.enqueueOneShot(emptyList(), listOf(probe.copy(intervalMs = 0L), tp1, tp2))
            drive(run.clock, maxSteps = 100, until = { run.exchanges.size >= 3 })
            run.poller.stop()

            assertEquals("$name: only the probe is read", listOf("2218A0"), run.reads)
            assertEquals("$name: one result each", listOf("probe", "tp1", "tp2"), run.exchanges.map { it.signalId })
            assertEquals(
                "$name: follow-ups cancelled",
                listOf(ObdTransportStatusMessage.CANCELLED, ObdTransportStatusMessage.CANCELLED),
                run.exchanges.drop(1).map { it.transport },
            )
            assertTrue(run.exchanges.drop(1).all { it.oneShot && it.responseText == null && it.rawBytes.isEmpty() })
        }
    }

    @Test
    fun aOneShotProbeWhoseModuleSetupFailsReportsItsBatchFollowUpsCancelled() {
        val run = followUpRun(mapOf("ATSH720" to "?"))

        run.poller.start(emptyList())
        run.poller.enqueueOneShot(emptyList(), listOf(probe.copy(intervalMs = 0L, moduleId = "m2"), tp1))

        assertEquals(
            listOf("probe" to ObdTransportStatusMessage.WRITE_FAILED, "tp1" to ObdTransportStatusMessage.CANCELLED),
            run.exchanges.map { it.signalId to it.transport },
        )
        run.poller.stop()
    }

    @Test
    fun stoppingThePollerReportsTheBatchFollowUpsOfAQueuedProbeCancelledToo() {
        val clock = FakeClock()
        val transport = HeldTransport(followUpReply(emptyMap()), held = setOf("222AC0"))
        val session = CxCommandSession(transport, clock)
        transport.session = session
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = followUpPoller(clock, session) { exchanges.add(it) }

        poller.start(listOf(oneShotStepA.copy(signalId = "held", intervalMs = 600_000L)))
        poller.enqueueOneShot(emptyList(), listOf(probe.copy(intervalMs = 0L), tp1, tp2))
        poller.stop()

        assertEquals(listOf("probe", "tp1", "tp2"), exchanges.map { it.signalId })
        assertTrue(exchanges.all { it.transport == ObdTransportStatusMessage.CANCELLED && it.oneShot })
    }

    @Test
    fun followUpsOfAOneShotProbeDoNotCountAgainstTheQueueCapacity() {
        val run = followUpRun(oneShotQueueCapacity = 1)

        run.poller.start(emptyList())

        assertEquals(
            ObdOneShotEnqueueResultMessage.ACCEPTED,
            run.poller.enqueueOneShot(emptyList(), listOf(probe.copy(intervalMs = 0L), tp1, tp2, tp3)),
        )
    }

    @Test
    fun followUpsThatDoNotFitTheQueueAreReportedCancelledAndTheBacklogIsKept() {
        val clock = FakeClock()
        val transport = HeldTransport(followUpReply(emptyMap()), held = setOf("2218A0"))
        val session = CxCommandSession(transport, clock)
        transport.session = session
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = followUpPoller(clock, session, oneShotQueueCapacity = 2) { exchanges.add(it) }

        poller.start(listOf(probe, tp1, tp2, tp3))
        poller.enqueueOneShot(emptyList(), listOf(oneShotStepA, oneShotStepA.copy(signalId = "oneShotC", command = "222AC1")))
        transport.release()

        assertEquals(2, poller.oneShotQueueDepth)
        val dropped = exchanges.filter { it.transport == ObdTransportStatusMessage.CANCELLED }
        assertEquals(listOf("tp1", "tp2", "tp3"), dropped.map { it.signalId })
        assertTrue(dropped.all { it.oneShot && it.responseText == null && it.rawBytes.isEmpty() })

        drive(clock, until = { exchanges.size >= 6 })
        poller.stop()
        assertEquals(listOf("oneShotA", "oneShotC"), exchanges.drop(4).map { it.signalId })
    }

    @Test
    fun aFollowUpResultIsWrittenToTheBufferWithItsOwnSignalId() {
        val file = tempFolder.newFile("followUp.jsonl")
        val writer = CxBufferWriter(file.absolutePath, 1_000_000L)
        writer.writeHeader("s", "fmt", "p", 1L, "tb", 0L)
        val run = followUpRun { exchange ->
            writer.appendExchange(
                signalId = exchange.signalId,
                requestStartedUtcMs = exchange.requestedAtEpochMs,
                receivedUtcMs = exchange.receivedAtEpochMs,
                monotonicStartNs = exchange.monotonicElapsedNs - exchange.durationNs,
                durationNs = exchange.durationNs,
                timebaseId = "tb",
                rawBytes = exchange.rawBytes,
                transport = CxRecordingService.transportWireName(exchange.transport),
                oneShot = exchange.oneShot,
            )
        }

        run.poller.start(listOf(probe, tp1, tp2))
        drive(run.clock, until = { run.exchanges.size >= 3 })
        run.poller.stop()
        writer.close()

        val lines = file.readLines().drop(1).map(::JSONObject)
        assertEquals(listOf("probe", "tp1", "tp2"), lines.map { it.getString("signalId") })
        assertEquals(listOf("ok", "ok", "ok"), lines.map { it.getString("transport") })
        assertFalse(lines[0].has("oneShot"))
        assertTrue(lines[1].getBoolean("oneShot") && lines[2].getBoolean("oneShot"))
    }

    @Test
    fun aFollowUpIsShownByTheLiveViewLikeAPlannedStep() {
        val run = followUpRun()

        run.poller.start(listOf(probe, tp1))
        drive(run.clock, until = { run.exchanges.size >= 2 })
        run.poller.stop()

        assertEquals(positiveReply("2218A1"), run.poller.latestSuccessful.getValue("tp1").rawResponseText)
    }

    private val dtcMemory = ObdStepMessage(signalId = "dtc", moduleId = "m1", command = "1902FF", responseHeader = "775", intervalMs = 0L, priority = false, runOnce = true)
    private val dtcMemory2 = dtcMemory.copy(signalId = "dtc2", command = "1902AF")

    @Test
    fun aRunOnceStepRunsRightAfterTheFirstRecurringReadAheadOfOrdinaryOneShotsAndNeverAgain() {
        val clock = FakeClock()
        val held = mutableSetOf("222AB8")
        val transport = HeldTransport(followUpReply(emptyMap()), held)
        val session = CxCommandSession(transport, clock)
        transport.session = session
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = followUpPoller(clock, session) { exchanges.add(it) }

        poller.start(listOf(stepA, dtcMemory, dtcMemory2))
        poller.enqueueOneShot(emptyList(), listOf(oneShotStepA))
        held.clear()
        transport.release()
        drive(clock, until = { exchanges.size >= 4 })
        assertEquals(listOf("sigA", "dtc", "dtc2", "oneShotA"), exchanges.take(4).map { it.signalId })
        assertEquals(listOf(false, true, true, true), exchanges.take(4).map { it.oneShot })

        drive(clock, maxSteps = 500, until = { clock.now() >= 600_000L })
        poller.stop()

        assertEquals(1, transport.writes.count { it == "1902FF" })
        assertEquals(1, transport.writes.count { it == "1902AF" })
        assertTrue("the recurring step keeps its schedule", transport.writes.count { it == "222AB8" } > 100)
        assertEquals(1, exchanges.count { it.signalId == "dtc" })
    }

    @Test
    fun aRunOnceStepsResultIsShownByTheLiveViewLikeAPlannedStep() {
        val run = followUpRun()

        run.poller.start(listOf(stepA, dtcMemory))
        drive(run.clock, until = { run.exchanges.size >= 2 })
        run.poller.stop()

        assertEquals(positiveReply("1902FF"), run.poller.latestSuccessful.getValue("dtc").rawResponseText)
    }

    @Test
    fun aRunOnceStepIsNotRunAgainWhenALaterPollerOfTheSameRecordingStarts() {
        val clock = FakeClock()
        val transport = ScriptedTransport(followUpReply(emptyMap()))
        val session = CxCommandSession(transport, clock)
        transport.session = session
        val ledger = CxRunOnceLedger()
        val exchanges = mutableListOf<CxPollExchange>()

        val first = followUpPoller(clock, session, runOnceLedger = ledger) { exchanges.add(it) }
        first.start(listOf(stepA, dtcMemory))
        drive(clock, until = { exchanges.any { it.signalId == "dtc" } })
        first.stop()
        val second = followUpPoller(clock, session, runOnceLedger = ledger) { exchanges.add(it) }
        second.start(listOf(stepA, dtcMemory))
        drive(clock, maxSteps = 200, until = { clock.now() >= 60_000L })
        second.stop()

        assertTrue(ledger.isDone("dtc"))
        assertEquals(1, transport.writes.count { it == "1902FF" })
        assertEquals(1, exchanges.count { it.signalId == "dtc" })
    }

    @Test
    fun aRunOnceStepStillWaitingWhenThePollerStopsIsReportedCancelledAndRunsOnTheNextOne() {
        val clock = FakeClock()
        val transport = HeldTransport(followUpReply(emptyMap()), held = setOf("222AB8"))
        val session = CxCommandSession(transport, clock)
        transport.session = session
        val ledger = CxRunOnceLedger()
        val exchanges = mutableListOf<CxPollExchange>()

        val first = followUpPoller(clock, session, runOnceLedger = ledger) { exchanges.add(it) }
        first.start(listOf(stepA, dtcMemory))
        first.stop()

        assertEquals(listOf("dtc"), exchanges.map { it.signalId })
        assertEquals(ObdTransportStatusMessage.CANCELLED, exchanges.single().transport)
        assertTrue(exchanges.single().oneShot && exchanges.single().rawBytes.isEmpty())
        assertFalse(ledger.isDone("dtc"))

        val next = followUpRun(runOnceLedger = ledger)
        next.poller.start(listOf(stepA, dtcMemory))
        drive(next.clock, until = { next.exchanges.size >= 2 })
        next.poller.stop()

        assertEquals(ObdTransportStatusMessage.OK, next.exchanges.single { it.signalId == "dtc" }.transport)
        assertTrue(ledger.isDone("dtc"))
    }

    @Test
    fun aRunOnceStepInFlightWhenThePollerStopsIsReportedCancelledOnceAndRunsOnTheNextOne() {
        val clock = FakeClock()
        val transport = HeldTransport(followUpReply(emptyMap()), held = setOf("1902FF"))
        val session = CxCommandSession(transport, clock)
        transport.session = session
        val ledger = CxRunOnceLedger()
        val exchanges = mutableListOf<CxPollExchange>()

        val first = followUpPoller(clock, session, runOnceLedger = ledger) { exchanges.add(it) }
        first.start(listOf(stepA, dtcMemory))
        drive(clock, until = { "1902FF" in transport.writes })
        first.stop()
        transport.release()

        assertEquals(listOf("1902FF"), transport.writes.filter { it.startsWith("19") })
        val dtc = exchanges.filter { it.signalId == "dtc" }
        assertEquals("the late answer must not add a second result", 1, dtc.size)
        assertEquals(ObdTransportStatusMessage.CANCELLED, dtc.single().transport)
        assertTrue(dtc.single().oneShot && dtc.single().rawBytes.isEmpty())
        assertFalse(ledger.isDone("dtc"))

        val next = followUpRun(runOnceLedger = ledger)
        next.poller.start(listOf(stepA, dtcMemory))
        drive(next.clock, until = { next.exchanges.size >= 2 })
        next.poller.stop()

        assertEquals(1, next.reads.count { it == "1902FF" })
        assertTrue(ledger.isDone("dtc"))
    }

    @Test
    fun anInFlightOneShotAndTheFollowUpsOfAnInFlightBatchProbeAreReportedCancelledOnStop() {
        val clock = FakeClock()
        val transport = HeldTransport(followUpReply(emptyMap()), held = setOf("2218A0", "222AC0"))
        val session = CxCommandSession(transport, clock)
        transport.session = session
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = followUpPoller(clock, session) { exchanges.add(it) }

        poller.start(emptyList())
        poller.enqueueOneShot(emptyList(), listOf(probe.copy(intervalMs = 0L), tp1, tp2, oneShotStepA))
        poller.stop()
        transport.release()

        assertEquals(listOf("probe", "tp1", "tp2", "oneShotA"), exchanges.map { it.signalId })
        assertTrue(exchanges.all { it.transport == ObdTransportStatusMessage.CANCELLED && it.oneShot })
    }

    @Test
    fun aRunOnceStepThatTimedOutCountsAsRun() {
        val ledger = CxRunOnceLedger()
        val run = followUpRun(mapOf("1902FF" to null), runOnceLedger = ledger)

        run.poller.start(listOf(dtcMemory))
        drive(run.clock, until = { run.exchanges.isNotEmpty() })
        run.poller.stop()

        assertEquals(ObdTransportStatusMessage.TIMEOUT, run.exchanges.single().transport)
        assertTrue(ledger.isDone("dtc"))
    }

    @Test
    fun aRunOnceStepsLinkLevelOutcomeDoesNotCountAsRun() {
        class Scenario(val name: String, val expected: ObdTransportStatusMessage, val provoke: (FlakyTransport, CxCommandSession) -> Unit)
        val scenarios = listOf(
            Scenario("write failed", ObdTransportStatusMessage.WRITE_FAILED) { transport, _ -> transport.unwritable.add("1902FF") },
            Scenario("disconnected", ObdTransportStatusMessage.DISCONNECTED) { transport, session ->
                transport.responseFor = { command -> if (command == "1902FF") null else "OK" }
                transport.afterWrite = { command -> if (command == "1902FF") session.onDisconnected() }
            },
            Scenario("cancelled", ObdTransportStatusMessage.CANCELLED) { transport, session ->
                transport.responseFor = { command -> if (command == "1902FF") null else "OK" }
                transport.afterWrite = { command -> if (command == "1902FF") session.cancel() }
            },
        )
        for (scenario in scenarios) {
            val clock = FakeClock()
            val transport = FlakyTransport { "OK" }
            val session = CxCommandSession(transport, clock)
            transport.session = session
            val ledger = CxRunOnceLedger()
            val exchanges = mutableListOf<CxPollExchange>()
            scenario.provoke(transport, session)

            val poller = followUpPoller(clock, session, runOnceLedger = ledger) { exchanges.add(it) }
            poller.start(listOf(dtcMemory))
            poller.stop()

            assertEquals(scenario.name, scenario.expected, exchanges.first { it.signalId == "dtc" }.transport)
            assertFalse(scenario.name, ledger.isDone("dtc"))
        }
    }

    @Test
    fun aRunOnceStepWhoseModuleSetupFailedRunsAgainAfterTheNextSuccessfulReadOnTheSamePoller() {
        val responses = mutableMapOf<String, String?>("ATSH720" to "?")
        val ledger = CxRunOnceLedger()
        val run = followUpRun(responses, runOnceLedger = ledger)
        val onOtherModule = dtcMemory.copy(moduleId = "m2")

        run.poller.start(listOf(stepA, onOtherModule))
        drive(run.clock, until = { run.exchanges.any { it.signalId == "dtc" } })
        assertEquals(ObdTransportStatusMessage.WRITE_FAILED, run.exchanges.single { it.signalId == "dtc" }.transport)
        assertEquals("setup failures show in the live view", ObdTransportStatusMessage.WRITE_FAILED, run.poller.latestExchanges.getValue("dtc").transport)
        assertFalse(ledger.isDone("dtc"))

        responses.remove("ATSH720")
        drive(run.clock, maxSteps = 100, until = { run.exchanges.count { it.signalId == "dtc" } >= 2 })
        run.poller.stop()

        assertEquals(
            listOf(ObdTransportStatusMessage.WRITE_FAILED, ObdTransportStatusMessage.OK),
            run.exchanges.filter { it.signalId == "dtc" }.map { it.transport },
        )
        assertTrue(ledger.isDone("dtc"))
    }

    @Test
    fun aRunOnceStepWhoseModuleSetupFailedRunsAgainAfterAResyncWithoutAnyOtherRead() {
        val responses = mutableMapOf<String, String?>("ATSH720" to "?")
        val ledger = CxRunOnceLedger()
        val run = followUpRun(responses, runOnceLedger = ledger)

        run.poller.start(listOf(dtcMemory.copy(moduleId = "m2")))
        drive(run.clock, maxSteps = 20)
        assertEquals(1, run.exchanges.size)
        assertFalse(ledger.isDone("dtc"))

        responses.remove("ATSH720")
        run.poller.resetActiveModule()
        drive(run.clock, maxSteps = 20, until = { run.exchanges.size >= 2 })
        run.poller.stop()

        assertEquals(ObdTransportStatusMessage.OK, run.exchanges.last().transport)
        assertTrue(ledger.isDone("dtc"))
    }

    @Test
    fun aRunOnceStepThatKeepsFailingIsAttemptedAtMostThreeTimesPerRecording() {
        val ledger = CxRunOnceLedger()
        val run = followUpRun(mapOf("ATSH720" to "?"), runOnceLedger = ledger)

        run.poller.start(listOf(stepA, dtcMemory.copy(moduleId = "m2")))
        drive(run.clock, maxSteps = 500, until = { run.clock.now() >= 60_000L })
        run.poller.stop()

        assertEquals(
            List(3) { ObdTransportStatusMessage.WRITE_FAILED },
            run.exchanges.filter { it.signalId == "dtc" }.map { it.transport },
        )
        assertEquals(3, run.transport.writes.count { it == "ATSH720" })
        assertTrue("given up on, so it counts as done", ledger.isDone("dtc"))

        val next = followUpRun(runOnceLedger = ledger)
        next.poller.start(listOf(dtcMemory))
        drive(next.clock, maxSteps = 20)
        next.poller.stop()
        assertTrue("a later poller of the recording leaves it alone", next.exchanges.isEmpty())
    }

    @Test
    fun theFollowUpsOfARunOnceProbeSurviveALinkLossBetweenTheProbeAndTheirReads() {
        val clock = FakeClock()
        val transport = HeldTransport(followUpReply(emptyMap()), held = setOf("2218A1"))
        val session = CxCommandSession(transport, clock)
        transport.session = session
        val ledger = CxRunOnceLedger()
        val exchanges = mutableListOf<CxPollExchange>()
        val plan = listOf(probe.copy(intervalMs = 0L, runOnce = true), tp1, tp2)

        val first = followUpPoller(clock, session, runOnceLedger = ledger) { exchanges.add(it) }
        first.start(plan)
        drive(clock, until = { "2218A1" in transport.writes })
        first.stop()

        assertEquals(listOf("probe", "tp1", "tp2"), exchanges.map { it.signalId })
        assertEquals(listOf(ObdTransportStatusMessage.OK, ObdTransportStatusMessage.CANCELLED, ObdTransportStatusMessage.CANCELLED), exchanges.map { it.transport })

        val next = followUpRun(runOnceLedger = ledger)
        next.poller.start(plan)
        drive(next.clock, until = { next.exchanges.size >= 2 })
        next.poller.stop()

        assertEquals("the probe is not read again", listOf("2218A1", "2218A2"), next.reads)
        assertTrue(next.exchanges.all { it.transport == ObdTransportStatusMessage.OK })
    }

    @Test
    fun aRunOnceProbeQueuesItsFollowUpsOnAPositiveReply() {
        val run = followUpRun()

        run.poller.start(listOf(probe.copy(intervalMs = 0L, runOnce = true), tp1, tp2))
        drive(run.clock, maxSteps = 100, until = { run.clock.now() >= 300_000L })
        run.poller.stop()

        assertEquals(listOf("probe", "tp1", "tp2"), run.exchanges.map { it.signalId })
        assertEquals(listOf("2218A0", "2218A1", "2218A2"), run.reads)
    }

    @Test
    fun runOnceStepsThatDoNotFitTheQueueAreReportedCancelled() {
        val run = followUpRun(oneShotQueueCapacity = 1)

        run.poller.start(listOf(dtcMemory, dtcMemory2))
        run.poller.stop()

        assertEquals(listOf("dtc", "dtc2"), run.exchanges.map { it.signalId })
        assertTrue(run.exchanges.all { it.transport == ObdTransportStatusMessage.CANCELLED && it.oneShot })
        assertTrue(run.reads.isEmpty())
    }

    @Test
    fun runOnceStepsTakeNoPartInIdleVehicleDetectionOrQuietBackoff() {
        val clock = FakeClock()
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK", "222AB8" to "NO DATA", "1902FF" to "775025901")
        var idleCalls = 0
        val exchanges = mutableListOf<CxPollExchange>()
        val poller = buildPoller(
            responses,
            clock,
            idleVehicleStopAfterMs = 5000L,
            onIdleVehicleDetected = { idleCalls++ },
            sink = { exchanges.add(it) },
        )

        poller.start(listOf(stepA, dtcMemory))
        drive(clock, maxSteps = 200, until = { idleCalls > 0 })

        assertEquals(1, idleCalls)
        assertEquals(1, exchanges.count { it.signalId == "dtc" })
    }

    @Test
    fun aRunOnceStepDoesNotCountAsAStepOfItsModuleForQuietBackoff() {
        val clock = FakeClock()
        val responses = mutableMapOf<String, String?>("ATSP6" to "OK", "222AB8" to "NO DATA", "1902FF" to "775025901")
        val readsAtMs = mutableListOf<Pair<String, Long>>()
        val poller = buildPoller(responses, clock, sink = { readsAtMs.add(it.signalId to clock.now()) }, quietModuleBackoffMs = 600_000L)

        poller.start(listOf(stepA, dtcMemory))
        drive(clock, maxSteps = 100, until = { clock.now() >= 30_000L })
        poller.stop()

        val early = readsAtMs.filter { it.second < 30_000L }.map { it.first }
        assertEquals("one NO DATA already quiets a module with a single recurring step", 1, early.count { it == "sigA" })
        assertEquals(1, early.count { it == "dtc" })
    }

    private val chassis = ObdGatedGroupMessage(groupId = "chassis", settleMs = 6_000L, recoverMs = 46_000L, maxOpenMs = 3_000L)
    private val gatedTyres = appModule("tyres", requestHeader = "70B", responseHeader = "775").copy(gatedGroupId = "chassis")
    private val gatedBrakes = appModule("brakes", requestHeader = "713", responseHeader = "77D").copy(gatedGroupId = "chassis")
    private val shutter = appModule("motor", requestHeader = "7E0", responseHeader = "7E8").copy(shutsGatedGroupIds = listOf("chassis"))
    private val bystander = appModule("gateway", requestHeader = "710", responseHeader = "77A")

    /** A run with a gated step every minute next to a shutting and a bystander step every
     * second. */
    private fun gatedRun(
        group: ObdGatedGroupMessage = chassis,
        gatedIntervalMs: Long = 60_000L,
        replyOf: (String) -> String? = { null },
        gatedGroups: CxGatedGroups = CxGatedGroups(listOf(group)),
        clock: FakeClock = FakeClock(),
    ) = EcuRun(listOf(gatedTyres, gatedBrakes, shutter, bystander), gatedGroups = gatedGroups, replyOf = replyOf, clock = clock).also {
        it.poller.start(
            listOf(
                stepOn(gatedTyres, "tyre", 0x18A0, intervalMs = gatedIntervalMs),
                stepOn(shutter, "speed", 0xF40D, intervalMs = 1_000L),
                stepOn(bystander, "energy", 0x2AB8, intervalMs = 1_000L),
            ),
        )
    }

    @Test
    fun aGatedStepIsReadOnlyOnceTheModuleThatShutsItsGroupHasSettledAndOtherModulesAreReadOn() {
        val run = gatedRun()
        run.driveUntil(70_000L)

        val tyre = run.issuedAt("2218A0")
        assertEquals("never shut at start, the group is read first; then once per interval", 2, tyre.size)
        assertEquals(0L, tyre[0])
        val lastShutting = run.issuedUnder("7E0").last { it < tyre[1] }
        assertTrue("due at 60 s, read ${tyre[1] - lastShutting} ms after the last shutting read", tyre[1] - lastShutting >= 6_000L)
        assertTrue("the step is not held longer than the settle time, read at ${tyre[1]}", tyre[1] <= 60_000L + 6_000L + 200L)
        val bystanderMeanwhile = run.issuedUnder("710").count { it in lastShutting..tyre[1] }
        assertTrue("the bystander keeps its cadence while the group settles, $bystanderMeanwhile reads", bystanderMeanwhile >= 5)
        val resumed = run.issuedUnder("7E0").first { it > tyre[1] }
        assertTrue("the shutting module is read again ${resumed - tyre[1]} ms after the burst", resumed - tyre[1] <= 100L + CxPoller.BURST_LINGER_MS + 200L)
    }

    @Test
    fun aGroupIsNotReadAgainBeforeItHasRecoveredFromTheFirstShuttingReadAfterItsBurst() {
        val run = gatedRun()
        run.driveUntil(5_000L)
        val shutAt = run.issuedUnder("7E0").first()
        run.poller.enqueueOneShot(emptyList(), listOf(oneShotOn(gatedTyres, "slot", 0x18A1)))
        run.driveUntil(60_000L)

        val slot = run.issuedAt("2218A1").single()
        assertTrue("read at $slot, shut at $shutAt", slot >= shutAt + 46_000L)
        val lastShutting = run.issuedUnder("7E0").last { it < slot }
        assertTrue("read ${slot - lastShutting} ms after the last shutting read", slot - lastShutting >= 6_000L)
        assertTrue("held no longer than needed, read at $slot", slot <= shutAt + 46_000L + 300L)
    }

    @Test
    fun aGatedReadWithoutAnAnswerShutsItsGroupForTheRecoveryTime() {
        val run = gatedRun(gatedIntervalMs = 10_000L, replyOf = { if (it == "2218A0") "NO DATA" else null })
        run.driveUntil(100_000L)

        val tyre = run.issuedAt("2218A0")
        assertEquals("one attempt per recovery time, not per interval: $tyre", 3, tyre.size)
        assertTrue(tyre.zipWithNext().all { (a, b) -> b - a >= 46_000L })
        val shutting = run.issuedUnder("7E0")
        assertTrue("the shutting module is read right after the failed attempt", shutting.first() <= 300L)
        assertEquals("and held back only while the group settles", 2, shutting.zipWithNext().count { (a, b) -> b - a >= 6_000L })
    }

    @Test
    fun aBurstEndsAfterItsLongestTimeAndTheRestWaitsForTheNextOne() {
        val run = gatedRun()
        run.poller.enqueueOneShot(emptyList(), (0 until 60).map { oneShotOn(gatedBrakes, "brake$it", 0x0300 + it) })
        run.driveUntil(120_000L)

        val brakes = run.issuedUnder("713")
        assertEquals(60, brakes.size)
        val bursts = brakes.fold(mutableListOf<MutableList<Long>>()) { acc, at ->
            if (acc.isEmpty() || at - acc.last().last() > 1_000L) acc.add(mutableListOf(at)) else acc.last().add(at)
            acc
        }
        assertEquals("thirty reads of 100 ms fit a burst, which the tyre step shares when it is due before the next", listOf(29, 29, 2), bursts.map { it.size })
        assertTrue("no burst outlasts its longest time", bursts.all { it.last() - it.first() <= 3_000L })
        assertTrue("every burst waits for the recovery", bursts.zipWithNext().all { (a, b) -> b.first() - a.last() >= 46_000L })
        val speedGaps = run.timesOf("speed").zipWithNext { a, b -> b - a }
        assertTrue("the shutting step waits for settling and one burst at most: ${speedGaps.max()}", speedGaps.max() <= 6_000L + 3_000L + 1_500L)
        val energyGaps = run.timesOf("energy").zipWithNext { a, b -> b - a }
        assertTrue("a bystander waits for one burst at most: ${energyGaps.max()}", energyGaps.max() <= 3_000L + 1_500L)
    }

    @Test
    fun oneShotsForAShutGroupDoNotHoldUpTheOnesQueuedBehindThem() {
        val run = gatedRun()
        run.driveUntil(2_000L)
        run.poller.enqueueOneShot(
            emptyList(),
            (0 until 3).map { oneShotOn(gatedBrakes, "brake$it", 0x0300 + it) } + (0 until 5).map { oneShotOn(bystander, "scan$it", 0x1000 + it) },
        )
        run.driveUntil(4_000L)

        assertEquals(5, run.reads.count { it.first.startsWith("scan") })
        assertEquals(0, run.reads.count { it.first.startsWith("brake") })
        run.driveUntil(60_000L)
        assertEquals(listOf("brake0", "brake1", "brake2"), run.readOrder.filter { it.startsWith("brake") })
    }

    @Test
    fun aOneShotQueuedRightAfterTheLastReadOfABurstStillBelongsToIt() {
        val run = gatedRun()
        run.driveUntilReads(1)
        run.clock.advanceTo(run.clock.now() + CxPoller.BURST_LINGER_MS - 100L)
        run.poller.enqueueOneShot(emptyList(), listOf(oneShotOn(gatedTyres, "slot", 0x18A1)))
        run.driveUntil(2_000L)

        val slot = run.issuedAt("2218A1").single()
        assertTrue("read within the burst, at $slot", slot <= 100L + CxPoller.BURST_LINGER_MS)
        assertTrue("no shutting read before it", run.issuedUnder("7E0").none { it < slot })
    }

    @Test
    fun aOneShotBatchModuleCanJoinAGatedGroupOfThePlan() {
        val run = gatedRun()
        run.driveUntil(2_000L)
        val steering = appModule("steering", requestHeader = "712", responseHeader = "77C").copy(gatedGroupId = "chassis")
        run.poller.enqueueOneShot(listOf(steering), listOf(oneShotOn(steering, "angle", 0x0400)))
        run.driveUntil(60_000L)

        val angle = run.issuedAt("220400").single()
        assertTrue("read at $angle", angle >= 46_000L)
    }

    @Test
    fun aOneShotBatchThatNamesAPlanModuleAgainWithoutItsRolesLeavesThemInPlace() {
        val run = gatedRun()
        run.driveUntil(58_500L)
        val plainShutter = appModule("motor", requestHeader = "7E0", responseHeader = "7E8")
        val plainTyres = appModule("tyres", requestHeader = "70B", responseHeader = "775")
        run.poller.enqueueOneShot(
            listOf(plainShutter, plainTyres),
            (0 until 40).map { oneShotOn(plainShutter, "scan$it", 0x1000 + it) } + oneShotOn(plainTyres, "slot", 0x18A1),
        )
        run.driveUntil(80_000L)

        val tyre = run.issuedAt("2218A0")[1]
        val slot = run.issuedAt("2218A1").single()
        assertTrue("the slot read shares the burst of the tyre step, at $slot and $tyre", kotlin.math.abs(slot - tyre) <= 300L)
        val lastShutting = run.issuedUnder("7E0").last { it < tyre }
        assertTrue("the one-shots on the shutting module wait like its steps: ${tyre - lastShutting} ms", tyre - lastShutting >= 6_000L)
        assertEquals(40, run.reads.count { it.first.startsWith("scan") })
    }

    @Test
    fun theFirstReadOnEachModuleOfABurstGetsTheGroupsTimingAndTheNextOneTheUsualTimingBack() {
        val clock = FakeClock()
        val group = chassis.copy(firstReadSetup = listOf("ATAT0", "ATST7D"))
        val (poller, transport) = setupTrackingPoller(
            listOf(gatedTyres, gatedBrakes),
            clock,
            timingDefaults = CxPoller.timingAfterInit(listOf("ATZ", "ATST19")),
            gatedGroups = listOf(group),
        )

        poller.start(
            listOf(
                stepOn(gatedTyres, "slot0", 0x18A0, intervalMs = 600_000L),
                stepOn(gatedTyres, "slot1", 0x18A1, intervalMs = 600_000L),
                stepOn(gatedBrakes, "brake", 0x0300, intervalMs = 600_001L),
            ),
        )
        drive(clock, until = { "220300" in transport.writes })

        assertEquals(
            appModuleSetup("70B", "775") + listOf("ATAT0", "ATST7D", "2218A0", "ATAT1", "ATST19", "2218A1") +
                listOf("ATSH713", "ATCRA77D", "ATFCSH713", "ATAT0", "ATST7D", "220300"),
            transport.writes,
        )
    }

    @Test
    fun aPollerThatTakesOverInARecordingKnowsThatTheGroupWasShutSecondsAgo() {
        val clock = FakeClock()
        val groups = CxGatedGroups(listOf(chassis))
        val first = gatedRun(gatedGroups = groups, clock = clock)
        first.driveUntil(10_000L)
        val shutAt = first.issuedUnder("7E0").first()
        first.poller.stop()

        val second = gatedRun(gatedGroups = groups, clock = clock)
        second.driveUntil(70_000L)

        val tyre = second.issuedAt("2218A0").first()
        assertTrue("due at once on the new connection, read at $tyre", tyre >= shutAt + 46_000L)
        val lastShutting = second.issuedUnder("7E0").last { it < tyre }
        assertTrue("read ${tyre - lastShutting} ms after the last shutting read", tyre - lastShutting >= 6_000L)
    }

    @Test
    fun stepsOfTheGroupThatComeDueBeforeItCanBeReadAgainShareTheBurst() {
        val run = EcuRun(listOf(gatedTyres, gatedBrakes, shutter), gatedGroups = CxGatedGroups(listOf(chassis)))
        run.poller.start(
            listOf(
                stepOn(gatedTyres, "tyre", 0x18A0, intervalMs = 60_000L),
                stepOn(gatedBrakes, "brake", 0x0300, intervalMs = 60_000L),
                stepOn(shutter, "speed", 0xF40D, intervalMs = 1_000L),
            ),
        )
        run.driveUntil(300_000L)

        val tyre = run.issuedAt("2218A0")
        val brake = run.issuedAt("220300")
        assertEquals("one read per burst: $brake", tyre.size, brake.size)
        assertTrue("the brake step, due half an interval later, is read with the tyre step", tyre.zip(brake).all { (a, b) -> kotlin.math.abs(a - b) <= 500L })
        assertTrue("both keep about their interval: $tyre", tyre.size >= 5 && tyre.zipWithNext().all { (a, b) -> b - a <= 60_000L + 6_000L + 500L })
    }

    @Test
    fun aStepIsReadAheadOfItsTimeOnlyOncePerBurst() {
        val run = EcuRun(listOf(gatedTyres, gatedBrakes), gatedGroups = CxGatedGroups(listOf(chassis)))
        run.poller.start(listOf(stepOn(gatedTyres, "tyre", 0x18A0, intervalMs = 60_000L), stepOn(gatedBrakes, "brake", 0x0300, intervalMs = 10_000L)))
        run.poller.enqueueOneShot(emptyList(), (0 until 20).map { oneShotOn(gatedTyres, "slot$it", 0x1000 + it) })
        run.driveUntil(2_500L)

        assertEquals("due at 5 s and read ahead once in a burst of two seconds", 1, run.issuedAt("220300").size)
    }

    @Test
    fun anUnansweredGatedReadCancelsTheOneShotsQueuedForItsModuleOnly() {
        val run = gatedRun(replyOf = { if (it == "220300") "NO DATA" else null })
        run.driveUntil(50_000L)
        run.poller.enqueueOneShot(
            emptyList(),
            (0 until 4).map { oneShotOn(gatedBrakes, "brake$it", 0x0300 + it) } + oneShotOn(gatedTyres, "slot", 0x18A1),
        )
        run.driveUntil(57_000L)

        val brakes = run.exchanges.filter { it.signalId.startsWith("brake") }
        assertEquals(listOf("brake0", "brake1", "brake2", "brake3"), brakes.map { it.signalId })
        assertEquals(ObdTransportStatusMessage.OK, brakes[0].transport)
        assertTrue(brakes.drop(1).all { it.transport == ObdTransportStatusMessage.CANCELLED })
        assertEquals("only the unanswered read went out", listOf("220300"), run.transport.writes.filter { it.startsWith("2203") })
        assertTrue("the other module's one-shot stays queued", run.issuedAt("2218A1").isEmpty())
        run.driveUntil(110_000L)
        assertEquals(1, run.issuedAt("2218A1").size)
    }

    @Test
    fun anAdapterMessageIsNoAnswer() {
        val run = gatedRun(gatedIntervalMs = 10_000L, replyOf = { if (it == "2218A0") "CAN ERROR" else null })
        run.driveUntil(60_000L)

        assertEquals("one attempt per recovery time", 2, run.issuedAt("2218A0").size)
    }

    @Test
    fun aReadThatShutsAnotherGroupEndsThatGroupsBurst() {
        val body = ObdGatedGroupMessage(groupId = "body", settleMs = 6_000L, recoverMs = 46_000L, maxOpenMs = 3_000L)
        val doors = appModule("doors", requestHeader = "74A", responseHeader = "7B4").copy(gatedGroupId = "body")
        val brakesShuttingBody = gatedBrakes.copy(shutsGatedGroupIds = listOf("body"))
        val run = EcuRun(listOf(doors, brakesShuttingBody), gatedGroups = CxGatedGroups(listOf(chassis, body)))
        run.poller.start(listOf(stepOn(doors, "lock", 0x0200, intervalMs = 600_000L)))
        run.driveUntilReads(1)
        run.poller.enqueueOneShot(emptyList(), listOf(oneShotOn(brakesShuttingBody, "brake", 0x0300)))
        run.driveUntilReads(2)
        val shutAt = run.issuedAt("220300").single()
        run.poller.enqueueOneShot(emptyList(), listOf(oneShotOn(doors, "handle", 0x0201)))
        run.driveUntil(60_000L)

        assertTrue("the body group was still lingering when the brake read went out", shutAt <= 100L + CxPoller.BURST_LINGER_MS)
        assertTrue("its next read waits for the recovery", run.issuedAt("220201").single() >= shutAt + 46_000L)
    }

    /** An adapter in front of a gateway that keeps the ECUs with the request headers [gated]
     * silent for 5.5 s after the start of every read under one of [shutting], and for 46 s
     * after a read on them it left unanswered and after the first shutting read that follows
     * an answered one. The first read on each gated ECU since the gate opened takes 400 ms
     * and is lost unless the adapter was last told `ATST7D`. Every read takes 100 ms
     * otherwise. */
    private class GatewayTransport(private val clock: FakeClock, private val gated: Set<String>, private val shutting: Set<String>) : CxCommandTransport {
        lateinit var session: CxCommandSession

        /** Every read on a gated ECU: command, time written, whether it was answered. */
        val gatedReads = mutableListOf<Triple<String, Long, Boolean>>()
        val shuttingReadsAt = mutableListOf<Long>()
        private var header: String? = null
        private var patient = false
        private var lastShuttingAt: Long? = null
        private var shutUntil = 0L
        private var answeredSinceShut = false
        private val awake = mutableSetOf<String>()

        override fun write(bytes: ByteArray): Boolean {
            val command = String(bytes, Charsets.US_ASCII).removeSuffix("\r")
            if (!command.startsWith("22")) {
                if (command.startsWith("ATSH")) header = command.removePrefix("ATSH")
                if (command.startsWith("ATST")) patient = command == "ATST7D"
                session.onNotification("OK\r>".toByteArray())
                return true
            }
            val now = clock.now()
            val ecu = header.orEmpty()
            var reply = "62${command.drop(2)}00"
            var durationMs = 100L
            if (ecu in shutting) {
                shuttingReadsAt.add(now)
                lastShuttingAt = now
                awake.clear()
                if (answeredSinceShut) {
                    answeredSinceShut = false
                    shutUntil = now + 46_000L
                }
            } else if (ecu in gated) {
                val first = ecu !in awake
                val settled = lastShuttingAt?.let { now - it >= 5_500L } ?: true
                val answered = settled && now >= shutUntil && (!first || patient)
                if (answered) {
                    answeredSinceShut = true
                    awake.add(ecu)
                    if (first) durationMs = 400L
                } else {
                    reply = "NO DATA"
                    answeredSinceShut = false
                    shutUntil = now + 46_000L
                    awake.clear()
                }
                gatedReads.add(Triple(command, now, answered))
            }
            clock.schedule(durationMs) { session.onNotification("$reply\r>".toByteArray()) }
            return true
        }
    }

    /** Ten minutes of a busy plan against a [GatewayTransport]: gated steps and one-shots on
     * three ECUs next to steps and one-shots on two shutting ECUs and a bystander. Returns the
     * transport and every completed read. */
    private fun busyPlanBehindAGateway(maxReadsPerSecond: Int): Pair<GatewayTransport, List<Pair<String, Long>>> {
        val clock = FakeClock()
        val steering = appModule("steering", requestHeader = "712", responseHeader = "77C").copy(gatedGroupId = "chassis")
        val shutter2 = appModule("motor2", requestHeader = "7E1", responseHeader = "7E9").copy(shutsGatedGroupIds = listOf("chassis"))
        val transport = GatewayTransport(clock, gated = setOf("70B", "713", "712"), shutting = setOf("7E0", "7E1"))
        val session = CxCommandSession(transport, clock)
        transport.session = session
        val reads = mutableListOf<Pair<String, Long>>()
        val poller = CxPoller(
            session = session,
            clock = clock,
            modules = listOf(gatedTyres, gatedBrakes, steering, shutter, shutter2, bystander).associateBy { it.moduleId },
            deadlineMs = 2000L,
            setupDeadlineMs = 2000L,
            maxReadsPerSecond = maxReadsPerSecond,
            monotonicBaseNs = 0L,
            timingDefaults = CxPoller.timingAfterInit(listOf("ATZ", "ATST19")),
            sink = { reads.add(it.signalId to clock.now()) },
            gatedGroups = CxGatedGroups(listOf(chassis.copy(firstReadSetup = listOf("ATAT0", "ATST7D")))),
        )
        poller.start(
            listOf(
                stepOn(gatedTyres, "tyre", 0x18A0, intervalMs = 60_000L),
                stepOn(gatedBrakes, "pressure", 0x0300, intervalMs = 45_000L),
                stepOn(shutter, "speed", 0xF40D, intervalMs = 1_000L, priority = true),
                stepOn(shutter2, "odometer", 0xF4A6, intervalMs = 5_000L),
                stepOn(bystander, "energy", 0x2AB8, intervalMs = 1_000L),
            ),
        )
        poller.enqueueOneShot(
            emptyList(),
            (0 until 80).map { oneShotOn(gatedBrakes, "brake$it", 0x1000 + it) } +
                (0 until 40).map { oneShotOn(steering, "steer$it", 0x2000 + it) } +
                (0 until 60).map { oneShotOn(shutter2, "motor$it", 0x3000 + it) } +
                (0 until 100).map { oneShotOn(bystander, "scan$it", 0x4000 + it) },
        )
        drive(clock, maxSteps = 1_000_000, until = { clock.now() >= 600_000L })
        poller.stop()
        return transport to reads
    }

    @Test
    fun aBusyPlanNeverReadsAGatedEcuTheGatewayWouldNotAnswer() {
        for (maxReadsPerSecond in listOf(10, 3)) {
            val (transport, reads) = busyPlanBehindAGateway(maxReadsPerSecond)
            val label = "at $maxReadsPerSecond reads per second"

            val unanswered = transport.gatedReads.filterNot { it.third }
            assertTrue("$label: the gateway left unanswered $unanswered", unanswered.isEmpty())
            for (prefix in listOf("brake" to 80, "steer" to 40, "motor" to 60, "scan" to 100)) {
                assertEquals("$label: ${prefix.first} one-shots read", prefix.second, reads.count { it.first.startsWith(prefix.first) })
            }
            assertTrue("$label: the tyre step is read about once a minute", reads.count { it.first == "tyre" } >= 8)
            assertTrue("$label: so is the brake step", reads.count { it.first == "pressure" } >= 8)
            val longestHold = transport.shuttingReadsAt.zipWithNext { a, b -> b - a }.max()
            assertTrue("$label: the shutting ECUs wait for settling and one burst at most, $longestHold ms", longestHold <= 6_000L + 3_000L + 1_500L)
        }
    }
}
