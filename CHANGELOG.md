## 0.12.0

- Gated groups: a plan can name modules the vehicle only admits while other
  modules are left alone (`ObdPlanMessage.gatedGroups`,
  `ObdModuleMessage.gatedGroupId`, `ObdModuleMessage.shutsGatedGroupIds`).
  The poller then reads such a group in bursts: it holds the modules that
  shut it back for `settleMs`, reads the group's due steps and queued
  one-shots back to back for at most `maxOpenMs`, the steps first, and
  leaves it alone for `recoverMs` afterwards. Steps of the group that would
  come due before it can be read again are read along. An unanswered read
  on the group ends the burst, and the one-shots still queued for that
  module come back `cancelled`. `firstReadSetup` gives the first read on
  each module of a burst its own adapter timing. Within a recording the
  state of a group outlives a dropped link. See the README section on
  modules the vehicle admits only while others are left alone.
- A queued one-shot whose module is held back because of a gated group no
  longer blocks the queue: the first one-shot that may run is taken. A plan
  without gated groups runs exactly as before.
- Pigeon change: `ObdGatedGroupMessage` is new, `ObdModuleMessage` and
  `ObdPlanMessage` gain optional fields. A stored auto-recording request
  written by an older version loads unchanged.

## 0.11.0

- The connection asks Android for a short BLE connection interval
  (`CONNECTION_PRIORITY_HIGH`) once the notification subscription is set
  up. Every adapter command is one write and one notification, each
  waiting for the next connection event, so at the default interval a
  command spent most of its time waiting for the link. The phone's radio
  wakes more often for as long as the connection lasts; a peripheral or
  phone that refuses the request keeps its interval. No Pigeon or wire
  change.

## 0.10.0

- Recurring reads on one module are kept together, because a module switch
  costs several BLE round trips and a read one. Which due step is served is
  decided as before: a due priority step first, then shortest-interval and
  overdue steps in turn, over all modules. But before the adapter is
  switched away, further steps of the active module are read along
  ("riders"): steps that are due, or will be within a tenth of their
  interval (at most 5 s). Riders are bounded so that they cannot crowd out
  that order. A visit takes them only up to eight reads; at most seven in a
  row go ahead of a due step of another module; and they hold that step's
  turn back by no more than a tenth of its interval (at most 5 s), so a
  step whose interval is shorter than ten reads is not held back at all. A
  due priority step is never delayed by riders. A plan on a single module
  is ordered as before; only the early reads and the start phases below
  apply to it.
- The timing meaning of `ObdStepMessage.intervalMs` changed: it is no
  longer a strict minimum between two reads of a step. A step can be read
  up to a tenth of its interval (at most 5 s) early, but only right after
  another recurring read on its module, never on its own. An early read does
  not bring the following ones forward: the step is due again one interval
  after the time it was due, so over time it is not read more often than
  every `intervalMs`, while a single gap can be shorter by that allowance.
  Its turn can also come later by the same allowance when riders on
  another module go first.
- One-shots: a priority one-shot (a host's priority step, a follow-up, a
  run-once step) and a one-shot for the module already active run after the
  next recurring read, as before. An ordinary one-shot that needs a module
  switch used to run after every recurring read; it is now held back while
  further recurring steps of the active module are being read, for at most
  eight recurring reads since the last one-shot read. A recurring step is
  still delayed by at most four one-shot reads.
- Start phases changed: steps sharing an interval are no longer spread
  across it one by one but by module. Each module's steps of that interval
  form chunks of at most eight, in plan order, and a whole chunk starts at
  the offset its first step had before (`intervalMs * position / count`
  among the steps of that interval). The first steps of every interval are
  therefore still due at start, a step whose interval no other step shares
  is due at start whatever its interval, a module's only step of an
  interval keeps exactly its former offset, and no step starts later than
  before; the other steps of a chunk start earlier, together with its first.
  A plan on a single module opens with at most eight reads per interval
  back to back, at the plan's read rate, instead of one.
- Fixed: when an `enqueueOneShot` batch brought a different `setup` for a
  module id that was the active module at that moment, its reads went out
  under the former addressing. The new setup is now sent first.
- Quiet-module backoff, idle-vehicle detection and the rate limit are
  unchanged. A silent module is still held after three `NO DATA` reads in a
  row, which can now be consecutive reads of one visit. No Pigeon or wire
  change; the `ObdStepMessage.intervalMs` documentation describes the new
  timing.

## 0.9.0

- `ObdAutoSessionMessage.endCause` (`ObdAutoSessionEndCauseMessage`, `null`
  while running) and `failedStart`: why an automatically started recording
  ended, or why its start failed, as a value instead of only the diagnostic
  `endReason` text, which stays. A process kill is `processEnded`, a start
  the process did not finish `startIncomplete`; `failedStart` marks every
  entry without a buffer to import. The cause is persisted with the entry.
  Entries stored by earlier versions get theirs from the exact reason texts
  0.8.0 wrote, else `unknown`, as does a cause name this version
  does not know. The Pigeon contract grew by an enum and two fields (the
  channel codec ids of later types shifted), hence the minor bump.

## 0.8.0

- `ObdStepMessage.runOnce` (default `false`): a plan step that runs exactly
  once per recording instead of recurring, e.g. every ECU's fault memory
  (`1902FF`) at the start of a drive. Native queues it as a priority
  one-shot when the poller starts (it runs after the first due recurring
  read), also in a recording the service started without a Flutter engine;
  its result is buffered and reported like any one-shot result. A reconnect
  within the same recording does not run it again once it counts as run (an
  answer, a timeout, an overflow, a guard rejection). A link-level outcome
  (module setup failed, write failed, link lost, poller stopped) does not
  count: the step is queued again after the next successful read, a resync
  or the next connection, at most three attempts per recording, and the
  follow-ups of a run-once probe survive a link loss the same way. Run-once
  steps take no part in quiet-module backoff or idle-vehicle detection.
  `ObdBridge` and native reject a `runOnce` follow-up and a `runOnce` step
  in an `enqueueOneShot` batch. Run-once results surface through
  `onOneShotResult` with `oneShot: true`, so their `signalId`s must not
  overlap with ids the host enqueues ad hoc.
- A one-shot that is in flight when the recording stops is now reported
  `cancelled` too, instead of getting no result.
- The Pigeon contract grew by `runOnce`, hence the minor bump.

## 0.7.0

- `ObdStepMessage.followUpOf` (default `null`): the `signalId` of another step
  of the same plan or `enqueueOneShot` batch. Such a step is never scheduled
  on its own; whenever the step it names completes with a positive UDS reply
  (at least one payload byte after the echoed identifier), it is queued as a
  priority one-shot, in plan order. For an ECU that answers only for a few
  seconds after a probe: the follow-up reads now happen natively, also in a
  recording the service started without a Flutter engine, and are buffered
  and reported like any one-shot result. `ObdBridge` and native reject a
  `followUpOf` that names an unknown step, itself or another follow-up.
  Follow-ups of a plan step surface through `onOneShotResult` with
  `oneShot: true`, so their `signalId`s must not overlap with ids the host
  enqueues ad hoc. The Pigeon contract grew by this field, hence the minor
  bump.

## 0.6.0

- A module whose `setup` contains `ATAT`/`ATST` commands gets that adapter
  timing whenever the poller switches to it; the next module without such
  commands gets the timing the plan's `init` left back (its last
  `ATAT`/`ATST`, else `ATAT1`/`ATST32`). Lets one slow ECU wait longer
  without slowing every other read. Plans without such a module send no
  extra commands. No contract change.

## 0.5.1

- `ObdStepMessage.priority` now also applies to one-shot steps: one that sets
  it is queued behind the priority one-shots already waiting but ahead of
  every other one, so a follow-up read that must happen within seconds no
  longer waits behind a long discovery backlog. No contract change.

## 0.5.0

- `ObdStepMessage.priority` (default `false`): a recurring step that sets it
  is served as soon as it is due, ahead of every non-priority step and of the
  overdue backlog, the one latest relative to its interval first. With
  hundreds of long-interval steps and a busy one-shot queue, a handful of core
  steps otherwise waited several intervals behind that backlog. One-shots keep
  their share, and plans without the flag schedule exactly as before. The
  Pigeon contract grew by this field.

## 0.4.0

- `ObdModuleMessage.exemptFromQuietBackoff` (default `false`): a module that
  sets it is never held back by the quiet-module backoff, so an ECU that is
  mostly silent but has real data in short windows keeps its planned cadence.
  Its NO DATA answers still count towards the idle-vehicle stop. The Pigeon
  contract grew by this field, hence the minor bump.
- `obdbridgeVersion` exposes the library version to the host app; it had
  stopped following `pubspec.yaml`, and a test now keeps the two equal.

## 0.3.2

- Scheduler: a recurring step can no longer be starved indefinitely by
  shorter-interval steps. Slots alternate between shortest-interval-first (as
  before, so short steps keep their cadence after a reconnect) and the entry
  that has missed a whole interval, longest-waiting first. A step now runs at
  most about one interval plus a bounded queue wait late, and short-interval
  steps keep at least every other recurring slot.

## 0.3.1

- `HardGuard` allows the read-only ReadDTCInformation reports `1901` and
  `1902` (each + a one-byte status mask) and `190A`. Every other `19`
  sub-function, ClearDiagnosticInformation (`14`) and OBD mode 04 are still
  rejected.

## 0.3.0

- Companion-device pairing: `pairAdapter` pairs the CX once through
  `CompanionDeviceManager` and remembers it across restarts; `connect` then
  accepts the remembered adapter's handle without a scan. `forgetAdapter`,
  `companionStatus` and `setPresenceObservation` complete the contract.
- An exported `CompanionDeviceService` reports the paired adapter appearing
  and disappearing to `ObdBridgePresence.listener` (Kotlin, works without a
  Flutter engine) and to the new `ObdPresenceEventsApi` (a separate Flutter
  API; `ObdEventsApi` is unchanged). On appearance it starts the recording
  stored with `setAutoRecording`, if nothing is recording and the start is
  not suppressed; "disappeared" never stops a recording.
- A presence start connects with bounded retries inside the foreground
  service, releases the link it opened when the recording ends, and pauses
  further automatic starts after an idle or user stop until the adapter left
  or `ObdBridgeConfigMessage.autoStartSuppressionMinutes` (default 30) passed.
- `pendingAutoSessions`/`acknowledgeAutoSession` let a host find recordings
  native started without Dart code running.
- `setAutoRecording` stores a start-recording template (fresh session id and
  buffer path per trip via `{sessionId}`) after the same policy check as
  `startRecording`, tied to the host's version code. The host config is now
  persisted on `configure`.
- Manifest: optional `companion_device_setup` feature, the three companion
  permissions and the exported `ObdCompanionService` now appear in every
  host's merged manifest (removal snippet in the README). The plugin is
  `ActivityAware`. Hosts should exclude `obdbridge_companion.xml` from
  backup (README).
- `ObdCapabilitiesMessage.autoConnectOnPresence` is `true` from API 31.
- `ObdCompanionStatusMessage.connectGranted` reports the connect-level permission;
  `permissionStatus` is unchanged and keeps describing scanning.
- `ObdRecordingNotificationMessage.connectingBody` shows a different text
  while a presence start connects. Connecting to a known address needs only
  `BLUETOOTH_CONNECT`.
- Source-compatible for Dart callers: no existing interface gained a
  member, and `ObdBridgeConfigMessage`/`ObdRecordingNotificationMessage`
  gained optional fields.

## 0.2.11

- The guard accepts a UDS ReadDataByIdentifier request with up to three
  distinct DIDs, the most one CAN single frame carries, and rejects it if
  any of them is the VIN (`F190`, `F802`) or the ECU serial number
  (`F18C`) or a DID repeats. Several DIDs per request let a caller probe
  for unanswered DIDs with a third of the reads.

## 0.2.10

- While recurring steps keep the bus busy, a recurring read is now
  followed by up to four queued one-shot steps instead of one, as long as
  each next queued step addresses the module the previous one left
  active; the queue is still read strictly in order, and a recurring step
  is delayed by at most four one-shot reads. Measured on a recording,
  88 % of consecutive reads switched module, and a switch costs one
  round trip per setup command: about 180 ms between two reads on
  different modules against about 48 ms on the same module, with the
  reads themselves taking 93-147 ms — the link was busy only 37 % of the
  time.
- A module switch now skips every setup command the adapter is known to
  hold already (`ATSP`, `ATSH`, `ATCRA`, `ATFCSH`, `ATFCSD`, `ATFCSM` with
  the identical value), so switching between two modules on the same
  protocol sends only what differs, typically the header and receive
  address instead of all six commands; on the same recording, a module
  switch added about 130 ms of setup round trips to every read gap.
  `ATCF`/`ATCM` are always sent and invalidate a known `ATCRA`; any other
  setup command, a failed setup command,
  a failed vehicle read, a resync and a poller start or stop forget
  everything, so the next switch sends the whole setup again. Every sent
  command still passes the policy and `HardGuard`.

## 0.2.9

- A recording now also ends once a connection gap has lasted
  `idleVehicleStopAfterMs` without a successful vehicle read — an adapter
  that powered down with the parked vehicle otherwise kept the recording
  (and its wake lock) reconnecting indefinitely when
  `maxReconnectAttemptsPerGap` is effectively unlimited. It ends as
  `stopped` with "vehicle unreachable, no reconnect within the idle
  limit"; an exhausted attempts budget still ends it as `interrupted`
  first. The gap is measured including time the device slept.

## 0.2.8

- One-shot reads no longer wait for idle time only. While recurring steps
  keep the bus busy, a queued one-shot step now runs after every recurring
  read, so a recurring step is delayed by at most one one-shot read. A
  plan with a large long-interval backlog previously held every queued
  step back until that backlog drained — observed as about seven minutes
  after every connect, long past any result deadline a caller waits with.
- Recurring steps that share one `intervalMs` now start spread evenly
  across that interval instead of all being due at once; a step whose
  interval no other step shares is still due immediately. A plan with
  many long-interval steps no longer opens every connection with one read
  of each of them back to back.

## 0.2.7

- Fix: under `ObdConsecutiveFailuresPolicyMessage.resyncAndContinue`, a
  connection whose link stayed nominally up but stopped actually answering
  could resync forever — reconstructed from a real recording stuck like
  this for over four hours, its one-shot queue backing up to no effect
  while nothing ever escalated. Bounded now: after a handful of resync
  cycles with no successful read in between, the recording gives up on
  resync alone and forces the same disconnect-and-reconnect path
  `endRecording` already uses. The queued reads still in flight at that
  point come back `cancelled`, each forced cycle counts against
  `ObdLimitsMessage.maxReconnectAttemptsPerGap`, and a recording under
  this policy can now end `interrupted` with "reconnect attempts
  exhausted", same as `endRecording` always could.

## 0.2.6

- Android toolchain alignment: AGP 9.5.0, Kotlin 2.4.21, Gradle 9.8.2 (no API
  changes).

## 0.2.5

- Fix: a module-setup failure (and a failed vehicle read it already made
  unsafe to send) is now paced like a real read, not fired at CPU speed. A
  connection that genuinely cannot write for a while — a BLE link stall, a
  resync it cannot complete — previously had `CxPoller` drain its *entire*
  one-shot queue as instant `writeFailed` results in one synchronous burst,
  observed in the field as thousands of reads failing within a fraction of
  a second and, in one reproduction, a `StackOverflowError`. Each such
  failure now updates the same global rate-limit floor a dispatched read
  does, so the poller waits out the plan's own read spacing before trying
  the next queued step instead of recursing through the whole backlog —
  the connection gets a real chance to recover before its backlog is
  spent. `ObdLimitsMessage.maxReadsPerSecond` set to `unlimitedMaxReadsPerSecond`
  (1000) or above still disables this pacing, same as it always disabled
  read spacing.
- `ObdModuleMessage.readDeadlineMs`: overrides `ObdLimitsMessage.vehicleReadDeadlineMs`
  for every step addressing that module, for an ECU that legitimately
  needs longer than the rest of the plan budgets for (one that keeps
  extending ISO 14229-2 P2* with NRC 0x78/responsePending past the plan's
  default). `null` (the default) keeps using the plan's own deadline.

## 0.2.4

- Fix: a short-interval recurring step could go unread for minutes. The
  poller ran whichever due step had become due first, so whenever many
  long-interval steps were due at once (every step at the start of a
  recording, and again every round once their total read time exceeded
  their interval) all of them ran before a short step that became due
  later. Among the due steps it now runs the one with the shortest
  interval, then the one whose deadline (due time plus interval) comes
  first: short-interval steps keep their cadence from the start, and
  longer-interval steps get the read budget left over. Longer-interval
  steps are therefore delayed indefinitely if shorter-interval steps alone
  saturate the budget (`maxReadsPerSecond` and the time each read takes);
  keep a plan's short-interval load well below it.

## 0.2.3

- Fix: a recording's poller could run several polls at once.
  `enqueueOneShot` arriving while a read was in flight started the
  still-due recurring step a second time, and every such enqueue added
  another parallel poll chain: recurring steps were read up to six times in
  a row, and one chain could switch the adapter's module between another
  chain's module setup and its read, so a reply could come from a different
  module than the step addresses. Exactly one poll is in flight again;
  queued one-shot work is picked up when it completes.

## 0.2.2

- `ObdLimitsMessage.quietModuleBackoffMs`: once three recurring reads in a
  row on one module (or all of its steps, if it has fewer) answer `NO DATA`,
  the module's steps are held back for this long, then a single read probes
  it again; any other answer resumes its normal schedule. Saves a full
  adapter timeout per planned step while an ECU sleeps (a parked or charging
  vehicle) and leaves that time to queued one-shot reads. Default `0` keeps
  the previous behavior.

## 0.2.1

- `ObdLimitsMessage.onConsecutiveFailures`: set to `resyncAndContinue` to let
  a recording keep polling once `maxConsecutiveTimeouts` is reached instead
  of always ending it. The command session's own resync (already triggered
  by the underlying failures) keeps running, the gap is still logged with a
  reason, and a genuine link drop during it still goes through the existing
  reconnect path. Default `endRecording` keeps the previous behavior.
- A one-shot step accepted by `enqueueOneShot` can no longer vanish without a
  result: a step still queued when the poller stops (user stop, recording
  end, or any other reason) is now reported as transport status `cancelled`
  with no raw data, instead of being dropped silently.

## 0.2.0

- `ObdBridge.enqueueOneShot(modules, steps)`: appends plan-shaped, read-once
  work to the recording currently running. Each step is read exactly once,
  using the given or already-planned module's setup, interleaved into the
  poller's idle time between due recurring steps so the recording's own
  steps keep their timing. Checked against the caller's policy and
  `HardGuard` first, exactly like a plan's own commands. Native keeps a
  bounded queue (4096 by default); a batch that would not fit is rejected
  whole, never partially queued or silently dropped. The queue is cleared
  when the recording ends; its depth is reported as
  `ObdRecordingStateMessage.oneShotQueueDepth`. Each result is written to
  the recording's buffer with an added `oneShot: true` field and also
  delivered through `ObdEventsApi.onOneShotResult`.

## 0.1.1

- Security fix: `HardGuard` no longer normalizes a command before checking it
  (whitespace stripping, upper-casing). A command is only accepted if it is
  already canonical (non-empty, only `0`-`9`, `A`-`Z` and `@`); anything else,
  including an embedded CR/LF that could smuggle a second command onto the
  wire past the single terminator a command session appends, is rejected
  outright. `CxCommandSession` also gained a defensive check rejecting any
  command that still contains `\r`/`\n` right before it would otherwise be
  written.

## 0.1.0

- BLE connection to ELM327/STN UART adapters (scan, bond, GATT, MTU, teardown).
- Serialized command session with framing, overflow handling, resync and a quiet
  period before the first command of a replacing session.
- Two-layer guard: library hard guard (read-only services, adapter allow-list,
  VIN and ECU serial always rejected) plus a caller-supplied `CommandPolicy`,
  enforced by the `ObdBridge` facade.
- Foreground recording service with reconnect/backoff, optional wake lock and a
  crash-safe JSONL buffer with configurable format identifier.
- ELM/ISO-TP response parser and a module-setup builder.

## 0.0.1

Initial skeleton.
