package com.example.fees.workflow

import com.example.fees.domain.ChargeReceipt
import com.example.fees.domain.FeeCalculation
import com.example.fees.domain.InstantSerializer
import com.example.fees.domain.Transaction
import com.example.fees.domain.WorkflowStatus
import kotlinx.serialization.Serializable
import java.time.Instant

/** Input to [FeeWorkflow.run]. The fingerprint is computed by the caller from the normalized transaction. */
@Serializable
data class FeeWorkflowRequest(
    val transaction: Transaction,
    val fingerprint: String,
)

/** Progress snapshot kept by the workflow. Its terminal form is the workflow's result. */
@Serializable
data class FeeWorkflowState(
    val fingerprint: String,
    val transaction: Transaction,
    val status: WorkflowStatus,
    val fee: FeeCalculation? = null,
    val charge: ChargeReceipt? = null,
    val failureCode: String? = null,
    @Serializable(with = InstantSerializer::class) val updatedAt: Instant,
    @Serializable(with = InstantSerializer::class) val recordedAt: Instant? = null,
)

/** The immutable, write-once ledger entry. Identity is fingerprint, fee and charge; timestamps do not count. */
@Serializable
data class FeeRecord(
    val transaction: Transaction,
    val requestFingerprint: String,
    val fee: FeeCalculation,
    val charge: ChargeReceipt?,
    val status: WorkflowStatus,
    @Serializable(with = InstantSerializer::class) val recordedAt: Instant,
)

/** What the charge object keeps per transaction ID. It outlives workflow retention and is cleared only explicitly. */
@Serializable
data class ChargeRecord(
    val fingerprint: String,
    val transaction: Transaction,
    val fee: FeeCalculation,
    val outcome: ChargeOutcome?,
)

@Serializable
data class ChargeRequest(
    val fingerprint: String,
    val transaction: Transaction,
    val fee: FeeCalculation,
)

/** Result of a charge attempt. [Conflict] means this ID was already charged for a different request. */
@Serializable
sealed interface ChargeOutcome {
    @Serializable
    data class Charged(val receipt: ChargeReceipt) : ChargeOutcome

    @Serializable
    data class Declined(val receipt: ChargeReceipt) : ChargeOutcome

    @Serializable
    data object Conflict : ChargeOutcome
}
