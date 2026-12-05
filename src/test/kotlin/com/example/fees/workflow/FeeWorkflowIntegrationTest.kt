package com.example.fees.workflow

import com.example.fees.adapters.charge.FakeFeeProvider
import com.example.fees.api.SubmitResult
import com.example.fees.domain.WorkflowStatus
import com.example.fees.domain.FeePolicyRegistry
import com.example.fees.domain.MobileTopUpFiatPolicy
import dev.restate.sdk.testing.BindService
import dev.restate.sdk.testing.RestateTest
import dev.restate.sdk.testing.RestateURL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import com.example.fees.domain.FeeCalculation
import java.math.BigDecimal
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.http4k.client.JavaHttpClient
import org.http4k.core.Method
import org.http4k.core.Request
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** Real Restate server started by sdk-testing (needs Docker). Drives the production ingress adapter. */
@RestateTest
class FeeWorkflowIntegrationTest {

    private val provider = FakeFeeProvider()

    @BindService
    val calculator = FeeCalculatorService(FeePolicyRegistry(listOf(MobileTopUpFiatPolicy)))

    @BindService
    val charges = FeeChargeObject(provider)

    @BindService
    val ledger = FeeLedgerObject()

    @BindService
    val workflow = FeeWorkflow()

    @Test
    fun `a valid mobile top-up is charged once and recorded`(@RestateURL ingress: String) {
        val (tx, fp) = mobileTopUp("txn_001")

        val result = submissionAgainst(ingress).submit(tx, fp)

        assertIs<SubmitResult.Settled>(result)
        assertEquals(150L, result.view.fee?.feeMinor)
        assertEquals(1, provider.logicalChargeCount("fee:txn_001:mobile-top-up-fiat-v1"))
    }

    @Test
    fun `a duplicate request does not duplicate the charge`(@RestateURL ingress: String) {
        val (tx, fp) = mobileTopUp("txn_002")
        val submission = submissionAgainst(ingress)

        submission.submit(tx, fp)
        val second = submission.submit(tx, fp)

        assertIs<SubmitResult.Settled>(second)
        assertEquals(1, provider.logicalChargeCount("fee:txn_002:mobile-top-up-fiat-v1"))
    }

    @Test
    fun `a zero fee is recorded without calling the provider`(@RestateURL ingress: String) {
        val (tx, fp) = mobileTopUp("txn_003", amount = "3.33")

        val result = submissionAgainst(ingress).submit(tx, fp)

        assertIs<SubmitResult.Settled>(result)
        assertEquals(WorkflowStatus.NO_CHARGE, result.view.status)
        assertEquals(0, provider.logicalChargeCount("fee:txn_003:mobile-top-up-fiat-v1"))
    }

    @Test
    fun `reusing an ID with a different amount is a conflict and charges nothing more`(@RestateURL ingress: String) {
        val (tx, fp) = mobileTopUp("txn_005")
        val submission = submissionAgainst(ingress)
        submission.submit(tx, fp)
        val (other, otherFp) = mobileTopUp("txn_005", amount = "2000")

        assertEquals(SubmitResult.Conflict("txn_005"), submission.submit(other, otherFp))
        assertEquals(1, provider.logicalChargeCount("fee:txn_005:mobile-top-up-fiat-v1"))
    }

    @Test
    fun `concurrent conflicting submissions yield one settled result and at most one charge`(@RestateURL ingress: String) {
        val (first, firstFp) = mobileTopUp("txn_006")
        val (second, secondFp) = mobileTopUp("txn_006", amount = "2000")
        val submission = submissionAgainst(ingress)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val futures = listOf(first to firstFp, second to secondFp).map { (tx, fp) ->
                pool.submit<SubmitResult> { submission.submit(tx, fp) }
            }
            val outcomes = futures.map { it.get(60, TimeUnit.SECONDS) }

            assertEquals(1, outcomes.count { it is SubmitResult.Settled })
            assertEquals(1, outcomes.count { it is SubmitResult.Conflict })
            val settled = outcomes.filterIsInstance<SubmitResult.Settled>().single()
            assertTrue(settled.view.fingerprint == firstFp || settled.view.fingerprint == secondFp)
            assertEquals(1, provider.logicalChargeCount("fee:txn_006:mobile-top-up-fiat-v1"))
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `a stored charge is not reused when the same request carries a different calculation`(@RestateURL ingress: String) {
        val (tx, fp) = mobileTopUp("txn_020")
        submissionAgainst(ingress).submit(tx, fp)
        val changed = FeeCalculation(999, "USD", "mobile-top-up-fiat-v1", 1, BigDecimal("0.0015"), "Standard fee rate of 0.15%")

        val response = JavaHttpClient()(
            Request(Method.POST, "$ingress/FeeChargeObject/txn_020/charge")
                .header("Content-Type", "application/json")
                .body(Json.encodeToString(ChargeRequest(fp, tx, changed))),
        )

        assertEquals(ChargeOutcome.Conflict, Json.decodeFromString<ChargeOutcome>(response.bodyString()))
        assertEquals(1, provider.logicalChargeCount("fee:txn_020:mobile-top-up-fiat-v1"))
    }
}
