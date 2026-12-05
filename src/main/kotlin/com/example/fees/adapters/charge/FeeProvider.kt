package com.example.fees.adapters.charge

import kotlinx.serialization.Serializable

/** Port to the external payment provider. Implementations must honour [ChargeCommand.idempotencyKey]. */
interface FeeProvider {
    fun charge(command: ChargeCommand): ProviderResult
}

@Serializable
data class ChargeCommand(val idempotencyKey: String, val amountMinor: Long, val asset: String)

@Serializable
sealed interface ProviderResult {
    @Serializable
    data class Charged(val chargeId: String) : ProviderResult
    /** An explicit, terminal refusal. [code] is safe to show; raw provider messages are not. */
    @Serializable
    data class Declined(val code: String) : ProviderResult
    /** The outcome is unknown (timeout, network fault, 5xx). Retry with the same key. */
    @Serializable
    data class TransientFailure(val reason: String) : ProviderResult
}
