package com.example.fees.api

import com.example.fees.domain.ChargeReceipt
import com.example.fees.domain.FeeCalculation
import com.example.fees.domain.Transaction
import com.example.fees.domain.WorkflowStatus
import java.time.Instant

/** The HTTP layer's only view of fee processing. Production wires this to Restate; tests use a fake. */
interface FeeSubmission {
    fun submit(transaction: Transaction, fingerprint: String): SubmitResult
    fun status(transactionId: String): FeeView?
}

sealed interface SubmitResult {
    /** Completed with a fee to show: RECORDED, or NO_CHARGE for a zero fee. */
    data class Settled(val view: FeeView) : SubmitResult
    /** The provider declined the fee; terminal. */
    data class Declined(val view: FeeView) : SubmitResult
    /** Still running after the API wait budget. */
    data class Pending(val view: FeeView) : SubmitResult
    /** The transaction ID was already used with a different payload. */
    data class Conflict(val transactionId: String) : SubmitResult
}

/** A read-only snapshot of one fee workflow, as seen by the HTTP layer. */
data class FeeView(
    val transaction: Transaction,
    val fingerprint: String,
    val status: WorkflowStatus,
    val fee: FeeCalculation?,
    val charge: ChargeReceipt?,
    val failureCode: String?,
    val updatedAt: Instant,
    /** When the fee was written to the ledger; null until recorded. */
    val recordedAt: Instant? = null,
)
