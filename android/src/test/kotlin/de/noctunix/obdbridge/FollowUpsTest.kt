package de.noctunix.obdbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowUpsTest {

    private fun step(signalId: String, command: String = "2218A0", followUpOf: String? = null, responseHeader: String = "775", runOnce: Boolean = false) =
        ObdStepMessage(signalId, "m1", command, responseHeader, 1000L, false, followUpOf, runOnce)

    @Test
    fun followUpsOfOrdinaryStepsAreValid() {
        val steps = listOf(step("probe"), step("a", followUpOf = "probe"), step("b", followUpOf = "probe"), step("other"))

        assertNull(followUpProblem(steps))
    }

    @Test
    fun aPlanWithoutFollowUpsIsValid() {
        assertNull(followUpProblem(listOf(step("probe"), step("other"))))
    }

    @Test
    fun aFollowUpOfAnUnknownStepIsRejected() {
        val problem = followUpProblem(listOf(step("probe"), step("a", followUpOf = "missing")))

        assertNotNull(problem)
        assertTrue(problem!!.contains("unknown"))
    }

    @Test
    fun aFollowUpOfItselfIsRejected() {
        assertNotNull(followUpProblem(listOf(step("probe"), step("a", followUpOf = "a"))))
    }

    @Test
    fun aChainOfFollowUpsIsRejected() {
        val problem = followUpProblem(listOf(step("probe"), step("a", followUpOf = "probe"), step("b", followUpOf = "a")))

        assertNotNull(problem)
        assertTrue(problem!!.contains("follow-up of follow-up"))
    }

    @Test
    fun aRunOnceStepIsValidAlsoAsAProbe() {
        val steps = listOf(step("dtc", command = "1902FF", runOnce = true), step("a", followUpOf = "dtc"))

        assertNull(followUpProblem(steps))
    }

    @Test
    fun aFollowUpThatIsAlsoRunOnceIsRejected() {
        val problem = followUpProblem(listOf(step("probe"), step("a", followUpOf = "probe", runOnce = true)))

        assertNotNull(problem)
        assertTrue(problem!!.contains("run-once"))
    }

    @Test
    fun aRunOnceStepInAOneShotBatchIsRejected() {
        val problem = oneShotBatchProblem(listOf(step("probe"), step("dtc", command = "1902FF", runOnce = true)))

        assertNotNull(problem)
        assertTrue(problem!!.contains("dtc"))
    }

    @Test
    fun aOneShotBatchWithoutRunOnceStepsIsCheckedForItsFollowUpsOnly() {
        assertNull(oneShotBatchProblem(listOf(step("probe"), step("a", followUpOf = "probe"))))
        assertNotNull(oneShotBatchProblem(listOf(step("probe"), step("a", followUpOf = "missing"))))
    }

    @Test
    fun aSingleFrameAnswerWithPayloadIsPositive() {
        assertTrue(isPositiveReply(step("p"), "775056218A00102"))
    }

    @Test
    fun spacesCaseAndOtherResponderLinesDoNotMatter() {
        assertTrue(isPositiveReply(step("p"), "7E8 03 7F 22 31\n77 5 05 62 18 a0 01 02"))
    }

    @Test
    fun anAnswerWithoutPayloadOrForAnotherIdentifierOrNothingIsNotPositive() {
        assertFalse(isPositiveReply(step("p"), "775036218A0"))
        assertFalse(isPositiveReply(step("p"), "775056218A10102"))
        assertFalse(isPositiveReply(step("p"), "NO DATA"))
        assertFalse(isPositiveReply(step("p"), ""))
        assertFalse(isPositiveReply(step("p"), null))
    }

    @Test
    fun aNegativeResponseIsNotPositive() {
        assertFalse(isPositiveReply(step("p"), "775037F2231"))
    }

    @Test
    fun anInterimPendingAnswerIsSkippedButNotPositiveByItself() {
        assertFalse(isPositiveReply(step("p"), "775037F2278"))
        assertTrue(isPositiveReply(step("p"), "775037F2278\n775056218A00102"))
    }

    @Test
    fun aCompleteMultiFrameAnswerIsPositive() {
        val reply = "77510086218A0010203\n775210405"

        assertTrue(isPositiveReply(step("p"), reply))
    }

    @Test
    fun aMultiFrameAnswerMissingAFrameOrWithTheWrongSequenceIsNotPositive() {
        assertFalse(isPositiveReply(step("p"), "77510086218A0010203"))
        assertFalse(isPositiveReply(step("p"), "77510086218A0010203\n775220405"))
    }

    @Test
    fun anAnswerWithoutLinesFromTheStepsResponderIsNotPositive() {
        assertFalse(isPositiveReply(step("p"), "6218A00102"))
        assertFalse(isPositiveReply(step("p"), "7E8056218A00102"))
    }

    @Test
    fun modeOneAndOtherIdentifierLengthsFollowTheServiceOfTheRequest() {
        assertTrue(isPositiveReply(step("p", command = "010C", responseHeader = "7E8"), "7E804410C1AF8"))
        assertFalse(isPositiveReply(step("p", command = "010C", responseHeader = "7E8"), "7E802410C"))
    }

    @Test
    fun aCommandThatIsNotAReadHasNoPositiveReply() {
        assertFalse(isPositiveReply(step("p", command = "ATZ"), "OK"))
        assertFalse(isPositiveReply(step("p", command = "22"), "775056218A00102"))
    }
}
