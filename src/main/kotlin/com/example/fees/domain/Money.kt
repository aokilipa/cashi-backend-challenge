package com.example.fees.domain

import java.math.BigDecimal
import java.util.Currency

object Money {
    /**
     * Converts a major-unit decimal amount to integer minor units. Rejects values with more fractional
     * digits than the asset supports (never truncates), non-positive values, and values that overflow a Long.
     */
    fun toMinorUnits(amount: BigDecimal, asset: String): Outcome<Long, FeeValidationException> {
        val digits = fractionDigits(asset).getOrReturn { return Outcome.Fail(it) }
        if (amount.signum() <= 0) return rejected("VALIDATION_FAILED", "Amount must be greater than zero")
        if (amount.stripTrailingZeros().scale() > digits) {
            return rejected("VALIDATION_FAILED", "Amount has more than $digits fractional digits for $asset")
        }
        return exactLong(amount.movePointRight(digits))
    }

    /** Converts integer minor units back to a major-unit decimal with the asset's scale, e.g. 150 cents -> 1.50. */
    fun toMajor(minor: Long, asset: String): BigDecimal = BigDecimal.valueOf(minor, fractionDigits(asset).getOrThrow())

    private fun fractionDigits(asset: String): Outcome<Int, FeeValidationException> = try {
        Outcome.Ok(Currency.getInstance(asset).defaultFractionDigits)
    } catch (_: IllegalArgumentException) {
        rejected("UNSUPPORTED_FEE_POLICY", "Unknown asset $asset")
    }

    private fun exactLong(value: BigDecimal): Outcome<Long, FeeValidationException> = try {
        Outcome.Ok(value.longValueExact())
    } catch (_: ArithmeticException) {
        rejected("VALIDATION_FAILED", "Amount is out of range")
    }

    private fun <T> rejected(code: String, message: String): Outcome<T, FeeValidationException> =
        Outcome.Fail(FeeValidationException(code, message))
}
