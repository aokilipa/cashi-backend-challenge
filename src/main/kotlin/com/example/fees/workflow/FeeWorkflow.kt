package com.example.fees.workflow

import com.example.fees.domain.ChargeReceipt
import com.example.fees.domain.FeeCalculation
import com.example.fees.domain.WorkflowStatus
import dev.restate.sdk.annotation.Handler
import dev.restate.sdk.annotation.Shared
import dev.restate.sdk.annotation.Workflow
import dev.restate.sdk.common.StateKey
import dev.restate.sdk.common.TerminalException
import dev.restate.sdk.kotlin.service
import dev.restate.sdk.kotlin.state
import dev.restate.sdk.kotlin.stateKey
import dev.restate.sdk.kotlin.virtualObject
import org.slf4j.LoggerFactory
import dev.restate.sdk.kotlin.workflowKey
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
        val state = state()
        var snapshot = FeeWorkflowState(request.fingerprint, request.transaction, WorkflowStatus.RECEIVED, updatedAt = restateNow())
        state.set(snapshotKey, snapshot)

        val fee = service<FeeCalculatorService>().calculate(request.transaction)
        snapshot = snapshot.copy(status = WorkflowStatus.CALCULATED, fee = fee, updatedAt = restateNow())
        state.set(snapshotKey, snapshot)

        if (fee.feeMinor == 0L) {
            return recordAndFinish(transactionId, request, fee, snapshot, charge = null, status = WorkflowStatus.NO_CHARGE)
        }

        snapshot = snapshot.copy(status = WorkflowStatus.CHARGING, updatedAt = restateNow())
        state.set(snapshotKey, snapshot)

        val outcome = virtualObject<FeeChargeObject>(transactionId).charge(ChargeRequest(request.fingerprint, request.transaction, fee))
        return when (outcome) {
            is ChargeOutcome.Conflict -> finish(snapshot, WorkflowStatus.FAILED, null, "TRANSACTION_CONFLICT")
            is ChargeOutcome.Declined -> finish(snapshot, WorkflowStatus.FAILED, outcome.receipt, "FEE_CHARGE_DECLINED")
            is ChargeOutcome.Charged -> {
                snapshot = snapshot.copy(status = WorkflowStatus.CHARGED, charge = outcome.receipt, updatedAt = restateNow())
                state.set(snapshotKey, snapshot)
                recordAndFinish(transactionId, request, fee, snapshot, charge = outcome.receipt, status = WorkflowStatus.RECORDED)
            }
        }
    }

    /** Read-only progress and result. Shared, so it can run while [run] is executing. */
    @Shared
    suspend fun getStatus(): FeeWorkflowState? = state().get(snapshotKey)

    /** Writes the write-once ledger entry, then finishes. A ledger conflict is a terminal failure, not a retry. */
    private suspend fun recordAndFinish(
        transactionId: String,
        request: FeeWorkflowRequest,
        fee: FeeCalculation,
        snapshot: FeeWorkflowState,
        charge: ChargeReceipt?,
        status: WorkflowStatus,
    ): FeeWorkflowState {
        val recordedAt = restateNow()
        return try {
            // The ledger may return an earlier identical record; publish its timestamp, not this attempt's.
            val stored = virtualObject<FeeLedgerObject>(transactionId).record(
                FeeRecord(request.transaction, request.fingerprint, fee, charge, status, recordedAt),
            )
            finish(snapshot, status, charge, null, stored.recordedAt)
        } catch (e: TerminalException) {
            finish(snapshot, WorkflowStatus.FAILED, charge, "TRANSACTION_CONFLICT")
        }
    }

    private suspend fun finish(
        snapshot: FeeWorkflowState,
        status: WorkflowStatus,
        charge: ChargeReceipt?,
        failureCode: String?,
        recordedAt: Instant? = null,
    ): FeeWorkflowState {
        val final = snapshot.copy(status = status, charge = charge, failureCode = failureCode, updatedAt = restateNow(), recordedAt = recordedAt)
        state().set(snapshotKey, final)
        // Logged once per terminal state. Note: Restate may re-run this step during replay after a restart.
        log.info(
            "fee.finished transaction_id={} status={} policy_id={} failure_code={}",
            final.transaction.transactionId, final.status, final.fee?.policyId, final.failureCode,
        )
        return final
    }
}
