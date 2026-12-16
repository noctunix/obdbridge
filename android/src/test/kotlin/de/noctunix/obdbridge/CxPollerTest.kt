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
 * setup at once), so each read occupies the bus for a while the way a real one does. */
private class DelayedTransport(private val clock: FakeClock, private val readDurationMs: Long) : CxCommandTransport {
    lateinit var session: CxCommandSession

    override fun write(bytes: ByteArray): Boolean {
        val command = String(bytes, Charsets.US_ASCII).removeSuffix("\r")
        if (command.startsWith("22")) {
            clock.schedule(readDurationMs) { session.onNotification("62${command.drop(2)}00\r>".toByteArray()) }
        } else {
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
        // then on a single probe per backoff instead of both steps every second. stepB starts half
        // an interval after stepA, the two sharing one interval.
        assertEquals(listOf(0L, 500L, 60_500L, 120_500L, 180_500L, 240_500L, 300_500L, 360_500L), readAt)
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
        assertEquals("every long step is still read once", 50, reads.count { it.first.startsWith("long") })
    }

    @Test
    fun stepsSharingAnIntervalStartSpreadAcrossItInsteadOfAllAtOnce() {
        val reads = readsOverDelayedTransport(longIntervalSteps(4, intervalMs = 4_000L), untilMs = 3_900L)

        assertEquals(
            listOf("long0" to 100L, "long1" to 1_100L, "long2" to 2_100L, "long3" to 3_100L),
            reads,
        )
    }

    /** A poller over [modules] whose transport answers every adapter command `OK` (or what
     * [overrides] says, `null` for no reply) and every read with a positive response. */
    private fun setupTrackingPoller(
        modules: List<ObdModuleMessage>,
        clock: FakeClock,
        overrides: Map<String, String?> = emptyMap(),
        configureResync: Boolean = false,
        timingDefaults: List<String> = CxPoller.timingAfterInit(emptyList()),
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
            "the first one-shot after a recurring read may switch module, the run then continues on it",
            listOf("R", "a1", "a2", "R", "b1", "b2", "R", "a3"),
            busyBusReadOrder(oneShots, count = 8),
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
            listOf("R", "a1", "R", "b1", "R", "a2", "a3"),
            busyBusReadOrder(oneShots, count = 7),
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
}
