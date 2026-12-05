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

/**
 * The provider commits the charge, then the response is lost. The retry carries the same idempotency key,
 * so the provider returns the stored outcome and there is still one logical charge. Needs Docker.
 */
@RestateTest
class FeeWorkflowLostResponseIntegrationTest {

    private val provider = FakeFeeProvider(commitThenLoseResponse = true)

    @BindService
    val calculator = FeeCalculatorService(FeePolicyRegistry(listOf(MobileTopUpFiatPolicy)))

    @BindService
    val charges = FeeChargeObject(provider)

    @BindService
    val ledger = FeeLedgerObject()

    @BindService
    val workflow = FeeWorkflow()

    @Test
    fun `a lost response after provider commit does not produce a second charge`(@RestateURL ingress: String) {
        val (tx, fp) = mobileTopUp("txn_012")

        val result = submissionAgainst(ingress).submit(tx, fp)

        assertIs<SubmitResult.Settled>(result)
        assertEquals(1, provider.logicalChargeCount("fee:txn_012:mobile-top-up-fiat-v1"))
    }
}
