/// The policy-enforced facade this package expects every consumer to use
/// instead of [NativeObdApi] directly.
library;

import 'guard.dart';
import 'obdbridge_api.g.dart';

/// Replaced by the new session id in the buffer path of a request stored with
/// [ObdBridge.setAutoRecording].
const String autoRecordingSessionIdPlaceholder = '{sessionId}';

/// Thrown by [ObdBridge] when a plan carries one or more commands
/// [GuardedCommandFilter] rejects — native is never called in that case.
class ObdBridgeCommandRejectedException implements Exception {
  ObdBridgeCommandRejectedException(this.rejectedCommands, this.reasons);

  /// The normalized text of every command in the plan that was rejected, in
  /// the order they were found. May contain duplicates if the same rejected
  /// command appears more than once in the plan (e.g. in both [modules]'
  /// setup and a resync sequence).
  final List<String> rejectedCommands;

  /// [HardGuard]/the caller's own [CommandPolicy] rejection reason for each
  /// entry in [rejectedCommands], same order, same length.
  final List<String> reasons;

  @override
  String toString() =>
      'ObdBridgeCommandRejectedException: rejected commands '
      '${rejectedCommands.join(', ')}';
}

/// Wraps [NativeObdApi] with [policy]'s [CommandPolicy], via
/// [GuardedCommandFilter], so that every command a plan carries — [
/// ObdPlanMessage.init], [ObdPlanMessage.resync], each
/// [ObdModuleMessage.setup] and every [ObdStepMessage.command] — is checked
/// before [startLive]/[startRecording] ever reach native. A plan with any
/// rejected command never calls native at all; [ObdBridgeCommandRejectedException]
/// lists every one that was rejected, both by [policy] and by [HardGuard]
/// (which native would reject again regardless, as its own, independent
/// gate — this facade's check is an additional, earlier one, not a
/// replacement for it).
///
/// This is the only supported entry point for a consumer of this package —
/// [NativeObdApi] itself is not exported from `obdbridge.dart` so that
/// calling it directly, and bypassing [policy], is not even possible without
/// reaching into this package's own `src/` directory.
class ObdBridge {
  ObdBridge(this.policy, {NativeObdApi? nativeApi})
    : _native = nativeApi ?? NativeObdApi(),
      _filter = GuardedCommandFilter(policy);

  final CommandPolicy policy;
  final NativeObdApi _native;
  final GuardedCommandFilter _filter;

  Future<bool> isObdSupported() => _native.isObdSupported();

  Future<void> configure(ObdBridgeConfigMessage config) =>
      _native.configure(config);

  Future<ObdCapabilitiesMessage> capabilities() => _native.capabilities();

  Future<ObdPermissionStatusMessage> permissionStatus() =>
      _native.permissionStatus();

  Future<ObdPermissionStatusMessage> requestPermissions() =>
      _native.requestPermissions();

  Future<List<ObdAdapterMessage>> scanAdapters(int durationMs) =>
      _native.scanAdapters(durationMs);

  Future<ObdLinkStateMessage> connect(String handle) => _native.connect(handle);

  Future<void> disconnect() => _native.disconnect();

  Future<ObdLinkStateMessage> linkState() => _native.linkState();

  /// Checks every command [plan] carries against [policy] (via
  /// [GuardedCommandFilter]) before calling [NativeObdApi.startLive]; throws
  /// [ObdBridgeCommandRejectedException] without calling native at all if
  /// any is rejected, and [ArgumentError] if a step's
  /// [ObdStepMessage.followUpOf] does not name a step of [plan] that is not
  /// itself a follow-up, a follow-up is also [ObdStepMessage.runOnce], or
  /// the plan's gated groups are inconsistent: ids not distinct, a negative
  /// time, a recovery time not longer than the settle time, an
  /// [ObdGatedGroupMessage.firstReadSetup] command other than
  /// `ATAT`/`ATST`, or a module naming a group the plan does not have or
  /// shutting the group it belongs to.
  Future<bool> startLive(ObdPlanMessage plan) {
    _checkPlan(plan);
    return _native.startLive(plan);
  }

  Future<void> stopLive() => _native.stopLive();

  Future<ObdLiveStateMessage> liveState(List<String> signalIds) =>
      _native.liveState(signalIds);

  /// Checks every command, follow-up link and gated group [request.plan]
  /// carries exactly like [startLive]; throws
  /// [ObdBridgeCommandRejectedException] or [ArgumentError] without calling
  /// native at all if any is rejected.
  Future<bool> startRecording(ObdStartRecordingRequest request) {
    _checkPlan(request.plan);
    return _native.startRecording(request);
  }

  /// Checks every command [modules]' setup and [steps] carry against
  /// [policy] exactly like [startLive]/[startRecording]; throws
  /// [ObdBridgeCommandRejectedException] without calling native at all if
  /// any is rejected. A step's [ObdStepMessage.followUpOf] must name another,
  /// non-follow-up step of [steps], and no step may be
  /// [ObdStepMessage.runOnce] (every step of a batch already runs once);
  /// otherwise this throws [ArgumentError]. Forwards to
  /// [NativeObdApi.enqueueOneShot] — see its doc comment for what native
  /// does with the batch.
  Future<ObdOneShotEnqueueResultMessage> enqueueOneShot(
    List<ObdModuleMessage> modules,
    List<ObdStepMessage> steps,
  ) {
    _checkCommands([
      ...modules.expand((module) => module.setup),
      ...steps.map((step) => step.command),
    ]);
    for (final step in steps) {
      if (step.runOnce) {
        throw ArgumentError.value(
          step.signalId,
          'runOnce',
          'a one-shot batch step already runs once',
        );
      }
    }
    _checkFollowUps(steps);
    return _native.enqueueOneShot(modules, steps);
  }

  Future<ObdCompanionStatusMessage> companionStatus() =>
      _native.companionStatus();

  /// Pairs the adapter once through the system's companion-device dialog; see
  /// [NativeObdApi.pairAdapter].
  Future<ObdCompanionStatusMessage> pairAdapter() => _native.pairAdapter();

  Future<ObdCompanionStatusMessage> forgetAdapter() => _native.forgetAdapter();

  Future<ObdCompanionStatusMessage> setPresenceObservation(bool enabled) =>
      _native.setPresenceObservation(enabled);

  /// Stores [request], which native starts without a Flutter engine whenever
  /// the paired adapter appears; `null` clears it. Checks every command
  /// [request.plan] carries against [policy] exactly like [startRecording]
  /// and throws [ObdBridgeCommandRejectedException] without calling native if
  /// any is rejected.
  ///
  /// Throws [ArgumentError] if a step's [ObdStepMessage.followUpOf] does not
  /// name a step of the plan that is not itself a follow-up, if a follow-up is
  /// also [ObdStepMessage.runOnce], if the plan's gated groups are
  /// inconsistent (see [startLive]), or if [request.bufferFilePath] does not
  /// contain `{sessionId}`: native mints a new session id per start, and a fixed path
  /// would make every trip append to the same buffer.
  Future<void> setAutoRecording(ObdStartRecordingRequest? request) {
    if (request != null) {
      _checkPlan(request.plan);
      if (!request.bufferFilePath.contains(autoRecordingSessionIdPlaceholder)) {
        throw ArgumentError.value(
          request.bufferFilePath,
          'request.bufferFilePath',
          'must contain $autoRecordingSessionIdPlaceholder',
        );
      }
    }
    return _native.setAutoRecording(request);
  }

  /// Recordings native started on its own that the host has not acknowledged
  /// yet, oldest first; see [NativeObdApi.pendingAutoSessions].
  Future<List<ObdAutoSessionMessage>> pendingAutoSessions() =>
      _native.pendingAutoSessions();

  Future<void> acknowledgeAutoSession(String sessionId) =>
      _native.acknowledgeAutoSession(sessionId);

  Future<void> stopRecording(String sessionId) =>
      _native.stopRecording(sessionId);

  Future<ObdRecordingStateMessage> recordingState() => _native.recordingState();

  Future<void> acknowledgeImported(String sessionId, int lastSequence) =>
      _native.acknowledgeImported(sessionId, lastSequence);

  void _checkPlan(ObdPlanMessage plan) {
    final gatedGroups = plan.gatedGroups ?? const <ObdGatedGroupMessage>[];
    _checkCommands([
      ...plan.init,
      ...plan.resync,
      ...plan.modules.expand((module) => module.setup),
      ...plan.steps.map((step) => step.command),
      ...gatedGroups.expand((group) => group.firstReadSetup ?? const []),
    ]);
    _checkFollowUps(plan.steps);
    _checkGatedGroups(gatedGroups, plan.modules);
  }

  /// Throws [ArgumentError] unless [groups] have distinct ids, no negative
  /// time, a recovery time longer than the settle time and only
  /// `ATAT`/`ATST` commands as
  /// [ObdGatedGroupMessage.firstReadSetup], and every module of [modules]
  /// names only groups of [groups] and does not shut the one it belongs to.
  void _checkGatedGroups(
    List<ObdGatedGroupMessage> groups,
    List<ObdModuleMessage> modules,
  ) {
    final ids = <String>{};
    for (final group in groups) {
      if (!ids.add(group.groupId)) {
        throw ArgumentError.value(
          group.groupId,
          'gatedGroups',
          'gated group ids are not distinct',
        );
      }
      if (group.settleMs < 0 || group.recoverMs < 0 || group.maxOpenMs < 0) {
        throw ArgumentError.value(
          group.groupId,
          'gatedGroups',
          'a gated group has a negative time',
        );
      }
      if (group.recoverMs <= group.settleMs) {
        throw ArgumentError.value(
          group.groupId,
          'gatedGroups',
          'a gated group must recover later than it settles',
        );
      }
      for (final command in group.firstReadSetup ?? const <String>[]) {
        if (!command.startsWith('ATAT') && !command.startsWith('ATST')) {
          throw ArgumentError.value(
            command,
            'firstReadSetup',
            'gated group ${group.groupId} takes only ATAT and ATST commands',
          );
        }
      }
    }
    for (final module in modules) {
      final own = module.gatedGroupId;
      if (own != null && !ids.contains(own)) {
        throw ArgumentError.value(
          own,
          'gatedGroupId',
          'module ${module.moduleId} belongs to an unknown gated group',
        );
      }
      for (final shut in module.shutsGatedGroupIds ?? const <String>[]) {
        if (!ids.contains(shut)) {
          throw ArgumentError.value(
            shut,
            'shutsGatedGroupIds',
            'module ${module.moduleId} shuts an unknown gated group',
          );
        }
        if (shut == own) {
          throw ArgumentError.value(
            shut,
            'shutsGatedGroupIds',
            'module ${module.moduleId} shuts its own gated group',
          );
        }
      }
    }
  }

  /// Throws [ArgumentError] unless every [ObdStepMessage.followUpOf] in
  /// [steps] names the `signalId` of a step in [steps] that is not itself a
  /// follow-up, which rules out unknown ids, self references and chains, and
  /// no follow-up is [ObdStepMessage.runOnce].
  void _checkFollowUps(List<ObdStepMessage> steps) {
    final ids = {for (final step in steps) step.signalId};
    final followUpIds = {
      for (final step in steps)
        if (step.followUpOf != null) step.signalId,
    };
    for (final step in steps) {
      final target = step.followUpOf;
      if (target == null) continue;
      if (step.runOnce) {
        throw ArgumentError.value(
          step.signalId,
          'runOnce',
          'a follow-up cannot also be run-once',
        );
      }
      if (!ids.contains(target)) {
        throw ArgumentError.value(
          target,
          'followUpOf',
          'step ${step.signalId} is a follow-up of unknown step',
        );
      }
      if (followUpIds.contains(target)) {
        throw ArgumentError.value(
          target,
          'followUpOf',
          'step ${step.signalId} is a follow-up of a follow-up',
        );
      }
    }
  }

  /// Runs every command in [commands] through [_filter]; throws
  /// [ObdBridgeCommandRejectedException] listing every rejected one if any
  /// is rejected, otherwise returns without side effects.
  void _checkCommands(Iterable<String> commands) {
    final rejectedCommands = <String>[];
    final reasons = <String>[];
    for (final command in commands) {
      final result = _filter.check(command);
      if (result is GuardRejected) {
        rejectedCommands.add(command);
        reasons.add(result.reason);
      }
    }
    if (rejectedCommands.isNotEmpty) {
      throw ObdBridgeCommandRejectedException(rejectedCommands, reasons);
    }
  }
}
