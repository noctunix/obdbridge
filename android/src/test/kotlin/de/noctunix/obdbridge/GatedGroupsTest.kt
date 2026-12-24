package de.noctunix.obdbridge

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GatedGroupsTest {

    private fun group(id: String = "chassis", firstReadSetup: List<String>? = null, recoverMs: Long = 46_000L) =
        ObdGatedGroupMessage(groupId = id, settleMs = 6_000L, recoverMs = recoverMs, maxOpenMs = 3_000L, firstReadSetup = firstReadSetup)

    private fun plan(groups: List<ObdGatedGroupMessage>?, vararg modules: ObdModuleMessage) =
        samplePlan().copy(modules = modules.toList(), gatedGroups = groups)

    private fun module(id: String, gatedGroupId: String? = null, shuts: List<String>? = null) =
        ObdModuleMessage(id, 6, listOf("ATSP6"), exemptFromQuietBackoff = false, gatedGroupId = gatedGroupId, shutsGatedGroupIds = shuts)

    @Test
    fun aPlanWithoutGatedGroupsIsFine() {
        assertNull(planProblem(samplePlan()))
    }

    @Test
    fun membersAndShuttersOfAKnownGroupAreFine() {
        val plan = plan(listOf(group(firstReadSetup = listOf("ATAT0", "at st 7D"))), module("m1", gatedGroupId = "chassis"), module("m2", shuts = listOf("chassis")))

        assertNull(planProblem(plan))
    }

    @Test
    fun aFollowUpProblemIsAPlanProblem() {
        val steps = samplePlan().steps + ObdStepMessage("orphan", "m1", "220103", "7EC", 0, false, followUpOf = "missing", runOnce = false)

        assertNotNull(planProblem(samplePlan().copy(steps = steps)))
    }

    @Test
    fun aModuleCannotNameAGroupThePlanDoesNotHave() {
        assertTrue(planProblem(plan(null, module("m1", gatedGroupId = "chassis")))!!.contains("unknown gated group chassis"))
        assertTrue(planProblem(plan(listOf(group()), module("m1", shuts = listOf("body"))))!!.contains("unknown gated group body"))
    }

    @Test
    fun aModuleCannotShutItsOwnGroup() {
        assertNotNull(planProblem(plan(listOf(group()), module("m1", gatedGroupId = "chassis", shuts = listOf("chassis")))))
    }

    @Test
    fun groupIdsMustBeDistinctAndTimesNotNegative() {
        assertNotNull(planProblem(plan(listOf(group(), group()), module("m1"))))
        assertNotNull(planProblem(plan(listOf(group(recoverMs = -1L)), module("m1"))))
    }

    @Test
    fun aGroupMustRecoverLaterThanItSettles() {
        assertTrue(planProblem(plan(listOf(group(recoverMs = 6_000L)), module("m1")))!!.contains("recovers no later"))
        assertNull(planProblem(plan(listOf(group(recoverMs = 6_001L)), module("m1"))))
    }

    @Test
    fun firstReadSetupTakesNothingButAdapterTiming() {
        assertTrue(planProblem(plan(listOf(group(firstReadSetup = listOf("ATST7D", "ATSH713"))), module("m1")))!!.contains("ATSH713"))
    }
}
