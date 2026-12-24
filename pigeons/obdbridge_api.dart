// Pigeon input schema for the OBD/CX transport channel. This file is NOT
// shipped: it is consumed by the `pigeon` codegen tool (run via
// `dart run pigeon --input pigeons/obdbridge_api.dart`) to produce the
// Dart/Kotlin bindings. Edit this, then regenerate.
//
// Android only for now: the library has no iOS implementation yet, so no
// Swift output is configured here.
import 'package:pigeon/pigeon.dart';

@ConfigurePigeon(
  PigeonOptions(
    dartOut: 'lib/src/obdbridge_api.g.dart',
    kotlinOut: 'android/src/main/kotlin/de/noctunix/obdbridge/ObdApi.g.kt',
    kotlinOptions: KotlinOptions(package: 'de.noctunix.obdbridge'),
    dartPackageName: 'obdbridge',
  ),
)
/// Native platform capability report for the OBD transport.
/// Reported, never assumed — the UI and any later recording orchestration
/// branch on this instead of `Platform.isIOS`.
class ObdCapabilitiesMessage {
  ObdCapabilitiesMessage({
    required this.liveSession,
    required this.foregroundRecording,
    required this.backgroundRecording,
    required this.resumeAfterSystemKill,
    required this.autoConnectOnPresence,
  });

  bool liveSession;
  bool foregroundRecording;
  ObdBackgroundRecordingCapabilityMessage backgroundRecording;
  bool resumeAfterSystemKill;
  bool autoConnectOnPresence;
}

enum ObdBackgroundRecordingCapabilityMessage { none, eventDriven, continuous }

/// Abstract permission status — never an Android-specific runtime
/// permission name.
enum ObdPermissionStatusMessage {
  granted,
  denied,
  permanentlyDenied,
  restricted,
  bluetoothOff,
  unsupported,
}

/// One scan hit. [handle] is opaque and platform-assigned — never a BLE MAC
/// address. [advertisedName]/[rssi] are display-only.
class ObdAdapterMessage {
  ObdAdapterMessage({required this.handle, this.advertisedName, this.rssi});

  String handle;
  String? advertisedName;
  int? rssi;
}

enum ObdLinkStateValueMessage {
  idle,
  scanning,
  connecting,
  connected,
  running,
  suspendedByPlatform,
  disconnected,
  failed,
}

enum ObdLinkFailureMessage {
  permissionDenied,
  bluetoothOff,
  notFound,
  pairingWindowClosed,
  serviceMissing,
  timeout,
  platformError,
}

/// Connection state snapshot: a frozen field set of `state`,
/// `adapterHandle`, `failure` and `writeLength`.
class ObdLinkStateMessage {
  ObdLinkStateMessage({
    required this.state,
    this.adapterHandle,
    this.failure,
    this.writeLength,
  });

  ObdLinkStateValueMessage state;
  String? adapterHandle;
  ObdLinkFailureMessage? failure;
  int? writeLength;
}

/// One module's adapter-only setup sequence, already fully compiled and
/// policy-checked by the caller — native runs these literal commands, it
/// does not derive them from [protocol]/[moduleId].
class ObdModuleMessage {
  ObdModuleMessage({
    required this.moduleId,
    required this.protocol,
    required this.setup,
    this.readDeadlineMs,
    this.exemptFromQuietBackoff = false,
    this.gatedGroupId,
    this.shutsGatedGroupIds,
  });

  String moduleId;

  /// 6 (11-bit CAN) or 7 (29-bit CAN) — carried for diagnostics only; native
  /// never branches on it, the already-compiled [setup] commands are what
  /// actually run.
  int protocol;
  List<String> setup;

  /// Overrides `ObdLimitsMessage.vehicleReadDeadlineMs` for every step
  /// addressing this module, `null` to use the plan's own deadline. For an
  /// ECU that legitimately needs longer than the rest of the plan budgets
  /// for — one that answers NRC 0x78 (responsePending) and keeps extending
  /// P2* past the plan's default — rather than lengthening the deadline for
  /// every module just to accommodate the one slow one.
  int? readDeadlineMs;

  /// `true` keeps this module's steps on their planned cadence however often
  /// they answer NO DATA, instead of holding the whole module back under
  /// `ObdLimitsMessage.quietModuleBackoffMs`. For an ECU that is
  /// mostly silent but has real data in short windows, which a hold of
  /// minutes would mostly miss. The idle-vehicle stop still counts its NO
  /// DATA answers.
  bool exemptFromQuietBackoff;

  /// The [ObdGatedGroupMessage.groupId] of the gated group this module
  /// belongs to, `null` for a module that can always be read. Names a group
  /// of the plan; in an `enqueueOneShot` batch a name the running plan does
  /// not have leaves the module ungated, and `null` for a module id of the
  /// plan keeps what the plan said.
  String? gatedGroupId;

  /// The [ObdGatedGroupMessage.groupId] of every gated group a read on this
  /// module shuts, empty for none. A module cannot shut the group it belongs
  /// to. `null` means none in a plan; in an `enqueueOneShot` batch it keeps
  /// what the plan said for that module id.
  List<String>? shutsGatedGroupIds;
}

/// Modules the vehicle lets a tester reach only while certain other modules
/// are left alone. Observed on a gateway that drops requests to one set of
/// ECUs for some seconds after every request to another set, and for much
/// longer once such a request arrived while the first set was in use or a
/// request to the first set went unanswered.
///
/// The poller reads the group's modules (those naming it as
/// [ObdModuleMessage.gatedGroupId]) in bursts. While one of their recurring
/// steps is due or a one-shot for them is queued, the modules that shut the
/// group ([ObdModuleMessage.shutsGatedGroupIds]) are held back, from
/// [settleMs] before the group has recovered. [settleMs] after the last read
/// on one of those the group is open: its due steps and queued one-shots are
/// read back to back, ahead of everything else, for at most [maxOpenMs]. Its
/// recurring steps that would come due within [settleMs] + [recoverMs] are
/// read along, each once, since the group cannot be read again any sooner.
/// The burst also ends when nothing has been left to read for the group for
/// 300 ms, or with a read on it that draws no answer; one-shots still queued
/// for that module are then reported `cancelled`. After that the group is
/// shut for [recoverMs], counted from the end of the burst and, if it
/// answered, again from the first read on a module that shuts it, and those
/// modules are read again.
///
/// Reads on a shutting module, priority steps, one-shots and follow-ups
/// included, are late by up to [settleMs] + [maxOpenMs] plus one read while
/// a burst is prepared and runs; reads on other modules by up to
/// [maxOpenMs] plus one read. Within a recording the state of a group
/// outlives a dropped link.
class ObdGatedGroupMessage {
  ObdGatedGroupMessage({
    required this.groupId,
    required this.settleMs,
    required this.recoverMs,
    required this.maxOpenMs,
    this.firstReadSetup,
  });

  String groupId;

  /// How long after the start of the last read on a module that shuts the
  /// group its own modules answer again, milliseconds.
  int settleMs;

  /// How long the group stays unreachable once it was shut, milliseconds.
  /// Longer than [settleMs]: the modules that shut the group are read in the
  /// time between.
  int recoverMs;

  /// The longest one burst of reads on the group keeps everything else
  /// waiting, milliseconds, counted from its first read.
  int maxOpenMs;

  /// Adapter timing commands (`ATAT`, `ATST`) for the first read on each of
  /// the group's modules in a burst, `null` or empty for none: an ECU behind
  /// such a gateway takes longer for its first answer than for the ones
  /// right after it. The module's own timing, else the plan's, is restored
  /// before its next read.
  List<String>? firstReadSetup;
}

/// One vehicle-read step: the already-policy-checked command text plus the
/// one responder header its answer must come from, and the module it runs
/// under.
class ObdStepMessage {
  ObdStepMessage({
    required this.signalId,
    required this.moduleId,
    required this.command,
    required this.responseHeader,
    required this.intervalMs,
    this.priority = false,
    this.followUpOf,
    this.runOnce = false,
  });

  String signalId;
  String moduleId;
  String command;
  String responseHeader;

  /// Time between two issuances of this step, milliseconds: the step is due
  /// again this long after its last read completed. Right after a read of
  /// another step of the same module it can be read up to a tenth of the
  /// interval (at most 5 s) before it is due; such an early read does not
  /// bring the following ones forward.
  int intervalMs;

  /// `true` serves this recurring step as soon as it is due, ahead of every
  /// non-priority recurring step, so a long backlog of overdue steps cannot
  /// delay it; among due priority steps the one latest relative to its
  /// interval goes first. Meant for a handful of core steps. A one-shot step
  /// that sets it is queued behind the priority one-shots already waiting but
  /// ahead of every other one.
  bool priority;

  /// The `signalId` of another step of the same plan (or of the same
  /// `enqueueOneShot` batch) that makes this one a follow-up read, `null` for
  /// an ordinary step. A follow-up is never scheduled on its own: whenever
  /// the step it names completes with a positive reply (a positive UDS
  /// response carrying at least one payload byte; `NO DATA`, a negative
  /// response, a timeout or a transport error trigger nothing), every
  /// follow-up naming it is queued as a priority one-shot, in plan order, and
  /// [intervalMs] is ignored. For an ECU that answers only briefly after a
  /// probe. It must name a step that is not itself a follow-up.
  String? followUpOf;

  /// Whether this step runs exactly once per recording (or live session)
  /// instead of recurring. When polling starts it is queued as a priority
  /// one-shot: behind the priority one-shots already waiting, ahead of every
  /// other one, in plan order among the run-once steps. It runs after the
  /// first due recurring read, not before it. [intervalMs] is ignored.
  ///
  /// An answer, a timeout, an overflow or a guard rejection counts as having
  /// run: the step is not repeated, also not when the recording reconnects
  /// after a dropped link. A link-level outcome (module setup failed, write
  /// failed, link lost, or the poller stopped while the step waited or was in
  /// flight) does not count; it is reported `cancelled` or with its failure,
  /// and the step is queued again after the next successful read or a resync,
  /// and on the next connection of the recording, at most three attempts in
  /// total. The follow-ups of a run-once step are handled the same way.
  ///
  /// Its result surfaces like a one-shot result, through
  /// [ObdEventsApi.onOneShotResult] with `oneShot: true`. Run-once steps take
  /// no part in quiet-module backoff or idle-vehicle detection. Invalid
  /// together with [followUpOf], and in an `enqueueOneShot` batch, where every
  /// step already runs once.
  bool runOnce;
}

/// What a recording does once [ObdLimitsMessage.maxConsecutiveTimeouts] is reached.
enum ObdConsecutiveFailuresPolicyMessage {
  /// Drops the connection and runs the existing reconnect path — the original, pre-0.2.1
  /// behavior, kept as the default so a caller that never sets this field keeps getting it.
  endRecording,

  /// Lets the command session's own resync sequence (already triggered by the failures that
  /// ran the counter up) keep running and the poller keep polling, instead of ending the
  /// recording outright — but only for a bounded number of these cycles with no successful
  /// read in between (the Android implementation fixes this bound internally; it is not a
  /// field of this plan). Once that bound is exhausted, the recording forces the exact same
  /// disconnect-and-reconnect path [endRecording] always takes, with the same consequences:
  /// any one-shot reads still queued at that point come back `cancelled`, each forced cycle
  /// counts against [ObdLimitsMessage.maxReconnectAttemptsPerGap] (that budget only resets on
  /// an actual successful read), and the recording can end as `INTERRUPTED` with "reconnect
  /// attempts exhausted" under this policy too, something that could never happen before.
  resyncAndContinue,
}

class ObdLimitsMessage {
  ObdLimitsMessage({
    required this.maxResponseBytes,
    required this.adapterStepDeadlineMs,
    required this.vehicleReadDeadlineMs,
    required this.maxReadsPerSecond,
    required this.maxConsecutiveTimeouts,
    this.onConsecutiveFailures =
        ObdConsecutiveFailuresPolicyMessage.endRecording,
    required this.idleVehicleStopAfterMs,
    this.quietModuleBackoffMs = 0,
    required this.reconnectBackoffMinMs,
    required this.reconnectBackoffMaxMs,
    required this.maxReconnectAttemptsPerGap,
    required this.maxRecordingMs,
    required this.maxBufferBytes,
  });

  int maxResponseBytes;
  int adapterStepDeadlineMs;
  int vehicleReadDeadlineMs;
  int maxReadsPerSecond;

  /// Consecutive failed vehicle-read attempts (any non-`ok` transport status) before
  /// [onConsecutiveFailures] applies — the first failure already triggers the command
  /// session's own resync, this is the budget for a *second* one right after.
  int maxConsecutiveTimeouts;

  /// What happens once [maxConsecutiveTimeouts] is reached. Default
  /// [ObdConsecutiveFailuresPolicyMessage.endRecording] for compatibility with a caller built
  /// against an older version of this field's absence.
  ObdConsecutiveFailuresPolicyMessage onConsecutiveFailures;

  /// Stop polling and report the recording ended once every vehicle-read signal has answered
  /// `NO DATA` for this long — a parked vehicle whose bus has gone to sleep, not a transport
  /// failure. A connection gap that lasts this long without a successful vehicle read (an
  /// adapter that powered down with the vehicle) ends the recording the same way, as
  /// `stopped`, regardless of [maxReconnectAttemptsPerGap].
  int idleVehicleStopAfterMs;

  /// Recording-only: once three recurring reads in a row on one module (or
  /// every one of its steps, if it has fewer) answer `NO DATA`, that module's
  /// steps are held back for this long before a single read probes it again —
  /// an ECU that went to sleep otherwise costs a full adapter timeout per
  /// planned step. One-shot reads are unaffected. `0` (the default) disables
  /// this.
  int quietModuleBackoffMs;
  int reconnectBackoffMinMs;
  int reconnectBackoffMaxMs;
  int maxReconnectAttemptsPerGap;

  /// Recording-only: total runtime after which the recording ends on its own.
  int maxRecordingMs;

  /// Recording-only: buffer file size after which the recording ends visibly rather than
  /// overwriting anything already written.
  int maxBufferBytes;
}

/// A fully compiled poll plan. Every command in [init], [resync], [modules]
/// and [steps] has already passed the caller's own `CommandPolicy` before
/// this message is built; native's `HardGuard` still checks each one again
/// immediately before writing it — two independent gates, not one.
class ObdPlanMessage {
  ObdPlanMessage({
    required this.planId,
    required this.planVersion,
    required this.formatVersion,
    required this.init,
    required this.resync,
    required this.modules,
    required this.steps,
    required this.limits,
    this.gatedGroups,
  });

  String planId;
  int planVersion;
  int formatVersion;
  List<String> init;
  List<String> resync;
  List<ObdModuleMessage> modules;
  List<ObdStepMessage> steps;
  ObdLimitsMessage limits;

  /// The gated module groups of the vehicle, `null` or empty for none.
  List<ObdGatedGroupMessage>? gatedGroups;
}

/// Outcome of one step's most recently attempted execution.
/// [notYetPolled] is this package's own addition to the transport-status
/// vocabulary a buffered recording's own stored outcome otherwise carries: a
/// live view asking for a signal's state before its first poll has run needs
/// a distinguishable "nothing happened yet", not a fabricated transport
/// failure.
enum ObdTransportStatusMessage {
  ok,
  timeout,
  overflow,
  disconnected,
  rejectedByGuard,
  writeFailed,
  cancelled,
  notYetPolled,
}

/// The most recent attempt at one signal's step. [rawResponseText] is the
/// adapter's literal response text (echo and trailing prompt already
/// stripped) — set only when [transport] is [ObdTransportStatusMessage.ok];
/// decoding it into a typed value is the caller's job, native never
/// interprets vehicle bytes.
class ObdSignalExchangeMessage {
  ObdSignalExchangeMessage({
    required this.signalId,
    required this.transport,
    this.rawResponseText,
    this.requestedAtEpochMs,
    this.receivedAtEpochMs,
    this.monotonicElapsedNs,
  });

  String signalId;
  ObdTransportStatusMessage transport;
  String? rawResponseText;
  int? requestedAtEpochMs;
  int? receivedAtEpochMs;

  /// Nanoseconds elapsed on the connection's own monotonic clock between
  /// `connect()` succeeding and this response's receipt — continuous and
  /// immune to wall-clock jumps, paired with [ObdLiveStateMessage.timebaseId].
  int? monotonicElapsedNs;
}

/// The bundled live-view query result: link status plus the latest attempt
/// for every signal the caller asked about, in one call — so the UI never
/// has to update once per BLE fragment. A signal absent from [exchanges]
/// was not part of the request;
/// one present with [ObdSignalExchangeMessage.transport] ==
/// [ObdTransportStatusMessage.notYetPolled] has never answered since the
/// current [timebaseId] began.
class ObdLiveStateMessage {
  ObdLiveStateMessage({
    required this.link,
    required this.timebaseId,
    required this.exchanges,
  });

  ObdLinkStateMessage link;

  /// Identifies the monotonic clock [ObdSignalExchangeMessage.monotonicElapsedNs]
  /// values are relative to. A fresh connect always gets a fresh id.
  String timebaseId;
  List<ObdSignalExchangeMessage> exchanges;
}

/// Display texts for the recording's persistent notification — Android
/// requires a foreground service to show one, there is no way to opt out.
/// Every word is supplied by the caller; this message only carries it
/// across.
class ObdRecordingNotificationMessage {
  ObdRecordingNotificationMessage({
    required this.channelName,
    required this.title,
    required this.body,
    required this.stopActionLabel,
    this.connectingBody,
  });

  String channelName;
  String title;
  String body;
  String stopActionLabel;

  /// Shown instead of [body] while a recording started by the paired
  /// adapter appearing is still connecting to it; `null` keeps [body].
  String? connectingBody;
}

/// Caller-supplied, platform-specific values this library has no business
/// hardcoding: the activity a tap on the recording notification should
/// open, the small icon resource it should show, the `SharedPreferences`
/// file the restart marker is kept in, and the identifier string the buffer
/// header's `format` field carries. Call [NativeObdApi.configure] once,
/// before any other method — it also resolves any recording abandoned by a
/// previous, killed process, which needs [sharedPreferencesName] to look in
/// the right place.
class ObdBridgeConfigMessage {
  ObdBridgeConfigMessage({
    required this.activityClassName,
    required this.smallIconResourceName,
    required this.sharedPreferencesName,
    required this.bufferFormatId,
    this.autoStartSuppressionMinutes,
  });

  /// Fully qualified class name (`Class.forName`) of the `Activity` the
  /// recording notification's tap action opens.
  String activityClassName;

  /// Name of a `mipmap`/`drawable` resource in the host app, resolved at
  /// runtime (`Resources.getIdentifier`) rather than a resource id, which
  /// would be meaningless across the plugin/app boundary.
  String smallIconResourceName;

  /// `SharedPreferences` file name backing the recording restart marker.
  String sharedPreferencesName;

  /// The buffer header's `format` field. Callers that already shipped a
  /// different value (e.g. an app that moved its own recorder here) keep
  /// using theirs so previously recorded buffers still import correctly.
  String bufferFormatId;

  /// After a recording native started on its own was stopped for being idle
  /// or by the user, and its link was released, native starts no further one
  /// until the adapter was seen leaving or this many minutes passed. Prevents
  /// an empty recording loop next to a parked car, where the adapter
  /// advertises again as soon as the link is released. `null` means 30;
  /// values are clamped to 0..1440 (`0` disables the pause).
  int? autoStartSuppressionMinutes;
}

/// Caller-chosen behaviour for one recording, independent of [ObdPlanMessage]
/// (which only ever carries vehicle-read content, never operational
/// policy).
class ObdRecordingOptionsMessage {
  ObdRecordingOptionsMessage({
    this.holdWakeLock = false,
    this.resumeAfterSystemKill = false,
  });

  /// Holds a `PARTIAL_WAKE_LOCK` for the recording's lifetime when `true`,
  /// released on every exit path (stop, idle stop, max duration, error,
  /// service destroy). Default `false`: a recording otherwise relies on the
  /// foreground service alone, which keeps the process alive but does not
  /// keep the CPU awake under Doze/screen-off.
  bool holdWakeLock;

  /// Reserved for a future actual resume-after-kill implementation; not yet
  /// honored. `CxRecordingService` has no self-restart today (see its own
  /// class doc) — a process kill always ends an abandoned recording as
  /// `interrupted` via the restart marker, regardless of this flag. Default
  /// `false` matches that existing, unconditional behaviour.
  bool resumeAfterSystemKill;
}

/// Starts a buffered recording. [sessionId] is a UUIDv7 minted by the
/// caller; [bufferFilePath] is likewise chosen by the caller (native only
/// appends to it). [plan] carries the same compiled, policy-checked plan
/// [NativeObdApi.startLive] takes — recording and live view run the
/// identical commands, just with the result written to a file instead of
/// only cached in memory.
class ObdStartRecordingRequest {
  ObdStartRecordingRequest({
    required this.sessionId,
    required this.vehicleId,
    required this.bufferFilePath,
    required this.startedAtEpochMs,
    required this.plan,
    required this.options,
    this.notification,
  });

  String sessionId;
  String vehicleId;
  String bufferFilePath;
  int startedAtEpochMs;
  ObdPlanMessage plan;
  ObdRecordingOptionsMessage options;

  /// `null` only where the platform would never show a notification at all —
  /// Android's foreground-service requirement means this is in practice
  /// always set there.
  ObdRecordingNotificationMessage? notification;
}

enum ObdRecordingStateValueMessage {
  idle,
  recording,
  suspendedByPlatform,
  stopped,
  interrupted,
}

/// Current recording state, polled by the caller rather than pushed —
/// mirrors [NativeObdApi.linkState]/[liveState]'s own "caller asks" shape
/// rather than adding a second, parallel event channel.
class ObdRecordingStateMessage {
  ObdRecordingStateMessage({
    this.sessionId,
    required this.state,
    required this.lastFlushedSequence,
    required this.bufferBytes,
    required this.gapCount,
    this.writeError,
    required this.resumedAfterRestart,
    required this.oneShotQueueDepth,
  });

  String? sessionId;
  ObdRecordingStateValueMessage state;
  int lastFlushedSequence;
  int bufferBytes;
  int gapCount;

  /// Set once a buffer write/flush has failed; the recording state is then
  /// [ObdRecordingStateValueMessage.interrupted].
  String? writeError;

  /// `true` only when a recording that was still pending after a process
  /// restart is actually continuing (polling resumed on the same, still
  /// pending session). Always `false` in this package: a restart here only
  /// ever recognizes an abandoned recording as `interrupted`, it never
  /// resumes one.
  bool resumedAfterRestart;

  /// Number of steps still waiting in [NativeObdApi.enqueueOneShot]'s queue
  /// for the currently running recording — `0` whenever none is running.
  /// Lets a caller pace further enqueueing instead of racing the native-side
  /// bound.
  int oneShotQueueDepth;
}

/// Outcome of one [NativeObdApi.enqueueOneShot] call.
enum ObdOneShotEnqueueResultMessage {
  /// The whole batch was queued.
  accepted,

  /// Queuing the whole batch would have exceeded the native-side bound; none
  /// of it was queued — never a partial enqueue.
  queueFull,

  /// No recording is currently running to queue the batch against.
  noActiveRecording,
}

/// State of the one-time pairing through the platform's companion-device
/// mechanism and of the presence observation built on it. The adapter is
/// only ever identified by [adapterHandle], never by its address.
class ObdCompanionStatusMessage {
  ObdCompanionStatusMessage({
    required this.supported,
    required this.presenceSupported,
    required this.paired,
    this.adapterHandle,
    this.advertisedName,
    required this.presenceObserved,
    required this.autoRecordingArmed,
    required this.connectGranted,
  });

  /// The platform can pair an adapter at all (Android 8.0 / API 26 and up).
  bool supported;

  /// The platform can also report the paired adapter coming into and
  /// leaving radio range (Android 12 / API 31 and up). Below that,
  /// pairing still lets [NativeObdApi.connect] reach the adapter without a
  /// scan, but [presenceObserved] can never become `true`.
  bool presenceSupported;
  bool paired;

  /// Stable across process restarts for as long as the pairing exists; the
  /// value [NativeObdApi.connect] accepts without a prior scan.
  String? adapterHandle;

  /// Display-only name the platform recorded at pairing time.
  String? advertisedName;

  /// Presence observation was requested and the platform accepted it.
  bool presenceObserved;

  /// A request stored by [NativeObdApi.setAutoRecording] will be started
  /// when the adapter appears.
  bool autoRecordingArmed;

  /// The permission needed to connect to the paired adapter without a scan
  /// is granted (`BLUETOOTH_CONNECT` from API 31, nothing below).
  /// [NativeObdApi.permissionStatus] still describes scanning and so reports
  /// denied for a host that only ever connects to a paired adapter.
  bool connectGranted;
}

/// Why an automatically started recording ended, or why it never began.
/// Causes marked "Start" only occur with [ObdAutoSessionMessage.failedStart]
/// set, causes marked "Recording" only without it; the rest occur with
/// either.
enum ObdAutoSessionEndCauseMessage {
  /// Recording: no signal returned data for the plan's idle limit; the car
  /// is parked.
  vehicleIdle,

  /// Recording: the link dropped and no reconnect succeeded within the idle
  /// limit.
  vehicleUnreachable,

  /// Recording: the notification's stop action or [NativeObdApi.stopRecording].
  userStop,

  /// Recording: [ObdLimitsMessage.maxRecordingMs] was reached.
  maxDuration,

  /// Recording: [ObdLimitsMessage.maxBufferBytes] was reached.
  bufferLimit,

  /// The buffer file could not be opened or written.
  bufferWriteFailed,

  /// Recording: the plan's `init` sequence failed.
  adapterInitFailed,

  /// Recording: the link dropped and the reconnect attempts were exhausted.
  connectionLost,

  /// The recording service was destroyed.
  serviceDestroyed,

  /// Recording: the process died without a clean stop; the buffer holds
  /// everything flushed until then.
  processEnded,

  /// Start: the paired adapter did not answer within the connect attempts.
  adapterUnreachable,

  /// Start: there was no pairing, or it was removed while connecting.
  adapterUnpaired,

  /// Start: Bluetooth is off or the connect permission is missing.
  bluetoothUnavailable,

  /// Start: stopped (by the user or by [NativeObdApi.forgetAdapter]) while
  /// the adapter was still connecting.
  stoppedBeforeConnect,

  /// Start: the platform refused to start the foreground service.
  foregroundStartRefused,

  /// Start: the connection was not usable for recording.
  noConnection,

  /// Start: the process ended before the start got far enough to record.
  startIncomplete,

  /// Not recorded: stored by an older version under a reason text this one
  /// does not map, or by a newer version with a cause this one lacks.
  unknown,
}

/// One recording native started on its own (see
/// [NativeObdApi.setAutoRecording]), kept until the host acknowledges it so
/// the host can import the buffer even though no Dart code ran at the time.
class ObdAutoSessionMessage {
  ObdAutoSessionMessage({
    required this.sessionId,
    required this.bufferFilePath,
    required this.startedAtEpochMs,
    this.endedAtEpochMs,
    this.endReason,
    this.endCause,
    this.failedStart = false,
  });

  String sessionId;
  String bufferFilePath;
  int startedAtEpochMs;

  /// `null` while the recording may still be running.
  int? endedAtEpochMs;

  /// Diagnostic text for [endCause], not meant to be matched on.
  String? endReason;

  /// Set exactly when [endedAtEpochMs] is.
  ObdAutoSessionEndCauseMessage? endCause;

  /// The recording never began, so there is nothing to import.
  bool failedStart;
}

/// Host API implemented in Kotlin (Android). Every method is total: it
/// resolves a value, never throws across the channel. Android's
/// implementation is `ObdApi.kt`, backed by one shared instance owning a
/// `CxBleClient` and a `CxCommandSession` — not recreated per Flutter page,
/// so a live view and a later recording page share one connection rather
/// than opening a second GATT client.
@HostApi()
abstract class NativeObdApi {
  /// Whether the OBD transport exists on this platform/build at all.
  bool isObdSupported();

  /// Supplies the caller-specific values [ObdBridgeConfigMessage] carries.
  /// Call this once, before any other method on this API — see that
  /// message's own doc comment.
  void configure(ObdBridgeConfigMessage config);

  @async
  ObdCapabilitiesMessage capabilities();

  @async
  ObdPermissionStatusMessage permissionStatus();

  /// Requests the Bluetooth runtime permissions this platform needs, if not
  /// already granted, so the system dialog actually appears.
  @async
  ObdPermissionStatusMessage requestPermissions();

  /// Pairing and presence state; a pure read.
  ObdCompanionStatusMessage companionStatus();

  /// Pairs the CX adapter once through the platform's companion-device
  /// dialog and remembers it across process restarts. Resolves the status
  /// after the user answered the dialog; [ObdCompanionStatusMessage.paired]
  /// is `false` when pairing is unsupported, no `Activity` is attached,
  /// the user declined, or nothing was found. Pairing again while already
  /// paired replaces the previous pairing.
  @async
  ObdCompanionStatusMessage pairAdapter();

  /// Stops presence observation, removes the platform pairing and erases
  /// everything remembered about the adapter, including the stored
  /// [setAutoRecording] request.
  @async
  ObdCompanionStatusMessage forgetAdapter();

  /// Starts or stops the platform watching for the paired adapter. A no-op
  /// without a pairing or below API 31 (see
  /// [ObdCompanionStatusMessage.presenceSupported]).
  ObdCompanionStatusMessage setPresenceObservation(bool enabled);

  /// Stores (or, with `null`, clears) the recording native starts on its
  /// own when the paired adapter appears and nothing is recording yet,
  /// without a Flutter engine. [ObdStartRecordingRequest.sessionId] and
  /// [ObdStartRecordingRequest.startedAtEpochMs] are replaced at every
  /// start with a fresh UUIDv7 and the current time, and every
  /// `{sessionId}` in [ObdStartRecordingRequest.bufferFilePath] with that
  /// id, so one stored request yields a new buffer per trip. A request
  /// whose path has no `{sessionId}` is rejected by the Dart facade.
  ///
  /// The request is discarded natively when the host app's version code
  /// differs from the one it was stored under, so an app update never runs
  /// an old plan before the host stored it again.
  void setAutoRecording(ObdStartRecordingRequest? request);

  /// Every automatically started recording not yet acknowledged, oldest
  /// first, including ones whose start failed. Survives
  /// [forgetAdapter]: the buffers stay on disk until acknowledged.
  List<ObdAutoSessionMessage> pendingAutoSessions();

  /// Forgets [sessionId]; a no-op for an unknown id. Call after the buffer
  /// was imported (see [acknowledgeImported]).
  void acknowledgeAutoSession(String sessionId);

  /// Scans for up to [durationMs] and resolves every adapter discovered
  /// advertising the CX UART service; adapter selection stays with the
  /// caller — this never auto-connects.
  @async
  List<ObdAdapterMessage> scanAdapters(int durationMs);

  /// Connects to the deliberately chosen [handle]. Does not yet run any
  /// vehicle read — call [startLive] once connected.
  @async
  ObdLinkStateMessage connect(String handle);

  @async
  void disconnect();

  ObdLinkStateMessage linkState();

  /// Runs [plan]'s module setup once, then repeatedly issues every step at
  /// its own `intervalMs`, caching the latest attempt per signal for
  /// [liveState] to read. `false` if no connection is active or a plan is
  /// already running.
  @async
  bool startLive(ObdPlanMessage plan);

  /// Stops polling; the underlying BLE connection stays up — a live view
  /// closing does not disconnect the adapter out from under a later
  /// recording that might reuse the same connection.
  @async
  void stopLive();

  /// The bundled query backing the live view: current [ObdLinkStateMessage],
  /// the running plan's [ObdLiveStateMessage.timebaseId], and the latest
  /// attempt for each of [signalIds] — one call, no per-fragment updates.
  @async
  ObdLiveStateMessage liveState(List<String> signalIds);

  /// Starts a foreground-service-backed recording of [request.plan] into
  /// [request.bufferFilePath], reusing whatever connection is already
  /// active — `false` if none is, or a recording is already running.
  /// Takes over the existing connection without opening a second GATT
  /// client; it also takes over the one poller that connection ever runs,
  /// from a live session that was polling on it — [startLive] refuses for
  /// as long as this recording exists, there is never a second, concurrent
  /// poller on the same connection.
  @async
  bool startRecording(ObdStartRecordingRequest request);

  /// Appends [modules]' setup and [steps] to the currently running
  /// recording's one-shot queue — each step is read exactly once (its
  /// `intervalMs` is ignored), using the given or already-planned module's
  /// setup, interleaved into the poller's idle time between due recurring
  /// steps so recurring steps keep their timing. Every command [modules] and
  /// [steps] carry has already passed the caller's own `CommandPolicy` and
  /// `HardGuard`, exactly like a plan's commands.
  ///
  /// Resolves [ObdOneShotEnqueueResultMessage.noActiveRecording] if no
  /// recording is running, and [ObdOneShotEnqueueResultMessage.queueFull]
  /// without queuing anything at all if the whole batch would not fit in the
  /// native-side bounded queue — never a partial enqueue, never a silent
  /// drop. Results are written to the recording's buffer like any other
  /// exchange (with an added `oneShot` field) and also delivered through
  /// [ObdEventsApi.onOneShotResult]. The queue is cleared when the recording
  /// ends.
  ///
  /// Every accepted step of [steps], follow-ups included, gets exactly one
  /// result: a follow-up whose probe in this batch does not answer positively,
  /// or that is still waiting when the recording ends, comes back
  /// `cancelled`. Follow-ups of a recurring plan step are not host-enqueued
  /// and carry no such guarantee; they are queued only after a positive reply
  /// and also surface through [ObdEventsApi.onOneShotResult].
  @async
  ObdOneShotEnqueueResultMessage enqueueOneShot(
    List<ObdModuleMessage> modules,
    List<ObdStepMessage> steps,
  );

  /// Stops the recording identified by [sessionId]; a mismatched or absent
  /// id is a no-op. The underlying connection stays up, exactly like
  /// [stopLive].
  @async
  void stopRecording(String sessionId);

  /// Current recording state — polled, not pushed, same shape as
  /// [linkState]/[liveState].
  ObdRecordingStateMessage recordingState();

  /// Tells native that [sessionId]'s buffer has been durably imported up to
  /// [lastSequence] and the file may be forgotten. Never deletes the buffer
  /// file itself — the caller owns that, and only after this call returns,
  /// so a channel failure here never races a deletion against an import
  /// that has not actually committed. A no-op for a [sessionId] this side
  /// no longer recognizes (already forgotten, or belongs to the currently
  /// running recording) — safe to call long after the fact, or more than
  /// once for the same session.
  @async
  void acknowledgeImported(String sessionId, int lastSequence);
}

/// Flutter API — live-display only: never authoritative, never the only way
/// a caller learns the current state (every state is also obtainable via
/// [NativeObdApi.linkState]/[NativeObdApi.liveState]).
@FlutterApi()
abstract class ObdEventsApi {
  void onLinkState(ObdLinkStateMessage state);

  /// One [NativeObdApi.enqueueOneShot] step's most recently attempted
  /// execution — display-only, same as [onLinkState]: a caller that misses
  /// an event (not yet listening, a dropped Flutter engine, …) can still
  /// recover every result from the recording's buffer once imported.
  void onOneShotResult(ObdSignalExchangeMessage result);
}

/// Presence events for the paired adapter, kept apart from [ObdEventsApi]
/// so existing implementers of that interface are unaffected.
@FlutterApi()
abstract class ObdPresenceEventsApi {
  /// The paired adapter came into (`true`) or left (`false`) radio range
  /// while a Flutter engine was attached. An adapter that is connected
  /// stops advertising, so `false` does not mean the trip is over.
  void onAdapterPresence(bool present);
}
