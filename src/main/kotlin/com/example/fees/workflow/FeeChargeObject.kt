package com.example.fees.workflow

import com.example.fees.adapters.charge.ChargeCommand
import com.example.fees.adapters.charge.FeeProvider
import com.example.fees.adapters.charge.ProviderResult
import com.example.fees.domain.ChargeReceipt
import com.example.fees.domain.ChargeStatus
import dev.restate.sdk.annotation.Handler
import dev.restate.sdk.annotation.Shared
import dev.restate.sdk.annotation.VirtualObject
import dev.restate.sdk.kotlin.RetryPolicy
import dev.restate.sdk.kotlin.runBlock
import dev.restate.sdk.kotlin.state
import dev.restate.sdk.common.StateKey
import dev.restate.sdk.common.TerminalException
import dev.restate.sdk.kotlin.stateKey
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.slf4j.LoggerFactory

/**
 * Keyed by transaction ID. Binds the ID to one request fingerprint and stores the single provider outcome,
 * so a retried or replayed request never produces a second logical charge.
 */
@VirtualObject
class FeeChargeObject(private val provider: FeeProvider) {

    private val log = LoggerFactory.getLogger(FeeChargeObject::class.java)

    private val recordKey: StateKey<ChargeRecord> = stateKey("record")

    @Handler
    suspend fun charge(request: ChargeRequest): ChargeOutcome {
        val state = state()
        val known = state.get(recordKey)
        // A stored outcome answers only the exact same request; a different calculation is a conflict.
        if (known != null && (known.fingerprint != request.fingerprint || known.fee != request.fee)) return ChargeOutcome.Conflict
        known?.outcome?.let { return it }
        state.set(recordKey, ChargeRecord(request.fingerprint, request.transaction, request.fee, outcome = null))

        val key = "fee:${request.transaction.transactionId}:${request.fee.policyId}"
        val command = ChargeCommand(key, request.fee.feeMinor, request.fee.asset)
        val result: ProviderResult = runBlock("charge-fee", chargeRetryPolicy) {
            when (val response = provider.charge(command)) {
                // Unknown outcome: throwing makes Restate retry this step with the same idempotency key.
                is ProviderResult.TransientFailure -> throw IllegalStateException("provider unavailable: ${response.reason}")
                else -> response
            }
        }

        val now = restateNow()
        val outcome = when (result) {
            is ProviderResult.Charged -> ChargeOutcome.Charged(
                ChargeReceipt(result.chargeId, key, ChargeStatus.CHARGED, processedAt = now),
            )
            is ProviderResult.Declined -> ChargeOutcome.Declined(
                ChargeReceipt(null, key, ChargeStatus.DECLINED, declineCode = result.code, processedAt = now),
            )
            is ProviderResult.TransientFailure -> error("transient outcomes are retried, never stored")
        }
        state.set(recordKey, ChargeRecord(request.fingerprint, request.transaction, request.fee, outcome))
        log.info(
            "fee.charge transaction_id={} idempotency_key={} provider_result={}",
            request.transaction.transactionId, key, result::class.simpleName,
        )
        return outcome
    }

    /** Read-only view used by the REST adapter for duplicate checks and for GET after workflow retention. */
    @Shared
    suspend fun get(): ChargeRecord? = state().get(recordKey)

    private companion object {
        val chargeRetryPolicy = RetryPolicy(
            initialDelay = 200.milliseconds,
            exponentiationFactor = 2f,
            maxDelay = 30.seconds,
        )
    }
}
