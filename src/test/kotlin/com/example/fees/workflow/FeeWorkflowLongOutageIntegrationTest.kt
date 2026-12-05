package com.example.fees.workflow

import com.example.fees.adapters.charge.FakeFeeProvider
import com.example.fees.api.SubmitResult
import com.example.fees.domain.FeePolicyRegistry
import com.example.fees.domain.MobileTopUpFiatPolicy
import dev.restate.sdk.testing.BindService
import dev.restate.sdk.testing.RestateTest
import dev.restate.sdk.testing.RestateURL
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** More than five consecutive unknown outcomes: the charge is still retried until the outcome is known. Needs Docker. */
@RestateTest
class FeeWorkflowLongOutageIntegrationTest {

    private val provider = FakeFeeProvider(transientFailures = 6)

    @BindService
    val calculator = FeeCalculatorService(FeePolicyRegistry(listOf(MobileTopUpFiatPolicy)))

    @BindService
    val charges = FeeChargeObject(provider)

    @BindService
    val ledger = FeeLedgerObject()

    @BindService
    val workflow = FeeWorkflow()

    @Test
    fun `a long provider outage does not abandon the charge`(@RestateURL ingress: String) {
        val (tx, fp) = mobileTopUp("txn_011")

        val result = submissionAgainst(ingress).submit(tx, fp)

        assertIs<SubmitResult.Settled>(result)
        assertEquals(1, provider.logicalChargeCount("fee:txn_011:mobile-top-up-fiat-v1"))
    }
}
