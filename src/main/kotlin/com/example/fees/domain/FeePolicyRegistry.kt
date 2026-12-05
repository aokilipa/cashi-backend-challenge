package com.example.fees.domain

/** Selects exactly one policy for a transaction. Zero or several matches are terminal configuration errors. */
class FeePolicyRegistry(private val policies: List<FeePolicy>) {

    fun calculate(transaction: Transaction): FeeCalculation {
        val matching = policies.filter { it.supports(transaction) }
        val policy = matching.singleOrNull()
            ?: throw FeeValidationException("UNSUPPORTED_FEE_POLICY", "No single fee policy supports ${transaction.type.wireValue} ${transaction.assetType}")
        return policy.calculate(transaction)
    }
}
