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

/** Separate class so the flaky provider does not leak into the other scenarios. Needs Docker. */
@RestateTest
class FeeWorkflowRetryIntegrationTest {

    private val provider = FakeFeeProvider(transientFailures = 2)

    @BindService
    val calculator = FeeCalculatorService(FeePolicyRegistry(listOf(MobileTopUpFiatPolicy)))

    @BindService
    val charges = FeeChargeObject(provider)

    @BindService
    val ledger = FeeLedgerObject()

    @BindService
    val workflow = FeeWorkflow()

    @Test
    fun `a transient provider failure is retried until it succeeds`(@RestateURL ingress: String) {
        val (tx, fp) = mobileTopUp("txn_004")

        val result = submissionAgainst(ingress).submit(tx, fp)

        assertIs<SubmitResult.Settled>(result)
        assertEquals(1, provider.logicalChargeCount("fee:txn_004:mobile-top-up-fiat-v1"))
    }
}
