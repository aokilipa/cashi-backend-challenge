package com.example.fees.workflow

import com.example.fees.domain.ChargeReceipt
import com.example.fees.domain.FeeCalculation
import com.example.fees.domain.Outcome
import com.example.fees.domain.WorkflowStatus
import com.example.fees.domain.getOrReturn
import dev.restate.sdk.annotation.Handler
import dev.restate.sdk.annotation.Shared
import dev.restate.sdk.annotation.Workflow
import dev.restate.sdk.common.StateKey
import dev.restate.sdk.common.TerminalException
import dev.restate.sdk.kotlin.service
import dev.restate.sdk.kotlin.state
import dev.restate.sdk.kotlin.stateKey
import dev.restate.sdk.kotlin.virtualObject
import dev.restate.sdk.kotlin.workflowKey
import org.slf4j.LoggerFactory
import java.time.Instant

/**
 * Orchestrates one fee per transaction ID: calculate, charge a non-zero fee, record the result.
 * Each step persists a snapshot, so progress survives restarts and GET can report it.
 */
@Workflow
class FeeWorkflow {

    private val log = LoggerFactory.getLogger(FeeWorkflow::class.java)

    private val snapshotKey: StateKey<FeeWorkflowState> = stateKey("snapshot")

    @Handler
    suspend fun run(request: FeeWorkflowRequest): FeeWorkflowState {
        val transactionId = workflowKey()
        requireIdentity(transactionId, request.transaction, request.fingerprint)
        log.info("fee.run transaction_id={}", transactionId)
        val received = save(FeeWorkflowState(request.fingerprint, request.transaction, WorkflowStatus.RECEIVED, updatedAt = restateNow()))

        val fee = service<FeeCalculatorService>().calculate(request.transaction)
        val calculated = save(received.copy(status = WorkflowStatus.CALCULATED, fee = fee, updatedAt = restateNow()))
        if (fee.feeMinor == 0L) {
            return recordAndFinish(transactionId, request, fee, calculated, charge = null, status = WorkflowStatus.NO_CHARGE)
        }

        val charging = save(calculated.copy(status = WorkflowStatus.CHARGING, updatedAt = restateNow()))
        val outcome = virtualObject<FeeChargeObject>(transactionId).charge(ChargeRequest(request.fingerprint, request.transaction, fee))
        return settleCharge(transactionId, request, fee, charging, outcome)
    }

    /** Read-only progress and result. Shared, so it can run while [run] is executing. */
    @Shared
    suspend fun getStatus(): FeeWorkflowState? = state().get(snapshotKey)

    private suspend fun settleCharge(
        transactionId: String,
        request: FeeWorkflowRequest,
        fee: FeeCalculation,
        charging: FeeWorkflowState,
        outcome: ChargeOutcome,
    ): FeeWorkflowState = when (outcome) {
        is ChargeOutcome.Conflict -> finish(charging, WorkflowStatus.FAILED, null, "TRANSACTION_CONFLICT")
        is ChargeOutcome.Declined -> finish(charging, WorkflowStatus.FAILED, outcome.receipt, "FEE_CHARGE_DECLINED")
        is ChargeOutcome.Charged -> {
            val charged = save(charging.copy(status = WorkflowStatus.CHARGED, charge = outcome.receipt, updatedAt = restateNow()))
            recordAndFinish(transactionId, request, fee, charged, outcome.receipt, WorkflowStatus.RECORDED)
        }
    }

    /** Writes the ledger entry, then finishes. A ledger conflict is a terminal failure, not a retry. */
    private suspend fun recordAndFinish(
        transactionId: String,
        request: FeeWorkflowRequest,
        fee: FeeCalculation,
        snapshot: FeeWorkflowState,
        charge: ChargeReceipt?,
        status: WorkflowStatus,
    ): FeeWorkflowState {
        val recordedAt = restateNow()
        val record = FeeRecord(request.transaction, request.fingerprint, fee, charge, status, recordedAt)
        // The ledger may return an earlier identical record; publish its timestamp, not this attempt's.
        val stored = writeLedger(transactionId, record).getOrReturn { failureCode ->
            return finish(snapshot, WorkflowStatus.FAILED, charge, failureCode)
        }
        return finish(snapshot, status, charge, null, stored.recordedAt)
    }

    /** Ok with the stored record. Fail with the failure code when the ledger rejects a different record. */
    private suspend fun writeLedger(transactionId: String, record: FeeRecord): Outcome<FeeRecord, String> = try {
        Outcome.Ok(virtualObject<FeeLedgerObject>(transactionId).record(record))
    } catch (_: TerminalException) {
        Outcome.Fail("TRANSACTION_CONFLICT")
    }

    private suspend fun save(snapshot: FeeWorkflowState): FeeWorkflowState {
        state().set(snapshotKey, snapshot)
        return snapshot
    }

    private suspend fun finish(
        snapshot: FeeWorkflowState,
        status: WorkflowStatus,
        charge: ChargeReceipt?,
        failureCode: String?,
        recordedAt: Instant? = null,
    ): FeeWorkflowState {
        val final = save(snapshot.copy(status = status, charge = charge, failureCode = failureCode, updatedAt = restateNow(), recordedAt = recordedAt))
        // Logged once per terminal state. Note: Restate may re-run this step during replay after a restart.
        log.info(
            "fee.finished transaction_id={} status={} policy_id={} failure_code={}",
            final.transaction.transactionId, final.status, final.fee?.policyId, final.failureCode,
        )
        return final
    }
}
