package com.example.fees.infra

import com.example.fees.api.FeeView
import com.example.fees.api.SubmitResult
import com.example.fees.api.WorkflowUnavailableException
import com.example.fees.domain.AssetType
import com.example.fees.domain.ChargeReceipt
import com.example.fees.domain.ChargeStatus
import com.example.fees.domain.FeeCalculation
import com.example.fees.domain.RawTransaction
import com.example.fees.domain.RequestFingerprint
import com.example.fees.domain.Transaction
import com.example.fees.domain.TransactionNormalizer
import com.example.fees.domain.getOrThrow
import com.example.fees.domain.WorkflowStatus
import com.example.fees.workflow.ChargeOutcome
import com.example.fees.workflow.ChargeRecord
import com.example.fees.workflow.FeeRecord
import com.example.fees.workflow.FeeWorkflowState
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.http4k.core.HttpHandler
import org.http4k.core.Method
import org.http4k.core.Request
import org.http4k.core.Response
import org.http4k.core.Status
import java.math.BigDecimal
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.test.assertFailsWith
import org.http4k.client.JavaHttpClient
import org.http4k.filter.ClientFilters
import org.http4k.core.Uri
import org.http4k.core.then
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class RestateFeeSubmissionTest {

    private val transaction = TransactionNormalizer.normalize(
        RawTransaction("txn_001", BigDecimal("1000"), "USD", "FIAT", "Mobile Top Up", "SETTLED - PENDING FEE", "2023-08-30 15:42:17.610059"),
    ).getOrThrow()
    private val fingerprint = RequestFingerprint.of(transaction)
    private val fee = FeeCalculation(150, "USD", "mobile-top-up-fiat-v1", 1, BigDecimal("0.0015"), "Standard fee rate of 0.15%")
    private val receipt = ChargeReceipt("chg_1", "fee:txn_001:mobile-top-up-fiat-v1", ChargeStatus.CHARGED, processedAt = Instant.parse("2026-12-04T10:00:00Z"))

    private fun snapshot(status: WorkflowStatus, fp: String = fingerprint) = FeeWorkflowState(
        fingerprint = fp,
        transaction = transaction,
        status = status,
        fee = fee,
        charge = receipt.takeIf { status == WorkflowStatus.RECORDED },
        updatedAt = Instant.parse("2026-12-04T10:00:00Z"),
    )

    @Test
    fun `a new transaction is started, waited for, and returned as settled`() {
        val ingress = FakeIngress(onSend = { snapshots["txn_001"] = snapshot(WorkflowStatus.RECORDED) })
        val submission = RestateFeeSubmission(ingress.handler, waitBudget = 1000.milliseconds)

        val result = submission.submit(transaction, fingerprint)

        assertIs<SubmitResult.Settled>(result)
        assertEquals(1, ingress.sends)
    }

    @Test
    fun `an existing workflow with a different request is a conflict, not a second run`() {
        val ingress = FakeIngress(initial = mapOf("txn_001" to snapshot(WorkflowStatus.RECORDED, fp = "other")))
        val submission = RestateFeeSubmission(ingress.handler, waitBudget = 1000.milliseconds)

        val result = submission.submit(transaction, fingerprint)

        assertEquals(SubmitResult.Conflict("txn_001"), result)
        assertEquals(0, ingress.sends)
    }

    @Test
    fun `a recorded ledger entry with the same request is returned without starting a workflow`() {
        val ingress = FakeIngress(ledger = mapOf("txn_001" to FeeRecord(transaction, fingerprint, fee, receipt, WorkflowStatus.RECORDED, Instant.parse("2026-12-04T10:00:00Z"))))
        val submission = RestateFeeSubmission(ingress.handler, waitBudget = 1000.milliseconds)

        assertIs<SubmitResult.Settled>(submission.submit(transaction, fingerprint))
        assertEquals(0, ingress.sends)
    }

    @Test
    fun `a charge bound to another request is a conflict even after the workflow has expired`() {
        val ingress = FakeIngress(charges = mapOf("txn_001" to ChargeRecord(fingerprint = "other", transaction = transaction, fee = fee, outcome = null)))
        val submission = RestateFeeSubmission(ingress.handler, waitBudget = 1000.milliseconds)

        assertEquals(SubmitResult.Conflict("txn_001"), submission.submit(transaction, fingerprint))
        assertEquals(0, ingress.sends)
    }

    @Test
    fun `a workflow that failed on a conflict is reported as a conflict, not a decline`() {
        val failed = snapshot(WorkflowStatus.FAILED).copy(failureCode = "TRANSACTION_CONFLICT")
        val ingress = FakeIngress(initial = mapOf("txn_001" to failed))
        val submission = RestateFeeSubmission(ingress.handler, waitBudget = 1000.milliseconds)

        assertEquals(SubmitResult.Conflict("txn_001"), submission.submit(transaction, fingerprint))
    }

    @Test
    fun `GET reports a decline from the charge object after the workflow has expired`() {
        val declined = ChargeRecord(
            fingerprint = fingerprint,
            transaction = transaction,
            fee = fee,
            outcome = ChargeOutcome.Declined(ChargeReceipt(null, "fee:txn_001:mobile-top-up-fiat-v1", ChargeStatus.DECLINED, declineCode = "CARD_DECLINED", processedAt = Instant.parse("2026-12-04T10:00:00Z"))),
        )
        val submission = RestateFeeSubmission(FakeIngress(charges = mapOf("txn_001" to declined)).handler, waitBudget = 1000.milliseconds)

        val view = submission.status("txn_001")

        assertEquals(WorkflowStatus.FAILED, view?.status)
        assertEquals("FEE_CHARGE_DECLINED", view?.failureCode)
    }

    @Test
    fun `a declined charge is returned as declined`() {
        val ingress = FakeIngress(onSend = { snapshots["txn_001"] = snapshot(WorkflowStatus.FAILED) })
        val submission = RestateFeeSubmission(ingress.handler, waitBudget = 1000.milliseconds)

        assertIs<SubmitResult.Declined>(submission.submit(transaction, fingerprint))
    }

    @Test
    fun `a workflow still running after the wait budget is pending`() {
        val ingress = FakeIngress(initial = mapOf("txn_001" to snapshot(WorkflowStatus.CHARGING)))
        val submission = RestateFeeSubmission(ingress.handler, waitBudget = 0.milliseconds)

        assertIs<SubmitResult.Pending>(submission.submit(transaction, fingerprint))
    }

    @Test
    fun `an unreachable ingress raises a workflow-unavailable error`() {
        val broken: HttpHandler = { Response(Status.SERVICE_UNAVAILABLE) }
        val submission = RestateFeeSubmission(broken, waitBudget = 1000.milliseconds)

        val error = kotlin.runCatching { submission.submit(transaction, fingerprint) }.exceptionOrNull()
        assertIs<WorkflowUnavailableException>(error)
    }

    /** A tiny stand-in for Restate's ingress: snapshots, a ledger, and a send counter. */
    private class FakeIngress(
        initial: Map<String, FeeWorkflowState> = emptyMap(),
        private val ledger: Map<String, FeeRecord> = emptyMap(),
        private val charges: Map<String, ChargeRecord> = emptyMap(),
        private val onSend: FakeIngress.() -> Unit = {},
    ) {
        val snapshots = initial.toMutableMap()
        var sends = 0

        val handler: HttpHandler = { request: Request ->
            val parts = request.uri.path.trim('/').split('/')
            when {
                parts.size == 4 && parts[0] == "FeeWorkflow" && parts[2] == "run" && parts[3] == "send" -> {
                    sends++
                    onSend()
                    Response(Status.OK).body("""{"invocationId":"inv_1","status":"Accepted"}""")
                }
                parts.size == 3 && parts[0] == "FeeWorkflow" && parts[2] == "getStatus" ->
                    Response(Status.OK).body(snapshots[parts[1]]?.let { json.encodeToString(it) } ?: "null")
                parts.size == 3 && parts[0] == "FeeChargeObject" && parts[2] == "get" ->
                    Response(Status.OK).body(charges[parts[1]]?.let { json.encodeToString(it) } ?: "null")
                parts.size == 3 && parts[0] == "FeeLedgerObject" && parts[2] == "get" ->
                    Response(Status.OK).body(ledger[parts[1]]?.let { json.encodeToString(it) } ?: "null")
                else -> Response(Status.NOT_FOUND)
            }
        }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true }
    }

    @Test
    fun `a settled workflow reports the persisted recording time`() {
        val recorded = Instant.parse("2026-12-04T10:00:00Z")
        val ingress = FakeIngress(initial = mapOf("txn_001" to snapshot(WorkflowStatus.RECORDED).copy(recordedAt = recorded)))
        val submission = RestateFeeSubmission(ingress.handler, waitBudget = 1000.milliseconds)

        val view = assertIs<SubmitResult.Settled>(submission.submit(transaction, fingerprint)).view

        assertEquals(recorded, view.recordedAt)
    }

    @Test
    fun `a network fault reaching the ingress is a workflow-unavailable error`() {
        val unreachable = ClientFilters.SetBaseUriFrom(Uri.of("http://127.0.0.1:1")).then(JavaHttpClient())
        val submission = RestateFeeSubmission(unreachable, waitBudget = 1000.milliseconds)

        assertFailsWith<WorkflowUnavailableException> { submission.submit(transaction, fingerprint) }
    }

    @Test
    fun `a bug on the ingress path is not reported as the workflow being unavailable`() {
        val broken: HttpHandler = { error("ingress bug") }
        val submission = RestateFeeSubmission(broken, waitBudget = 1000.milliseconds)

        assertFailsWith<IllegalStateException> { submission.submit(transaction, fingerprint) }
    }
}
