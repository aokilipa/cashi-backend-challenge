package com.example.fees.domain

import java.math.BigDecimal
import java.math.RoundingMode

/** 0.15% on fiat mobile top-ups, rounded half-up to the minor unit. No minimum or cap. */
object MobileTopUpFiatPolicy : FeePolicy {
    override val id = "mobile-top-up-fiat-v1"
    override val version = 1
    private val rate = BigDecimal("0.0015")
    private const val DESCRIPTION = "Standard fee rate of 0.15%"

    override fun supports(transaction: Transaction) =
        transaction.type == TransactionType.MOBILE_TOP_UP && transaction.assetType == AssetType.FIAT

    override fun calculate(transaction: Transaction): FeeCalculation {
        val feeMinor = BigDecimal.valueOf(transaction.amountMinor)
            .multiply(rate)
            .setScale(0, RoundingMode.HALF_UP)
            .longValueExact()
        return FeeCalculation(feeMinor, transaction.asset, id, version, rate, DESCRIPTION)
    }
}
