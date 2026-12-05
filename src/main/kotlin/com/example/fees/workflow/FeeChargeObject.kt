package com.example.fees.workflow

import com.example.fees.adapters.charge.ChargeCommand
import com.example.fees.adapters.charge.FeeProvider
import com.example.fees.adapters.charge.ProviderResult
import com.example.fees.domain.ChargeReceipt
import com.example.fees.domain.ChargeStatus
import com.example.fees.domain.Outcome
import com.example.fees.domain.getOrReturn
import dev.restate.sdk.annotation.Handler
import dev.restate.sdk.annotation.Shared
import dev.restate.sdk.annotation.VirtualObject
import dev.restate.sdk.common.StateKey
import dev.restate.sdk.kotlin.RetryPolicy
import dev.restate.sdk.kotlin.objectKey
import dev.restate.sdk.kotlin.runBlock
import dev.restate.sdk.kotlin.state
import dev.restate.sdk.kotlin.stateKey
import org.slf4j.LoggerFactory
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Keyed by transaction ID. Binds the ID to one request fingerprint and stores the single provider outcome,
 * so a retried or replayed request never produces a second logical charge.
 */
@VirtualObject
class FeeChargeObject(private val provider: FeeProvider) {

    private val recordKey: StateKey<ChargeRecord> = stateKey("record")

    @Handler
    suspend fun charge(request: ChargeRequest): ChargeOutcome {
        requireIdentity(objectKey(), request.transaction, request.fingerprint)
        val state = state()
        answerFromRecord(state.get(recordKey), request).getOrReturn { stored ->
            log.info("fee.charge.answered_from_record transaction_id={} outcome={}", request.transaction.transactionId, stored::class.simpleName)
            return stored
        }

        val key = "fee:${request.transaction.transactionId}:${request.fee.policyId}"
        state.set(recordKey, ChargeRecord(request.fingerprint, request.transaction, request.fee, outcome = null))
        val result = callProvider(request.transaction.transactionId, ChargeCommand(key, request.fee.feeMinor, request.fee.asset))
        val outcome = outcomeOf(result, key, restateNow())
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

    /**
     * A stored outcome answers only the exact same request; a different calculation is a conflict.
     * Ok means no answer is stored yet, so the provider must be called.
     */
    private fun answerFromRecord(known: ChargeRecord?, request: ChargeRequest): Outcome<Unit, ChargeOutcome> = when {
        known == null -> Outcome.Ok(Unit)
        known.fingerprint != request.fingerprint || known.fee != request.fee -> Outcome.Fail(ChargeOutcome.Conflict)
        else -> known.outcome?.let { Outcome.Fail(it) } ?: Outcome.Ok(Unit)
    }

    /** Provider I/O stays inside runBlock. An unknown outcome throws, so Restate retries with the same idempotency key. */
    private suspend fun callProvider(transactionId: String, command: ChargeCommand): ProviderResult = runBlock("charge-fee", chargeRetryPolicy) {
        when (val response = provider.charge(command)) {
            is ProviderResult.TransientFailure -> {
                log.warn("fee.charge.transient transaction_id={} idempotency_key={} reason={}", transactionId, command.idempotencyKey, response.reason)
                throw IllegalStateException("provider unavailable: ${response.reason}")
            }
            else -> response
        }
    }

    private fun outcomeOf(result: ProviderResult, key: String, now: Instant): ChargeOutcome = when (result) {
        is ProviderResult.Charged -> ChargeOutcome.Charged(ChargeReceipt(result.chargeId, key, ChargeStatus.CHARGED, processedAt = now))
        is ProviderResult.Declined -> ChargeOutcome.Declined(ChargeReceipt(null, key, ChargeStatus.DECLINED, declineCode = result.code, processedAt = now))
        is ProviderResult.TransientFailure -> error("transient outcomes are retried, never stored")
    }

    private companion object {
        val log = LoggerFactory.getLogger(FeeChargeObject::class.java)
        val chargeRetryPolicy = RetryPolicy(
            initialDelay = 200.milliseconds,
            exponentiationFactor = 2f,
            maxDelay = 30.seconds,
        )
    }
}
