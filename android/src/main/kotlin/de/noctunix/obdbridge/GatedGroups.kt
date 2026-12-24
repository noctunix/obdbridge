package de.noctunix.obdbridge

/** Why [plan] cannot be run, `null` when it is fine: [followUpProblem] for its steps, and its
 * gated groups must have distinct ids, non-negative times and only adapter timing commands
 * (`ATAT`, `ATST`) as [ObdGatedGroupMessage.firstReadSetup]; every module's
 * [ObdModuleMessage.gatedGroupId] and [ObdModuleMessage.shutsGatedGroupIds] must name a group of
 * the plan, and a module cannot shut the group it belongs to. */
internal fun planProblem(plan: ObdPlanMessage): String? {
    followUpProblem(plan.steps)?.let { return it }
    val groups = plan.gatedGroups.orEmpty()
    val ids = groups.map { it.groupId }.toSet()
    if (ids.size != groups.size) return "gated group ids are not distinct"
    for (group in groups) {
        if (group.settleMs < 0 || group.recoverMs < 0 || group.maxOpenMs < 0) return "gated group ${group.groupId} has a negative time"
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

/** [CxPoller]'s view of one [ObdGatedGroupMessage]: where the vehicle-side gate stands as far as
 * the reads issued by that poller tell. */
internal class GatedGroupState(val config: ObdGatedGroupMessage) {
    val firstReadTiming: List<String> = config.firstReadSetup.orEmpty()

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

    /** Whether the modules that shut the group are held back right now. */
    var holdsShutters = false

    /** The first instant the group answers again, provided no module that shuts it is read
     * before. */
    val opensAtMs: Long
        get() = maxOf(recoveredAtMs, lastShuttingReadAtMs?.let { it + config.settleMs } ?: Long.MIN_VALUE)

    /** Ends the burst going on, if any, and starts the recovery time at [atMs]. */
    fun shut(atMs: Long) {
        burstStartedAtMs = null
        modulesRead.clear()
        recoveredAtMs = maxOf(recoveredAtMs, atMs + config.recoverMs)
    }
}
