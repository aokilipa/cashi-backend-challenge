package com.example.fees.domain

import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MoneyTest {

    @Test
    fun `a whole USD amount converts to cents`() {
        assertEquals(100_000L, Money.toMinorUnits(BigDecimal("1000"), "USD"))
    }

    @Test
    fun `trailing zeros within the asset precision are accepted`() {
        assertEquals(100_000L, Money.toMinorUnits(BigDecimal("1000.00"), "USD"))
    }

    @Test
    fun `more fractional digits than the asset supports are rejected, not truncated`() {
        val error = assertFailsWith<FeeValidationException> {
            Money.toMinorUnits(BigDecimal("1000.001"), "USD")
        }
        assertEquals("VALIDATION_FAILED", error.code)
    }

    @Test
    fun `zero and negative amounts are rejected`() {
        assertFailsWith<FeeValidationException> { Money.toMinorUnits(BigDecimal("0"), "USD") }
        assertFailsWith<FeeValidationException> { Money.toMinorUnits(BigDecimal("-1"), "USD") }
    }

    @Test
    fun `amounts that do not fit in a signed 64-bit minor unit are rejected`() {
        assertFailsWith<FeeValidationException> {
            Money.toMinorUnits(BigDecimal("99999999999999999999"), "USD")
        }
    }

    @Test
    fun `an unknown ISO currency code is rejected as unsupported`() {
        val error = assertFailsWith<FeeValidationException> {
            Money.toMinorUnits(BigDecimal("1"), "XYZW")
        }
        assertEquals("UNSUPPORTED_FEE_POLICY", error.code)
    }
}
