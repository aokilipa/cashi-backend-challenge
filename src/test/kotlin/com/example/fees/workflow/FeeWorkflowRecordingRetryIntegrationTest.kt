package com.example.fees.workflow

import com.example.fees.adapters.charge.FakeFeeProvider
import com.example.fees.api.SubmitResult
import com.example.fees.domain.FeePolicyRegistry
import com.example.fees.domain.MobileTopUpFiatPolicy
import com.example.fees.domain.WorkflowStatus
import dev.restate.sdk.testing.BindService
import dev.restate.sdk.testing.RestateTest
import dev.restate.sdk.testing.RestateURL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Recording fails after the charge succeeded. Restate retries the recording and the charge is not repeated. Needs Docker. */
@RestateTest
class FeeWorkflowRecordingRetryIntegrationTest {

    private val provider = FakeFeeProvider()
    private val faults = FailingLedgerFaults(failures = 2)

    @BindService
    val calculator = FeeCalculatorService(FeePolicyRegistry(listOf(MobileTopUpFiatPolicy)))

    @BindService
    val charges = FeeChargeObject(provider)

    @BindService
    val ledger = FeeLedgerObject(faults)

    @BindService
    val workflow = FeeWorkflow()

    @Test
    fun `recording is retried after a successful charge without charging again`(@RestateURL ingress: String) {
        val (tx, fp) = mobileTopUp("txn_013")

        val result = submissionAgainst(ingress).submit(tx, fp)

        assertIs<SubmitResult.Settled>(result)
        assertEquals(WorkflowStatus.RECORDED, result.view.status)
        assertTrue(faults.attempts >= 3, "expected at least three recording attempts, got ${faults.attempts}")
        assertEquals(1, provider.logicalChargeCount("fee:txn_013:mobile-top-up-fiat-v1"))
    }
}

/** Fails the first [failures] ledger writes, then lets them through. */
class FailingLedgerFaults(private var failures: Int) : LedgerFaults {
    var attempts = 0
        private set

    override fun beforeWrite(transactionId: String) {
        attempts++
        if (failures > 0) {
            failures--
            throw IllegalStateException("ledger temporarily unavailable")
        }
    }
}
