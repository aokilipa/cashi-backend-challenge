package com.example.fees.infra

import com.example.fees.api.FeeSubmission
import com.example.fees.api.FeeView
import com.example.fees.api.SubmitResult
import com.example.fees.api.WorkflowUnavailableException
import com.example.fees.domain.ChargeReceipt
import com.example.fees.domain.FeeCalculation
import com.example.fees.domain.Outcome
import com.example.fees.domain.Transaction
import com.example.fees.domain.WorkflowStatus
import com.example.fees.domain.getOrReturn
import com.example.fees.workflow.ChargeOutcome
import com.example.fees.workflow.ChargeRecord
import com.example.fees.workflow.FeeRecord
import com.example.fees.workflow.FeeWorkflowRequest
import com.example.fees.workflow.FeeWorkflowState
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import org.http4k.core.HttpHandler
import org.http4k.core.Method
import org.http4k.core.Request
import org.http4k.core.Response
import java.io.IOException
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Ok: keep going. Fail: the submission's final result. */
private typealias Step<T> = Outcome<T, SubmitResult>

/**
 * Submits fee workflows through the Restate HTTP ingress. Duplicates are decided from stored state:
 * the ledger, then the charge, then the workflow snapshot. A matching request attaches to the existing run; it never starts a second one.
 */
class RestateFeeSubmission(
    private val ingress: HttpHandler,
    private val waitBudget: Duration = 10.seconds,
    private val pollInterval: Duration = 100.milliseconds,
) : FeeSubmission {

    override fun submit(transaction: Transaction, fingerprint: String): SubmitResult {
        val result = decide(transaction, fingerprint)
        log.info("fee.submit transaction_id={} result={}", transaction.transactionId, result::class.simpleName)
        return result
    }

    private fun decide(transaction: Transaction, fingerprint: String): SubmitResult {
        val id = transaction.transactionId
        checkLedger(id, fingerprint).getOrReturn { return it }
        val charged = chargeRecord(id)
        checkCharge(id, charged, fingerprint).getOrReturn { return it }
        val existing = snapshot(id)
        checkRun(id, existing, charged, fingerprint).getOrReturn { return it }
        if (existing == null) startRun(transaction, fingerprint)
        return awaitResult(transaction, fingerprint)
    }

    override fun status(transactionId: String): FeeView? = snapshot(transactionId)?.let { viewOf(it) }
        ?: ledgerRecord(transactionId)?.let { viewOf(it.transaction, it.requestFingerprint, it.status, it.fee, it.charge, null, it.recordedAt, it.recordedAt) }
        ?: chargeRecord(transactionId)?.takeIf { it.outcome is ChargeOutcome.Declined }?.let { declinedView(it) }

    private fun checkLedger(id: String, fingerprint: String): Step<Unit> {
        val record = ledgerRecord(id) ?: return Outcome.Ok(Unit)
        val result = if (record.requestFingerprint == fingerprint) {
            SubmitResult.Settled(viewOf(record.transaction, record.requestFingerprint, record.status, record.fee, record.charge, null, record.recordedAt, record.recordedAt))
        } else {
            SubmitResult.Conflict(id)
        }
        return Outcome.Fail(result)
    }

    private fun checkCharge(id: String, charged: ChargeRecord?, fingerprint: String): Step<Unit> =
        if (charged != null && charged.fingerprint != fingerprint) Outcome.Fail(SubmitResult.Conflict(id))
        else Outcome.Ok(Unit)

    private fun checkRun(id: String, existing: FeeWorkflowState?, charged: ChargeRecord?, fingerprint: String): Step<Unit> = when {
        existing != null && existing.fingerprint != fingerprint -> Outcome.Fail(SubmitResult.Conflict(id))
        existing == null && charged != null && charged.outcome is ChargeOutcome.Declined -> Outcome.Fail(SubmitResult.Declined(declinedView(charged)))
        else -> Outcome.Ok(Unit)
    }

    private fun startRun(transaction: Transaction, fingerprint: String) {
        val accepted = post("/FeeWorkflow/${transaction.transactionId}/run/send", json.encodeToString(FeeWorkflowRequest(transaction, fingerprint)))
        if (!accepted.status.successful) throw WorkflowUnavailableException("Restate ingress returned ${accepted.status.code}")
    }

    /** Polls the snapshot until the run settles or the wait budget ends. */
    private fun awaitResult(transaction: Transaction, fingerprint: String): SubmitResult {
        val id = transaction.transactionId
        val deadline = System.nanoTime() + waitBudget.inWholeNanoseconds
        while (true) {
            val current = snapshot(id)
            settle(id, current, fingerprint).getOrReturn { return it }
            if (System.nanoTime() >= deadline) {
                return SubmitResult.Pending(current?.let { viewOf(it) } ?: viewOf(transaction, fingerprint, WorkflowStatus.RECEIVED, null, null, null, Instant.now(), null))
            }
            Thread.sleep(pollInterval.inWholeMilliseconds)
        }
    }

    /** Maps a snapshot to the final result, or Ok while the run is still in progress. */
    private fun settle(id: String, state: FeeWorkflowState?, fingerprint: String): Step<Unit> = when {
        state == null -> Outcome.Ok(Unit)
        state.fingerprint != fingerprint -> Outcome.Fail(SubmitResult.Conflict(id))
        state.status == WorkflowStatus.RECORDED || state.status == WorkflowStatus.NO_CHARGE -> Outcome.Fail(SubmitResult.Settled(viewOf(state)))
        state.status == WorkflowStatus.FAILED -> Outcome.Fail(
            if (state.failureCode == "TRANSACTION_CONFLICT") SubmitResult.Conflict(id) else SubmitResult.Declined(viewOf(state)),
        )
        else -> Outcome.Ok(Unit)
    }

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

    /** Only network faults count as "unavailable". Anything else is a bug and should surface as a 500. */
    private fun post(path: String, body: String? = null): Response {
        val request = Request(Method.POST, path)
        val response = try {
            ingress(if (body == null) request else request.header("Content-Type", "application/json").body(body))
        } catch (e: IOException) {
            log.warn("ingress.unreachable path={}", path)
            throw WorkflowUnavailableException("Restate ingress is unreachable", e)
        }
        if (!response.status.successful) log.warn("ingress.error path={} status={}", path, response.status.code)
        return response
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
        val log = LoggerFactory.getLogger(RestateFeeSubmission::class.java)
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}
