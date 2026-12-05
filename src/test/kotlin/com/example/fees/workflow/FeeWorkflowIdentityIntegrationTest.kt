package com.example.fees.workflow

import com.example.fees.adapters.charge.FakeFeeProvider
import com.example.fees.domain.FeeCalculation
import com.example.fees.domain.FeePolicyRegistry
import com.example.fees.domain.MobileTopUpFiatPolicy
import com.example.fees.domain.WorkflowStatus
import dev.restate.sdk.testing.BindService
import dev.restate.sdk.testing.RestateTest
import dev.restate.sdk.testing.RestateURL
import kotlinx.serialization.json.Json
import org.http4k.client.JavaHttpClient
import org.http4k.core.Method
import org.http4k.core.Request
import org.http4k.core.Response
import java.math.BigDecimal
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

/** Direct ingress calls bypass the REST adapter, so every durable handler checks identity itself. */
@RestateTest
class FeeWorkflowIdentityIntegrationTest {

    private val provider = FakeFeeProvider()

    @BindService
    val calculator = FeeCalculatorService(FeePolicyRegistry(listOf(MobileTopUpFiatPolicy)))

    @BindService
    val charges = FeeChargeObject(provider)

    @BindService
    val ledger = FeeLedgerObject()

    @BindService
    val workflow = FeeWorkflow()

    private val fee = FeeCalculation(150, "USD", "mobile-top-up-fiat-v1", 1, BigDecimal("0.0015"), "Standard fee rate of 0.15%")

    @Test
    fun `a workflow whose key differs from the transaction is refused before anything is stored`(@RestateURL ingress: String) {
        val (tx, fp) = mobileTopUp("txn_100")

        val response = call(ingress, "/FeeWorkflow/txn_other/run", Json.encodeToString(FeeWorkflowRequest(tx, fp)))

        assertRefused(response)
        assertEquals("null", call(ingress, "/FeeWorkflow/txn_other/getStatus").bodyString().ifBlank { "null" })
        assertEquals(0, provider.logicalChargeCount("fee:txn_100:mobile-top-up-fiat-v1"))
    }

    @Test
    fun `a workflow with a fingerprint that does not match the transaction is refused`(@RestateURL ingress: String) {
        val (tx, _) = mobileTopUp("txn_101")

        val response = call(ingress, "/FeeWorkflow/txn_101/run", Json.encodeToString(FeeWorkflowRequest(tx, "forged")))

        assertRefused(response)
        assertEquals(0, provider.logicalChargeCount("fee:txn_101:mobile-top-up-fiat-v1"))
    }

    @Test
    fun `a charge sent to another transaction's object never reaches the provider`(@RestateURL ingress: String) {
        val (tx, fp) = mobileTopUp("txn_102")

        val response = call(ingress, "/FeeChargeObject/txn_other/charge", Json.encodeToString(ChargeRequest(fp, tx, fee)))

        assertRefused(response)
        assertEquals(0, provider.logicalChargeCount("fee:txn_102:mobile-top-up-fiat-v1"))
    }

    @Test
    fun `a ledger record sent to another transaction's object is refused`(@RestateURL ingress: String) {
        val (tx, fp) = mobileTopUp("txn_103")
        val record = FeeRecord(tx, fp, fee, null, WorkflowStatus.NO_CHARGE, Instant.parse("2026-12-05T10:00:00Z"))

        val response = call(ingress, "/FeeLedgerObject/txn_other/record", Json.encodeToString(record))

        assertRefused(response)
    }

    private fun assertRefused(response: Response) = assertEquals(400, response.status.code, response.bodyString())

    private fun call(ingress: String, path: String, body: String? = null): Response {
        val request = Request(Method.POST, "$ingress$path")
        return JavaHttpClient()(if (body == null) request else request.header("Content-Type", "application/json").body(body))
    }
}
