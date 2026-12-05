package com.example.fees.infra

import com.example.fees.api.FeeSubmission
import com.example.fees.api.FeeView
import com.example.fees.api.SubmitResult
import com.example.fees.api.WorkflowUnavailableException
import com.example.fees.domain.ChargeReceipt
import com.example.fees.domain.FeeCalculation
import com.example.fees.domain.Transaction
import com.example.fees.domain.WorkflowStatus
import com.example.fees.workflow.ChargeOutcome
import com.example.fees.workflow.ChargeRecord
import com.example.fees.workflow.FeeRecord
import com.example.fees.workflow.FeeWorkflowRequest
import com.example.fees.workflow.FeeWorkflowState
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.http4k.core.HttpHandler
import org.http4k.core.Method
import org.http4k.core.Request
import org.http4k.core.Response
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Submits fee workflows through the Restate HTTP ingress. Duplicates are decided from stored state:
 * the ledger, then the workflow snapshot. A matching request attaches to the existing run; it never starts a second one.
 */
class RestateFeeSubmission(
    private val ingress: HttpHandler,
    private val waitBudget: Duration = 10.seconds,
    private val pollInterval: Duration = 100.milliseconds,
) : FeeSubmission {

    override fun submit(transaction: Transaction, fingerprint: String): SubmitResult {
        val id = transaction.transactionId

        ledgerRecord(id)?.let { record ->
            return if (record.requestFingerprint == fingerprint) SubmitResult.Settled(viewOf(record.transaction, record.requestFingerprint, record.status, record.fee, record.charge, null, record.recordedAt, record.recordedAt))
            else SubmitResult.Conflict(id)
        }

        val charged = chargeRecord(id)
        if (charged != null && charged.fingerprint != fingerprint) return SubmitResult.Conflict(id)

        val existing = snapshot(id)
        if (existing != null && existing.fingerprint != fingerprint) return SubmitResult.Conflict(id)
        if (existing == null && charged?.outcome is ChargeOutcome.Declined) return SubmitResult.Declined(declinedView(charged))
        if (existing == null) {
            val accepted = post("/FeeWorkflow/$id/run/send", json.encodeToString(FeeWorkflowRequest(transaction, fingerprint)))
            if (!accepted.status.successful) throw WorkflowUnavailableException("Restate ingress returned ${accepted.status.code}")
        }

        val deadline = System.nanoTime() + waitBudget.inWholeNanoseconds
        while (true) {
            val current = snapshot(id)
            if (current != null) {
                if (current.fingerprint != fingerprint) return SubmitResult.Conflict(id)
                when (current.status) {
                    WorkflowStatus.RECORDED, WorkflowStatus.NO_CHARGE -> return SubmitResult.Settled(viewOf(current))
                    WorkflowStatus.FAILED ->
                        return if (current.failureCode == "TRANSACTION_CONFLICT") SubmitResult.Conflict(id) else SubmitResult.Declined(viewOf(current))
                    else -> Unit
                }
            }
            if (System.nanoTime() >= deadline) {
                return SubmitResult.Pending(current?.let { viewOf(it) } ?: viewOf(transaction, fingerprint, WorkflowStatus.RECEIVED, null, null, null, Instant.now(), null))
            }
            Thread.sleep(pollInterval.inWholeMilliseconds)
        }
    }

    override fun status(transactionId: String): FeeView? = snapshot(transactionId)?.let { viewOf(it) }
        ?: ledgerRecord(transactionId)?.let { viewOf(it.transaction, it.requestFingerprint, it.status, it.fee, it.charge, null, it.recordedAt, it.recordedAt) }
        ?: chargeRecord(transactionId)?.takeIf { it.outcome is ChargeOutcome.Declined }?.let { declinedView(it) }

    private fun declinedView(record: ChargeRecord): FeeView {
        val receipt = (record.outcome as ChargeOutcome.Declined).receipt
        return viewOf(record.transaction, record.fingerprint, WorkflowStatus.FAILED, record.fee, receipt, "FEE_CHARGE_DECLINED", receipt.processedAt, null)
    }

    private fun snapshot(id: String): FeeWorkflowState? = readOrNull(post("/FeeWorkflow/$id/getStatus"))

    private fun ledgerRecord(id: String): FeeRecord? = readOrNull(post("/FeeLedgerObject/$id/get"))

    private fun chargeRecord(id: String): ChargeRecord? = readOrNull(post("/FeeChargeObject/$id/get"))

    private inline fun <reified T> readOrNull(response: Response): T? {
        if (!response.status.successful) throw WorkflowUnavailableException("Restate ingress returned ${response.status.code}")
        val body = response.bodyString()
        return if (body.isBlank() || body == "null") null else json.decodeFromString(body)
    }

    private fun post(path: String, body: String? = null): Response = try {
        val request = Request(Method.POST, path)
        ingress(if (body == null) request else request.header("Content-Type", "application/json").body(body))
    } catch (e: Exception) {
        throw WorkflowUnavailableException("Restate ingress is unreachable", e)
    }

    private fun viewOf(state: FeeWorkflowState) = viewOf(state.transaction, state.fingerprint, state.status, state.fee, state.charge, state.failureCode, state.updatedAt, state.recordedAt)

    private fun viewOf(
        transaction: Transaction,
        fingerprint: String,
        status: WorkflowStatus,
        fee: FeeCalculation?,
        charge: ChargeReceipt?,
        failureCode: String?,
        updatedAt: Instant,
        recordedAt: Instant?,
    ) = FeeView(transaction, fingerprint, status, fee, charge, failureCode, updatedAt, recordedAt)

    private companion object {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}
