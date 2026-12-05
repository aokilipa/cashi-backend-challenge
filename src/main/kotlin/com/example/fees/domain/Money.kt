package com.example.fees.domain

import java.math.BigDecimal
import java.util.Currency

object Money {
    /**
     * Converts a major-unit decimal amount to integer minor units. Rejects values with more fractional
     * digits than the asset supports (never truncates), non-positive values, and values that overflow a Long.
     */
    fun toMinorUnits(amount: BigDecimal, asset: String): Long {
        val digits = fractionDigits(asset)
        if (amount.signum() <= 0) throw FeeValidationException("VALIDATION_FAILED", "Amount must be greater than zero")
        if (amount.stripTrailingZeros().scale() > digits) {
            throw FeeValidationException("VALIDATION_FAILED", "Amount has more than $digits fractional digits for $asset")
        }
        return try {
            amount.movePointRight(digits).longValueExact()
        } catch (e: ArithmeticException) {
            throw FeeValidationException("VALIDATION_FAILED", "Amount is out of range")
        }
    }

    /** Converts integer minor units back to a major-unit decimal with the asset's scale, e.g. 150 cents -> 1.50. */
    fun toMajor(minor: Long, asset: String): BigDecimal = BigDecimal.valueOf(minor, fractionDigits(asset))

    private fun fractionDigits(asset: String): Int = try {
        Currency.getInstance(asset).defaultFractionDigits
    } catch (e: IllegalArgumentException) {
        throw FeeValidationException("UNSUPPORTED_FEE_POLICY", "Unknown asset $asset")
    }
}
