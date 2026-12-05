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

/** A provider decline is terminal: the submission returns promptly with the failure, with no retry loop. Needs Docker. */
@RestateTest
class FeeWorkflowDeclineIntegrationTest {

    private val provider = FakeFeeProvider(declineWith = "CARD_DECLINED")

    @BindService
    val calculator = FeeCalculatorService(FeePolicyRegistry(listOf(MobileTopUpFiatPolicy)))

    @BindService
    val charges = FeeChargeObject(provider)

    @BindService
    val ledger = FeeLedgerObject()

    @BindService
    val workflow = FeeWorkflow()

    @Test
    fun `a provider decline is terminal and writes no successful charge`(@RestateURL ingress: String) {
        val (tx, fp) = mobileTopUp("txn_010")

        val result = submissionAgainst(ingress).submit(tx, fp)

        assertIs<SubmitResult.Declined>(result)
        assertEquals("FEE_CHARGE_DECLINED", result.view.failureCode)
        assertEquals(WorkflowStatus.FAILED, result.view.status)
        assertEquals(0, provider.logicalChargeCount("fee:txn_010:mobile-top-up-fiat-v1"))
    }
}
