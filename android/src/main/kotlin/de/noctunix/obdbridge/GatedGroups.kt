package de.noctunix.obdbridge

/** Why [plan] cannot be run, `null` when it is fine: [followUpProblem] for its steps, and its
 * gated groups must have distinct ids, non-negative times, a recovery time longer than the
 * settle time (the modules that shut a group are read in between) and only adapter timing
 * commands (`ATAT`, `ATST`) as [ObdGatedGroupMessage.firstReadSetup]; every module's
 * [ObdModuleMessage.gatedGroupId] and [ObdModuleMessage.shutsGatedGroupIds] must name a group of
 * the plan, and a module cannot shut the group it belongs to. */
internal fun planProblem(plan: ObdPlanMessage): String? {
    followUpProblem(plan.steps)?.let { return it }
    val groups = plan.gatedGroups.orEmpty()
    val ids = groups.map { it.groupId }.toSet()
    if (ids.size != groups.size) return "gated group ids are not distinct"
    for (group in groups) {
        if (group.settleMs < 0 || group.recoverMs < 0 || group.maxOpenMs < 0) return "gated group ${group.groupId} has a negative time"
        if (group.recoverMs <= group.settleMs) return "gated group ${group.groupId} recovers no later than it settles"
        group.firstReadSetup.orEmpty().firstOrNull { !isAdapterTimingCommand(it) }?.let {
            return "gated group ${group.groupId} has a first read setup command that is not adapter timing: $it"
        }
    }
    for (module in plan.modules) {
        val own = module.gatedGroupId
        if (own != null && own !in ids) return "module ${module.moduleId} belongs to unknown gated group $own"
        for (shut in module.shutsGatedGroupIds.orEmpty()) {
            if (shut !in ids) return "module ${module.moduleId} shuts unknown gated group $shut"
            if (shut == own) return "module ${module.moduleId} shuts its own gated group $shut"
        }
    }
    return null
}

/** Whether [command] only changes how long the adapter waits for answers (`ATAT`, `ATST`),
 * compared without whitespace and case, which an ELM327 ignores. */
internal fun isAdapterTimingCommand(command: String): Boolean =
    command.filterNot { it.isWhitespace() }.uppercase().let { it.startsWith("ATAT") || it.startsWith("ATST") }

/** Where the gates of a plan's [ObdPlanMessage.gatedGroups] stand. A gate is a state of the
 * vehicle, not of a connection, so a recording hands the same instance to every [CxPoller] it
 * starts: a poller that takes over after a dropped link then knows that the group was shut
 * seconds ago instead of reading it into its recovery time. Not thread-safe: touched only from
 * the poller's own thread. */
class CxGatedGroups(groups: List<ObdGatedGroupMessage> = emptyList()) {
    internal val states: Map<String, GatedGroupState> = groups.associate { it.groupId to GatedGroupState(it) }

    /** Forgets what belonged to the poller that used these groups before: no burst is going on
     * and nothing is held. What is known about the vehicle stays. */
    internal fun onPollerStart() = states.values.forEach { it.endBurst() }
}

/** One [ObdGatedGroupMessage] as [CxPoller] sees it: where the vehicle-side gate stands as far
 * as the reads issued tell. */
internal class GatedGroupState(val config: ObdGatedGroupMessage) {
    val firstReadTiming: List<String> = config.firstReadSetup.orEmpty()

    /** How far ahead of its due time a step of the group may be read in a burst: the group
     * cannot be read again before that. */
    val lookAheadMs: Long = config.settleMs + config.recoverMs

    /** When the last read on a module that shuts the group was issued, `null` before the first. */
    var lastShuttingReadAtMs: Long? = null

    /** Until when the group is taken to be unreachable. */
    var recoveredAtMs = 0L

    /** Whether a read on the group was answered since the last read on a module that shuts it;
     * the next such read then shuts it for the whole recovery time. */
    var answeredSinceShut = false

    /** When the first read of the burst going on was issued, `null` between bursts. */
    var burstStartedAtMs: Long? = null

    /** When the last read on the group completed. */
    var lastReadEndedAtMs = 0L

    /** The group's modules read in the burst going on. */
    val modulesRead = mutableSetOf<String>()

    /** The `signalId`s of the recurring steps read in the burst going on. */
    val stepsRead = mutableSetOf<String>()

    /** Whether the modules that shut the group are held back right now. */
    var holdsShutters = false

    /** The first instant the group answers again, provided no module that shuts it is read
     * before. */
    val opensAtMs: Long
        get() = maxOf(recoveredAtMs, lastShuttingReadAtMs?.let { it + config.settleMs } ?: Long.MIN_VALUE)

    /** Ends the burst going on, if any. */
    fun endBurst() {
        burstStartedAtMs = null
        modulesRead.clear()
        stepsRead.clear()
        holdsShutters = false
    }

    /** Ends the burst going on, if any, and starts the recovery time at [atMs]. */
    fun shut(atMs: Long) {
        endBurst()
        recoveredAtMs = maxOf(recoveredAtMs, atMs + config.recoverMs)
    }
}
