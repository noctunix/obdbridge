package de.noctunix.obdbridge

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CxRunOnceLedgerTest {

    @Test
    fun aStepWithoutACountedResultIsGivenUpOnAfterTheAttemptBudget() {
        val ledger = CxRunOnceLedger()

        assertTrue(ledger.recordUncountedAttempt("dtc"))
        assertTrue(ledger.recordUncountedAttempt("dtc"))
        assertFalse(ledger.isDone("dtc"))
        assertFalse("the third attempt spends the budget", ledger.recordUncountedAttempt("dtc"))
        assertTrue(ledger.isDone("dtc"))
    }

    @Test
    fun theAttemptBudgetIsPerStep() {
        val ledger = CxRunOnceLedger(maxUncountedAttempts = 2)

        ledger.recordUncountedAttempt("a")
        assertTrue(ledger.recordUncountedAttempt("b"))
        assertFalse(ledger.isDone("a"))
        assertFalse(ledger.isDone("b"))
    }

    @Test
    fun clearForgetsDoneStepsPositiveProbesAndSpentAttempts() {
        val ledger = CxRunOnceLedger(maxUncountedAttempts = 2)
        ledger.markDone("a")
        ledger.markPositiveProbe("a")
        ledger.recordUncountedAttempt("b")

        ledger.clear()

        assertFalse(ledger.isDone("a"))
        assertFalse(ledger.isPositiveProbe("a"))
        assertTrue("the budget starts over", ledger.recordUncountedAttempt("b"))
    }
}
