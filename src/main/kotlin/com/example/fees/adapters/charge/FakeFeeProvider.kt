package com.example.fees.adapters.charge

/**
 * In-memory provider for the challenge. Stores the first outcome per idempotency key and returns it on replay,
 * as a real provider would. Failure injection covers transient faults, a lost response after commit, and declines.
 */
class FakeFeeProvider(
    private val transientFailures: Int = 0,
    private val commitThenLoseResponse: Boolean = false,
    private val declineWith: String? = null,
) : FeeProvider {

    private val outcomes = mutableMapOf<String, ProviderResult>()
    private val logicalCharges = mutableMapOf<String, Int>()
    private var remainingTransientFailures = transientFailures
    private var loseNextResponse = commitThenLoseResponse

    // The app shares one provider across all transaction-keyed objects, so every access is serialized.
    @Synchronized
    override fun charge(command: ChargeCommand): ProviderResult {
        outcomes[command.idempotencyKey]?.let { return it }

        if (remainingTransientFailures > 0) {
            remainingTransientFailures--
            return ProviderResult.TransientFailure("provider timeout")
        }

        val result = if (declineWith != null) {
            ProviderResult.Declined(declineWith)
        } else {
            val count = logicalCharges.getOrDefault(command.idempotencyKey, 0) + 1
            logicalCharges[command.idempotencyKey] = count
            ProviderResult.Charged("chg_${command.idempotencyKey.hashCode().toUInt()}_$count")
        }
        outcomes[command.idempotencyKey] = result

        if (loseNextResponse && result is ProviderResult.Charged) {
            loseNextResponse = false
            return ProviderResult.TransientFailure("response lost after commit")
        }
        return result
    }

    /** Number of real charges the provider made for [idempotencyKey]. Used by tests. */
    @Synchronized
    fun logicalChargeCount(idempotencyKey: String): Int = logicalCharges[idempotencyKey] ?: 0
}
