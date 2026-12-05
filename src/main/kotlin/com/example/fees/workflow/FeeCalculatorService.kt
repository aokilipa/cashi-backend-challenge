package com.example.fees.workflow

import com.example.fees.domain.FeeCalculation
import com.example.fees.domain.FeePolicyRegistry
import com.example.fees.domain.Transaction
import dev.restate.sdk.annotation.Handler
import dev.restate.sdk.annotation.Service

/** Stateless calculation, called through Restate so the chosen policy result is journaled. */
@Service
class FeeCalculatorService(private val registry: FeePolicyRegistry) {

    @Handler
    suspend fun calculate(transaction: Transaction): FeeCalculation = registry.calculate(transaction)
}
