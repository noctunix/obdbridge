package de.noctunix.obdbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service owning one recording's [CxPoller] and [CxBufferWriter], independent of the
 * Flutter engine or any Activity: it keeps running across the app being backgrounded, the
 * hosting Activity being destroyed, even the whole Flutter engine being torn down, because none
 * of those are this service's own lifecycle. It reuses [ObdApi]'s existing [CxBleClient]/
 * [CxCommandSession] rather than opening a second GATT client — connection and buffer-file
 * ownership each have exactly one owner (this service for the file, [ObdApi] for the
 * connection), the same one-owner rule the live view already follows; [ObdApi] additionally
 * guarantees only one [CxPoller] ever runs per connection at all (see its `recordingPoller` doc),
 * so a live view and a recording can never poll the adapter at the same time.
 *
 * Every state transition here runs on the main looper ([handler]), not a dedicated thread —
 * deliberately: [ObdApi]'s own connection/session state (`CxBleClient`, `CxCommandSession`,
 * [ObdApi.connect]'s pending-resolver fields) is already only ever touched from the main thread
 * in production (GATT callbacks, the shared [CxCommandClock]'s own `Handler`), and mutating it
 * from a second thread here would be exactly the kind of cross-thread hazard that connection
 * already has no locking against.
 *
 * **Deliberately no self-restart after a process kill.** This service's `onStartCommand` always
 * returns [Service.START_NOT_STICKY] — unlike, say, a GPS tracking service re-armed via
 * `START_STICKY` and a persisted marker, a restarted process here has no connection to resume
 * onto: `CxBleClient`'s whole state (the GATT connection itself) dies with the process, unlike a
 * `LocationManager` registration, which the platform can re-arm independently of the app's own
 * process. A self-restart here could do nothing but immediately fail to reconnect to an adapter
 * it was never told about, for a plan it no longer has. [CxRecordingRestartMarker] still
 * persists enough (`sessionId`, buffer path) for the *next* process to recognize and close out an
 * abandoned recording as [CxRecordingPhase.INTERRUPTED] instead of leaving it silently
 * unaccounted for — resuming it is a different, larger feature this marker does not attempt.
 *
 * **Not verified on-device** — the foreground notification actually surviving screen-off, a real
 * reconnect after a real adapter dropout, and actual behavior under a real process kill are
 * outside what JVM unit tests can exercise. The deterministic pieces (state transitions, buffer
 * format, limit enforcement) are covered by `CxBufferWriterTest`/`CxPollerTest`/
 * `CxRecordingStateTest`.
 */
class CxRecordingService : Service() {

    private lateinit var handler: Handler

    /** Non-null exactly while a recording owned by this instance is in progress — the identity
     * [ObdApi.stopRecording] checks before forwarding a stop request here. */
    @Volatile
    var sessionId: String? = null
        private set

    private var writer: CxBufferWriter? = null

    /** Set while [endRecordingInternal] runs: stopping the poller reports its queued and in-flight
     * one-shots as cancelled through [onExchange], which must not end the recording a second
     * time. */
    private var ending = false
    private var poller: CxPoller? = null

    /** Shared by every poller this recording starts, so a reconnect does not repeat run-once
     * steps; emptied when a recording begins. */
    internal val runOnceLedger = CxRunOnceLedger()

    /** Where the plan's gated groups stand, shared by every poller this recording starts; made
     * anew when a recording begins. */
    private var gatedGroups = CxGatedGroups()
    private var request: ObdStartRecordingRequest? = null
    private var adapterHandle: String? = null
    private var reconnectAttempts = 0

    /** `true` while a presence-triggered start is still connecting to the paired adapter, before
     * [sessionId] is set. */
    @Volatile
    private var awaitingConnection = false
    private var connectStartedAtMs = 0L
    private var connectFailures = 0

    /** A connect attempt of this service is running; only then is a link of ours to tear down. */
    private var attemptInFlight = false

    /** `true` when this service itself opened the link (a presence start): nobody else owns it,
     * so it is released when the recording ends. */
    private var openedByPresence = false

    /** [SystemClock.elapsedRealtime] when the current gap began, `null` while vehicle reads
     * succeed. Elapsed rather than uptime: uptime stops while the device sleeps, which would
     * stretch a gap spanning a night of Doze into minutes. */
    private var gapStartedAtMs: Long? = null

    /** Held only when [ObdRecordingOptionsMessage.holdWakeLock] asked for it, for exactly the
     * lifetime of the recording that requested it — acquired in [beginRecording], released by
     * [releaseWakeLock] on every exit path [endRecordingInternal] covers (stop, idle stop, max
     * duration, error, service destroy), never elsewhere. */
    private var wakeLock: PowerManager.WakeLock? = null

    /** `true` from the moment a connection loss or a consecutive-failure budget runs out until
     * the reconnect it triggers either succeeds or gives up for good. Guards against the two
     * independent ways a dropout can be noticed (the poller's own counter, and [ObdApi]'s
     * disconnect listener) both scheduling their own backoff chain for the same gap. */
    private var reconnectInFlight = false

    @Volatile private var phase: CxRecordingPhase = CxRecordingPhase.IDLE
    @Volatile private var writeError: String? = null
    private var stopReceiverRegistered = false

    override fun onCreate() {
        super.onCreate()
        handler = Handler(Looper.getMainLooper())
        ContextCompat.registerReceiver(this, stopReceiver, IntentFilter(ACTION_STOP), ContextCompat.RECEIVER_NOT_EXPORTED)
        stopReceiverRegistered = true
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (sessionId != null || awaitingConnection) {
            // Already recording — a duplicate start intent (e.g. the system redelivering before
            // this service fully reported itself started) must not re-initialize anything.
            return START_NOT_STICKY
        }
        val obd = ObdApi.getInstance(applicationContext)
        val pending = obd.peekPendingRecordingRequest()
        val connectFirst = intent?.getBooleanExtra(EXTRA_CONNECT_FIRST, false) == true
        // `startForeground` must be called on every path through this method once the system has
        // already launched this service via `startForegroundService` — calling `stopSelf()`
        // without ever reaching `startForeground` is the documented "did not then call
        // Service.startForeground()" crash, regardless of how early a later check fails.
        if (!startForegroundSafely(pending?.notification, connecting = connectFirst)) {
            obd.consumePendingRecordingRequest()?.let { reportFailedStart(obd, it, "foreground service start refused", ObdAutoSessionEndCauseMessage.FOREGROUND_START_REFUSED) }
            stopSelf()
            return START_NOT_STICKY
        }
        if (!connectFirst || pending == null) {
            beginPendingOrStop(obd)
            return START_NOT_STICKY
        }
        // A presence start must never fall back to whatever connection happens to exist.
        val handle = obd.pairedAdapterHandle()
        when {
            handle == null -> failAwaitedStart(obd, "no paired adapter", ObdAutoSessionEndCauseMessage.ADAPTER_UNPAIRED)
            obd.isConnectedTo(handle) -> beginPendingOrStop(obd)
            else -> {
                awaitingConnection = true
                obd.pendingStartOwner = this
                connectStartedAtMs = SystemClock.elapsedRealtime()
                connectFailures = 0
                attemptConnect(obd, handle, pending.plan.limits)
            }
        }
        return START_NOT_STICKY
    }

    private fun attemptConnect(obd: ObdApi, handle: String, limits: ObdLimitsMessage) {
        if (!awaitingConnection) return
        if (obd.pairedAdapterHandle() != handle) {
            failAwaitedStart(obd, "pairing removed", ObdAutoSessionEndCauseMessage.ADAPTER_UNPAIRED)
            return
        }
        if (obd.isConnectedTo(handle)) {
            // The host connected while this start was waiting; that link is not ours to release.
            finishConnecting(obd, openedHere = false)
            return
        }
        // Retrying cannot fix either of these; the user has to.
        if (!obd.canAttemptConnect()) {
            failAwaitedStart(obd, "bluetooth off or permission missing", ObdAutoSessionEndCauseMessage.BLUETOOTH_UNAVAILABLE)
            return
        }
        attemptInFlight = true
        obd.reconnectForRecording(handle) { connected ->
            attemptInFlight = false
            if (!awaitingConnection) {
                // The start was abandoned while this attempt was in flight.
                if (connected) obd.disconnect { }
                return@reconnectForRecording
            }
            if (connected) {
                finishConnecting(obd, openedHere = true)
                return@reconnectForRecording
            }
            connectFailures++
            val delay = PresenceConnectPolicy.nextDelayMs(
                failedAttempts = connectFailures,
                maxAttempts = limits.maxReconnectAttemptsPerGap,
                elapsedMs = SystemClock.elapsedRealtime() - connectStartedAtMs,
                minMs = limits.reconnectBackoffMinMs,
                maxMs = limits.reconnectBackoffMaxMs,
            )
            if (delay == null) {
                failAwaitedStart(obd, "paired adapter not reachable", ObdAutoSessionEndCauseMessage.ADAPTER_UNREACHABLE)
            } else {
                retryTarget = Triple(obd, handle, limits)
                handler.postDelayed(connectRetry, delay)
            }
        }
    }

    private val connectRetry = Runnable { retryTarget?.let { (obd, handle, limits) -> attemptConnect(obd, handle, limits) } }
    private var retryTarget: Triple<ObdApi, String, ObdLimitsMessage>? = null

    private fun finishConnecting(obd: ObdApi, openedHere: Boolean) {
        endAwaiting(obd)
        openedByPresence = openedHere
        // Back from the "connecting" text, if the host supplied one.
        obd.peekPendingRecordingRequest()?.notification?.takeIf { it.connectingBody != null }
            ?.let { startForegroundSafely(it) }
        beginPendingOrStop(obd)
    }

    private fun failAwaitedStart(obd: ObdApi, reason: String, cause: ObdAutoSessionEndCauseMessage) {
        endAwaiting(obd)
        obd.consumePendingRecordingRequest()?.let { reportFailedStart(obd, it, reason, cause) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun endAwaiting(obd: ObdApi) {
        awaitingConnection = false
        obd.pendingStartOwner = null
        handler.removeCallbacks(connectRetry)
        retryTarget = null
    }

    /** Stop action, Dart's stop ([byUser]) or forgetting the adapter while a presence start is
     * still connecting: drops the request and, only if an attempt of this service is in flight,
     * that attempt. A connection the host opened itself is left alone. */
    internal fun abortAwaitingConnection(byUser: Boolean) {
        if (!awaitingConnection) return
        val obd = ObdApi.getInstance(applicationContext)
        val attemptWasInFlight = attemptInFlight
        attemptInFlight = false
        endAwaiting(obd)
        obd.consumePendingRecordingRequest()?.let { reportFailedStart(obd, it, "stopped before the adapter connected", ObdAutoSessionEndCauseMessage.STOPPED_BEFORE_CONNECT) }
        if (byUser) obd.suppressNextAutoStart()
        if (attemptWasInFlight) obd.disconnect { }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun beginPendingOrStop(obd: ObdApi) {
        val pending = obd.consumePendingRecordingRequest()
        if (pending == null || !beginRecording(obd, pending)) {
            if (openedByPresence) {
                openedByPresence = false
                obd.releaseLinkOpenedByPresence()
            }
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    /** Reports a start that never actually became a running recording — without this, Dart's
     * [ObdApi.recordingState] would keep answering with whatever an unrelated, earlier
     * recording last reported (or plain idle), for a start it was already told succeeded. The
     * caller is expected to match this against the `sessionId` it just tried to start, not
     * assume every `interrupted` state belongs to it. */
    private fun reportFailedStart(
        obd: ObdApi,
        startRequest: ObdStartRecordingRequest,
        reason: String,
        cause: ObdAutoSessionEndCauseMessage,
    ) {
        obd.onAutoStartFailed(startRequest.sessionId, reason, cause)
        obd.reportRecordingEnded(
            CxRecordingState(
                sessionId = startRequest.sessionId,
                phase = CxRecordingPhase.INTERRUPTED,
                lastFlushedSequence = 0L,
                bufferBytes = 0L,
                gapCount = 0,
                writeError = reason,
                resumedAfterRestart = false,
            ),
        )
    }

    override fun onDestroy() {
        if (awaitingConnection) {
            val obd = ObdApi.getInstance(applicationContext)
            val attemptWasInFlight = attemptInFlight
            attemptInFlight = false
            endAwaiting(obd)
            obd.consumePendingRecordingRequest()?.let { reportFailedStart(obd, it, "service destroyed before the adapter connected", ObdAutoSessionEndCauseMessage.SERVICE_DESTROYED) }
            if (attemptWasInFlight) obd.disconnect { }
        }
        // Unconditional, unlike a plain "mark interrupted and stop": `recordingOwner`/the
        // disconnect listener on `ObdApi` must never keep pointing at a destroyed instance —
        // doing so would hang `recordingState()` on this recording's last phase and reject every
        // later `startRecording` for the rest of the process's life.
        endRecordingInternal(CxRecordingPhase.INTERRUPTED, "service destroyed", ObdAutoSessionEndCauseMessage.SERVICE_DESTROYED)
        if (stopReceiverRegistered) {
            try {
                unregisterReceiver(stopReceiver)
            } catch (e: Exception) {
                // already unregistered
            }
        }
        super.onDestroy()
    }

    // ── start ────────────────────────────────────────────────────────────

    private fun startForegroundSafely(text: ObdRecordingNotificationMessage?, connecting: Boolean = false): Boolean {
        ensureNotificationChannel(text?.channelName ?: "OBD recording")
        val shown = if (connecting && text?.connectingBody != null) text.copy(body = text.connectingBody!!) else text
        return try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, buildNotification(shown), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, buildNotification(shown))
            }
            true
        } catch (e: Exception) {
            // `ForegroundServiceStartNotAllowedException` and friends — the platform refused.
            false
        }
    }

    internal fun beginRecording(obd: ObdApi, startRequest: ObdStartRecordingRequest): Boolean {
        val plan = startRequest.plan
        val commandSession = obd.prepareConnectionForRecording(plan.limits.maxResponseBytes.toInt())
        val timebase = obd.currentTimebase()
        if (commandSession == null || timebase == null) {
            reportFailedStart(obd, startRequest, "no usable connection to record over", ObdAutoSessionEndCauseMessage.NO_CONNECTION)
            return false
        }

        val config = obd.currentConfig()
        val bufferWriter = try {
            CxBufferWriter(startRequest.bufferFilePath, plan.limits.maxBufferBytes).also {
                it.writeHeader(
                    sessionId = startRequest.sessionId,
                    bufferFormatId = config.bufferFormatId,
                    planId = plan.planId,
                    planVersion = plan.planVersion,
                    timebaseId = timebase.first,
                    createdUtcMs = startRequest.startedAtEpochMs,
                )
            }
        } catch (e: Exception) {
            reportFailedStart(obd, startRequest, "could not open the buffer file", ObdAutoSessionEndCauseMessage.BUFFER_WRITE_FAILED)
            return false
        }
        if (bufferWriter.failed) {
            bufferWriter.close()
            reportFailedStart(obd, startRequest, "could not write the buffer file header", ObdAutoSessionEndCauseMessage.BUFFER_WRITE_FAILED)
            return false
        }

        request = startRequest
        runOnceLedger.clear()
        gatedGroups = CxGatedGroups(startRequest.plan.gatedGroups.orEmpty())
        writer = bufferWriter
        sessionId = startRequest.sessionId
        adapterHandle = obd.currentAdapterHandle()
        phase = CxRecordingPhase.RECORDING
        writeError = null
        reconnectAttempts = 0
        gapStartedAtMs = null
        reconnectInFlight = false
        acquireWakeLockIfRequested(startRequest.options.holdWakeLock)

        obd.attachRecordingOwner(this)
        obd.setRecordingDisconnectListener { onConnectionLost(obd) }
        CxRecordingRestartMarker.save(
            applicationContext,
            sharedPreferencesName = config.sharedPreferencesName,
            sessionId = startRequest.sessionId,
            bufferFilePath = startRequest.bufferFilePath,
            startedAtEpochMs = startRequest.startedAtEpochMs,
        )

        if (plan.limits.maxRecordingMs > 0) {
            handler.postDelayed(
                { endRecordingInternal(CxRecordingPhase.STOPPED, "maximum recording duration reached", ObdAutoSessionEndCauseMessage.MAX_DURATION) },
                plan.limits.maxRecordingMs,
            )
        }

        runAdapterSequence(commandSession, plan.init, plan.limits.adapterStepDeadlineMs) { ok ->
            if (sessionId != startRequest.sessionId) return@runAdapterSequence
            if (!ok) {
                endRecordingInternal(CxRecordingPhase.INTERRUPTED, "adapter initialization failed", ObdAutoSessionEndCauseMessage.ADAPTER_INIT_FAILED)
                return@runAdapterSequence
            }
            startPolling(obd, startRequest, commandSession, timebase)
        }
        return true
    }

    internal fun startPolling(
        obd: ObdApi,
        startRequest: ObdStartRecordingRequest,
        commandSession: CxCommandSession,
        timebase: Pair<String, Long>,
    ) {
        if (sessionId != startRequest.sessionId) return
        // Only `reconnectInFlight` resets here, once polling has actually (re)started — not
        // merely once a BLE connect succeeds (the init sequence right above this call can still
        // fail and need another real reconnect attempt). `reconnectAttempts` resets later still,
        // on the first genuinely successful vehicle read in `onExchange` — a connection that
        // answers init commands but then times out on every real read must not get its budget
        // replenished just for having started polling at all; see that reset's own doc comment.
        reconnectInFlight = false
        val plan = startRequest.plan
        obd.configureResyncForRecording(commandSession, plan.resync, plan.limits.adapterStepDeadlineMs) { _ -> poller?.resetActiveModule() }
        val newPoller = CxPoller(
            session = commandSession,
            clock = obd.recordingClock,
            modules = plan.modules.associateBy { it.moduleId },
            deadlineMs = plan.limits.vehicleReadDeadlineMs,
            setupDeadlineMs = plan.limits.adapterStepDeadlineMs,
            maxReadsPerSecond = plan.limits.maxReadsPerSecond.toInt(),
            monotonicBaseNs = timebase.second,
            maxConsecutiveFailures = plan.limits.maxConsecutiveTimeouts.toInt(),
            onConsecutiveFailuresPolicy = plan.limits.onConsecutiveFailures,
            maxResyncCyclesBeforeGivingUp = MAX_RESYNC_CYCLES_BEFORE_GIVING_UP,
            idleVehicleStopAfterMs = plan.limits.idleVehicleStopAfterMs,
            quietModuleBackoffMs = plan.limits.quietModuleBackoffMs,
            timingDefaults = CxPoller.timingAfterInit(plan.init),
            runOnceLedger = runOnceLedger,
            gatedGroups = gatedGroups,
            onConsecutiveFailuresExceeded = { stopped -> onConsecutiveFailuresExceeded(obd, stopped) },
            onIdleVehicleDetected = {
                endRecordingInternal(CxRecordingPhase.STOPPED, "vehicle idle, no data on any signal", ObdAutoSessionEndCauseMessage.VEHICLE_IDLE)
            },
            sink = { exchange -> onExchange(exchange, timebase.first) },
        )
        poller = newPoller
        obd.installRecordingPoller(newPoller)
        newPoller.start(plan.steps)
    }

    /** Appends one poll attempt to [writer] and ends the recording the moment the writer itself
     * reports it cannot continue — a write failure or the buffer size limit, in that priority
     * order since a write failure is the more specific diagnosis of the two. [CxPollExchange]'s
     * own [CxPollExchange.rawBytes] is used verbatim — never the decoded [CxPollExchange.responseText],
     * which exists for the live view, not for what this buffer persists. */
    private fun onExchange(exchange: CxPollExchange, timebaseId: String) {
        val bufferWriter = writer ?: return
        if (exchange.transport == ObdTransportStatusMessage.OK) {
            // Only a genuinely successful vehicle read proves the connection is actually
            // functional end to end — resetting this budget merely because polling started
            // (the adapter answering init commands) would let a connection that answers init
            // but times out on every real read cycle through disconnect → reconnect → init-ok
            // → reset forever, since `maxReconnectAttemptsPerGap` would never accumulate across
            // cycles that each "succeed" at getting this far.
            reconnectAttempts = 0
            gapStartedAtMs = null
        }
        bufferWriter.appendExchange(
            signalId = exchange.signalId,
            requestStartedUtcMs = exchange.requestedAtEpochMs,
            receivedUtcMs = if (exchange.transport == ObdTransportStatusMessage.OK) exchange.receivedAtEpochMs else null,
            monotonicStartNs = exchange.monotonicElapsedNs - exchange.durationNs,
            durationNs = exchange.durationNs,
            timebaseId = timebaseId,
            rawBytes = exchange.rawBytes,
            transport = transportWireName(exchange.transport),
            oneShot = exchange.oneShot,
        )
        if (exchange.oneShot) {
            ObdApi.getInstance(applicationContext).emitOneShotResult(
                ObdSignalExchangeMessage(
                    signalId = exchange.signalId,
                    transport = exchange.transport,
                    rawResponseText = if (exchange.transport == ObdTransportStatusMessage.OK) exchange.responseText else null,
                    requestedAtEpochMs = exchange.requestedAtEpochMs,
                    receivedAtEpochMs = exchange.receivedAtEpochMs,
                    monotonicElapsedNs = exchange.monotonicElapsedNs,
                ),
            )
        }
        if (bufferWriter.failed) {
            endRecordingInternal(CxRecordingPhase.INTERRUPTED, "buffer write failed", ObdAutoSessionEndCauseMessage.BUFFER_WRITE_FAILED, writeFailed = true)
        } else if (bufferWriter.limitReached) {
            endRecordingInternal(CxRecordingPhase.STOPPED, "buffer size limit reached", ObdAutoSessionEndCauseMessage.BUFFER_LIMIT)
        }
    }

    /** Forwards to [poller]'s own queue, called by [ObdApi.enqueueOneShot] — `null` only in the
     * brief window between [beginRecording]/[resumeAfterReconnect] starting and [startPolling]
     * actually installing a poller, during which this recording cannot yet accept one-shot
     * work. */
    internal fun enqueueOneShot(modules: List<ObdModuleMessage>, steps: List<ObdStepMessage>): ObdOneShotEnqueueResultMessage =
        poller?.enqueueOneShot(modules, steps) ?: ObdOneShotEnqueueResultMessage.NO_ACTIVE_RECORDING

    /** Starts the reconnect sequence for a lost connection, or does nothing if one is already
     * running — the single place a backoff chain actually begins. A disconnect/failure
     * notification arriving while [reconnectInFlight] is already set (a failed reconnect
     * attempt's own `Failed` state transition chief among them — see [attemptReconnect]) is a
     * no-op here; that attempt's own callback is what schedules the next try, not this method a
     * second time. */
    private fun beginOrContinueRecovery(obd: ObdApi, gapReason: String?) {
        poller?.stop()
        poller = null
        if (gapStartedAtMs == null) gapStartedAtMs = SystemClock.elapsedRealtime()
        if (reconnectInFlight) return
        gapReason?.let { writer?.appendGap(it) }
        reconnectInFlight = true
        scheduleReconnect(obd)
    }

    /** The budget `ObdLimitsMessage.maxConsecutiveTimeouts` governs ran out — the connection is
     * no longer trustworthy even though [CxBleClient] may still consider it nominally connected.
     * Under [ObdConsecutiveFailuresPolicyMessage.endRecording] (the default), [pollerStopped] is
     * always `true` (the poller always stops itself for this policy — see [CxPoller.onFailure]),
     * so [consecutiveFailuresOutcome] always escalates: starts recovery first, then drops the
     * connection for real via [ObdApi.disconnectForRecording]. That disconnect also cascades
     * into [onConnectionLost] through the same listener a genuine BLE drop would, which
     * [beginOrContinueRecovery]'s own guard absorbs as a no-op rather than a second backoff
     * chain. Under [ObdConsecutiveFailuresPolicyMessage.resyncAndContinue], while the poller is
     * still running on its own ([pollerStopped] `false`) this only logs the gap line the caller
     * still needs to see the budget was hit, and otherwise does nothing: the resync
     * [CxCommandSession] already started off the underlying failures is what recovers the link,
     * and a real drop during it still reaches [onConnectionLost] on its own. Once the poller has
     * given up on its own resync-cycle bound ([pollerStopped] `true`), this escalates the same
     * way [ObdConsecutiveFailuresPolicyMessage.endRecording] does, with its own gap reason so the
     * buffer records which of the two actually happened. */
    private fun onConsecutiveFailuresExceeded(obd: ObdApi, pollerStopped: Boolean) {
        if (sessionId == null) return
        val policy = request?.plan?.limits?.onConsecutiveFailures ?: ObdConsecutiveFailuresPolicyMessage.END_RECORDING
        val outcome = consecutiveFailuresOutcome(policy, pollerStopped)
        if (!outcome.escalate) {
            writer?.appendGap(outcome.gapReason)
            return
        }
        beginOrContinueRecovery(obd, outcome.gapReason)
        obd.disconnectForRecording()
    }

    /** [ObdApi] noticed the shared connection itself is gone — the same event the live poller's
     * own orphan path reacts to, and also what [onConsecutiveFailuresExceeded]'s own
     * [ObdApi.disconnectForRecording] call lands back here through. */
    private fun onConnectionLost(obd: ObdApi) {
        if (sessionId == null) return
        beginOrContinueRecovery(obd, "connection lost")
    }

    // ── reconnect ────────────────────────────────────────────────────────

    private fun scheduleReconnect(obd: ObdApi) {
        val plan = request?.plan ?: return
        val handleAddr = adapterHandle
        if (handleAddr == null) {
            endRecordingInternal(CxRecordingPhase.INTERRUPTED, "no adapter handle to reconnect to", ObdAutoSessionEndCauseMessage.CONNECTION_LOST)
            return
        }
        val giveUp = reconnectGiveUp(
            attempts = reconnectAttempts,
            maxAttempts = plan.limits.maxReconnectAttemptsPerGap,
            gapMs = gapStartedAtMs?.let { SystemClock.elapsedRealtime() - it } ?: 0L,
            idleVehicleStopAfterMs = plan.limits.idleVehicleStopAfterMs,
        )
        if (giveUp != null) {
            endRecordingInternal(giveUp.phase, giveUp.reason, giveUp.cause)
            return
        }
        val backoffMs = nextBackoffMs(plan)
        reconnectAttempts++
        handler.postDelayed({ attemptReconnect(obd, handleAddr) }, backoffMs)
    }

    /** Doubles [plan]'s `reconnectBackoffMinMs` per attempt, capped at `reconnectBackoffMaxMs` —
     * a starting exponential curve, not yet measured against a real dropout's actual recovery
     * time. */
    private fun nextBackoffMs(plan: ObdPlanMessage): Long {
        val min = plan.limits.reconnectBackoffMinMs.coerceAtLeast(1L)
        val max = plan.limits.reconnectBackoffMaxMs.coerceAtLeast(min)
        val shift = (reconnectAttempts).coerceIn(0, 30)
        val scaled = min shl shift
        return if (scaled <= 0L) max else scaled.coerceAtMost(max)
    }

    private fun attemptReconnect(obd: ObdApi, handleAddr: String) {
        if (sessionId == null) return
        obd.reconnectForRecording(handleAddr) { connected ->
            handler.post {
                if (sessionId == null) return@post
                if (connected) {
                    resumeAfterReconnect(obd)
                } else {
                    scheduleReconnect(obd)
                }
            }
        }
    }

    /** A reconnect attempt coming back `connected` is not yet a resumed recording — the adapter
     * still needs its init sequence re-run, and that can itself fail (another drop mid-init, or
     * a real protocol rejection). [reconnectAttempts]/[reconnectInFlight] are therefore left
     * alone here; [startPolling] is the only place that resets them, once this attempt has
     * actually produced a running poller again. */
    private fun resumeAfterReconnect(obd: ObdApi) {
        val startRequest = request ?: return
        val plan = startRequest.plan
        val commandSession = obd.prepareConnectionForRecording(plan.limits.maxResponseBytes.toInt())
        val timebase = obd.currentTimebase()
        if (commandSession == null || timebase == null) {
            // Not a reconnect success after all — treat it exactly like a failed attempt rather
            // than giving up outright; `scheduleReconnect` still enforces the attempts budget.
            scheduleReconnect(obd)
            return
        }
        runAdapterSequence(commandSession, plan.init, plan.limits.adapterStepDeadlineMs) { ok ->
            if (sessionId != startRequest.sessionId) return@runAdapterSequence
            if (!ok) {
                // The connection can have dropped again during this very init — `onConnectionLost`
                // (via `ObdApi`'s disconnect listener) may already be mid-cascade for the same
                // event; `scheduleReconnect` only ever runs once per actual gap regardless of
                // which of the two paths reaches it first, since both go through the same
                // `reconnectAttempts` counter and this call does not touch `reconnectInFlight`.
                scheduleReconnect(obd)
                return@runAdapterSequence
            }
            startPolling(obd, startRequest, commandSession, timebase)
        }
    }

    // ── wake lock ────────────────────────────────────────────────────────

    /** A no-op unless [hold] is `true` ([ObdRecordingOptionsMessage.holdWakeLock]) — a recording
     * otherwise relies on the foreground service alone, which keeps the process alive but not
     * necessarily the CPU awake under Doze/screen-off. Not reference-counted: exactly one
     * recording ever holds this service's lock at a time, so a plain acquire/release pair is
     * enough. Internal rather than private so `CxRecordingServiceTest` can exercise it directly,
     * the same way `ObdApi` exposes internal hooks for its own tests, without needing to drive
     * the whole `ObdApi`/BLE-backed recording start through Robolectric. */
    internal fun acquireWakeLockIfRequested(hold: Boolean) {
        if (!hold) return
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    internal fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
    }

    internal fun isWakeLockHeld(): Boolean = wakeLock?.isHeld ?: false

    // ── stop ─────────────────────────────────────────────────────────────

    /** The only caller-visible stop entry point — both [ObdApi.stopRecording] and the
     * notification's stop action land here with the same, always-deliberate meaning; there is
     * no path left that stops a recording without the user asking for it (every other ending is
     * this service's own decision and goes straight to [endRecordingInternal] with its own
     * reason). */
    fun requestStop() {
        handler.post {
            if (awaitingConnection) {
                abortAwaitingConnection(byUser = true)
            } else {
                endRecordingInternal(CxRecordingPhase.STOPPED, "stopped by user", ObdAutoSessionEndCauseMessage.USER_STOP)
            }
        }
    }

    /** Ends the recording and, before closing [writer], appends [reason] as the buffer's own
     * closing line — a recording must end visibly, with a reason, in the persisted file itself,
     * not only in whatever Dart can later poll. Forces the write through even if the buffer
     * limit was what just ended the recording (see [CxBufferWriter.appendGap]'s own `force`
     * parameter); never through an actual write failure, which [CxBufferWriter.appendGap]
     * refuses regardless. */
    private fun endRecordingInternal(
        endPhase: CxRecordingPhase,
        reason: String,
        cause: ObdAutoSessionEndCauseMessage,
        writeFailed: Boolean = false,
    ) {
        if (sessionId == null || ending) return
        ending = true
        handler.removeCallbacksAndMessages(null)
        releaseWakeLock()
        val endedPoller = poller
        poller = null
        endedPoller?.stop()
        // `force = true`: a buffer that already hit its size limit still gets this one closing
        // line — ending with no reason at all because the limit that just ended it also blocks
        // further writes would defeat the entire point of writing one.
        writer?.appendGap(reason, force = true)
        writer?.close()
        phase = endPhase
        writeError = if (writeFailed) reason else null
        sessionId = null
        ending = false
        val obd = ObdApi.getInstance(applicationContext)
        CxRecordingRestartMarker.clear(applicationContext, obd.currentConfig().sharedPreferencesName)
        val finalState = currentState()
        writer = null
        if (endedPoller != null) obd.uninstallRecordingPoller(endedPoller)
        obd.reportRecordingEnded(finalState)
        obd.setRecordingDisconnectListener(null)
        obd.attachRecordingOwner(null)
        val linkReleased = openedByPresence && obd.releaseLinkOpenedByPresence()
        openedByPresence = false
        obd.onRecordingEnded(finalState.sessionId, reason, cause, linkReleased)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    fun currentState(): CxRecordingState = CxRecordingState(
        sessionId = request?.sessionId,
        phase = phase,
        lastFlushedSequence = writer?.lastSequence ?: 0L,
        bufferBytes = writer?.bufferBytes ?: 0L,
        gapCount = writer?.gaps ?: 0,
        writeError = writeError,
        resumedAfterRestart = false,
        oneShotQueueDepth = poller?.oneShotQueueDepth ?: 0,
    )

    // ── adapter setup ────────────────────────────────────────────────────

    /** Same shape as `ObdApi.runSequentially`, duplicated rather than shared because it runs
     * against whichever [CxCommandSession] the caller passes in (the live view always runs
     * against `ObdApi`'s own, current `commandSession` field, never a caller-supplied one). */
    private fun runAdapterSequence(session: CxCommandSession, commands: List<String>, deadlineMs: Long, onDone: (Boolean) -> Unit) {
        fun runNext(index: Int) {
            if (index >= commands.size) {
                onDone(true)
                return
            }
            val command = commands[index]
            session.execute(command, deadlineMs) { result ->
                val ok = result.outcome == CxCommandOutcome.OK && ObdApi.isAcceptableSetupResponse(command, result.responseText)
                if (!ok) onDone(false) else runNext(index + 1)
            }
        }
        runNext(0)
    }

    // ── notification ─────────────────────────────────────────────────────

    private fun ensureNotificationChannel(channelName: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(NotificationChannel(NOTIFICATION_CHANNEL_ID, channelName, NotificationManager.IMPORTANCE_LOW))
    }

    private fun buildNotification(text: ObdRecordingNotificationMessage?): Notification {
        val config = ObdApi.getInstance(applicationContext).currentConfig()
        val contentIntent = resolveActivityClass(config.activityClassName)?.let { activityClass ->
            PendingIntent.getActivity(
                this,
                0,
                Intent(this, activityClass).apply {
                    flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
                },
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        }
        val stopIntent = PendingIntent.getBroadcast(
            this,
            0,
            Intent(ACTION_STOP).setPackage(packageName),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setContentTitle(text?.title ?: "OBD recording")
            .setContentText(text?.body ?: "")
            .setSmallIcon(resolveSmallIcon(config.smallIconResourceName))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
        if (contentIntent != null) builder.setContentIntent(contentIntent)
        if (text != null) builder.addAction(0, text.stopActionLabel, stopIntent)
        return builder.build()
    }

    /** `Class.forName` rather than a type the caller passes directly — [ObdBridgeConfigMessage]
     * crosses the Pigeon channel, where only serializable values (a class name string) survive.
     * `null` if the name is empty (a caller that never called [ObdApi.configure]) or does not
     * resolve to an actual class — the notification is still shown, just without a tap action,
     * rather than crashing the whole recording over a misconfigured activity name. */
    private fun resolveActivityClass(activityClassName: String): Class<*>? {
        if (activityClassName.isEmpty()) return null
        return try {
            Class.forName(activityClassName)
        } catch (e: ClassNotFoundException) {
            null
        }
    }

    /** Resolves [smallIconResourceName] against this app's own `mipmap`/`drawable` resources —
     * a resource id would be meaningless across the plugin/app boundary, so the caller passes a
     * name instead. Falls back to a built-in platform icon rather than passing resource id `0`
     * to [NotificationCompat.Builder.setSmallIcon], which throws. */
    private fun resolveSmallIcon(smallIconResourceName: String): Int {
        if (smallIconResourceName.isNotEmpty()) {
            for (type in arrayOf("mipmap", "drawable")) {
                val id = resources.getIdentifier(smallIconResourceName, type, packageName)
                if (id != 0) return id
            }
        }
        return android.R.drawable.stat_notify_sync
    }

    private val stopReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            requestStop()
        }
    }

    companion object {
        /** Start-intent extra: connect to the paired adapter first instead of reusing a connection. */
        internal const val EXTRA_CONNECT_FIRST = "de.noctunix.obdbridge.extra.CONNECT_FIRST"
        private const val NOTIFICATION_CHANNEL_ID = "de.noctunix.obdbridge.recording"
        private const val NOTIFICATION_ID = 4781
        private const val ACTION_STOP = "de.noctunix.obdbridge.action.STOP_OBD_RECORDING"
        private const val WAKE_LOCK_TAG = "de.noctunix.obdbridge:recording"

        /** How many [ObdConsecutiveFailuresPolicyMessage.resyncAndContinue] cycles are tried
         * before giving up on resync alone and forcing a real reconnect — a starting value,
         * not yet measured against a real stuck-connection dropout's actual recovery time. Applies
         * regardless of whatever `maxConsecutiveTimeouts`/read deadline a particular plan
         * configures, since it bounds cycles, not time. */
        private const val MAX_RESYNC_CYCLES_BEFORE_GIVING_UP = 5

        /** The literal strings `ObdTransportStatusMessage`'s Dart enum uses, not a Kotlin enum
         * name — see `CxBufferWriter`'s own class doc on why the buffer must match that spelling. */
        internal fun transportWireName(transport: ObdTransportStatusMessage): String = when (transport) {
            ObdTransportStatusMessage.OK -> "ok"
            ObdTransportStatusMessage.TIMEOUT -> "timeout"
            ObdTransportStatusMessage.OVERFLOW -> "overflow"
            ObdTransportStatusMessage.DISCONNECTED -> "disconnected"
            ObdTransportStatusMessage.REJECTED_BY_GUARD -> "rejectedByGuard"
            ObdTransportStatusMessage.WRITE_FAILED -> "writeFailed"
            ObdTransportStatusMessage.CANCELLED -> "cancelled"
            ObdTransportStatusMessage.NOT_YET_POLLED -> "notYetPolled"
        }

        /** Whether [scheduleReconnect] gives up instead of trying again, pulled out as a pure
         * function so it is testable without a running service.
         *
         * @param attempts reconnect attempts already made in this gap.
         * @param maxAttempts `ObdLimitsMessage.maxReconnectAttemptsPerGap`.
         * @param gapMs how long the gap has lasted so far, including time the device slept.
         * @param idleVehicleStopAfterMs `ObdLimitsMessage.idleVehicleStopAfterMs`: a gap this
         *   long without a successful vehicle read ends the recording like an idle vehicle does.
         * @return `null` to keep reconnecting; otherwise the phase and reason to end with —
         *   `interrupted` once the attempts budget is spent, `stopped` once the gap outlasted the
         *   idle limit, the attempts budget taking precedence when both hold. */
        internal fun reconnectGiveUp(
            attempts: Int,
            maxAttempts: Long,
            gapMs: Long,
            idleVehicleStopAfterMs: Long,
        ): ReconnectGiveUp? = when {
            attempts >= maxAttempts ->
                ReconnectGiveUp(CxRecordingPhase.INTERRUPTED, "reconnect attempts exhausted", ObdAutoSessionEndCauseMessage.CONNECTION_LOST)
            gapMs >= idleVehicleStopAfterMs ->
                ReconnectGiveUp(CxRecordingPhase.STOPPED, "vehicle unreachable, no reconnect within the idle limit", ObdAutoSessionEndCauseMessage.VEHICLE_UNREACHABLE)
            else -> null
        }

        /** What [onConsecutiveFailuresExceeded] does with one firing of that callback, pulled
         * out as a pure function so the policy/stopped-state decision is testable without a
         * running service. [ConsecutiveFailuresOutcome.escalate] tells the caller whether to
         * fall through to [beginOrContinueRecovery]/[ObdApi.disconnectForRecording] (which logs
         * [ConsecutiveFailuresOutcome.gapReason] itself, subject to its own already-reconnecting
         * guard) or merely log that reason directly and keep running. */
        internal fun consecutiveFailuresOutcome(
            policy: ObdConsecutiveFailuresPolicyMessage,
            pollerStopped: Boolean,
        ): ConsecutiveFailuresOutcome = when {
            policy == ObdConsecutiveFailuresPolicyMessage.RESYNC_AND_CONTINUE && !pollerStopped ->
                ConsecutiveFailuresOutcome(
                    "consecutive vehicle-read failures exceeded the configured limit, resyncing",
                    escalate = false,
                )
            policy == ObdConsecutiveFailuresPolicyMessage.RESYNC_AND_CONTINUE ->
                ConsecutiveFailuresOutcome(
                    "consecutive vehicle-read failures exceeded the configured limit, resync alone " +
                        "never recovered the connection, forcing a reconnect",
                    escalate = true,
                )
            else ->
                ConsecutiveFailuresOutcome(
                    "consecutive vehicle-read failures exceeded the configured limit",
                    escalate = true,
                )
        }
    }
}

/** Why [CxRecordingService.reconnectGiveUp] ends a recording instead of retrying. */
internal data class ReconnectGiveUp(val phase: CxRecordingPhase, val reason: String, val cause: ObdAutoSessionEndCauseMessage)

/** [CxRecordingService.consecutiveFailuresOutcome]'s result: [gapReason] is what gets logged;
 * [escalate] tells the caller whether to also force a disconnect-and-reconnect. */
internal data class ConsecutiveFailuresOutcome(val gapReason: String, val escalate: Boolean)
