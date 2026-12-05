package com.example.fees.domain

import java.math.BigDecimal
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FeePolicyRegistryTest {

    private val registry = FeePolicyRegistry(listOf(MobileTopUpFiatPolicy))

    @Test
    fun `a supported transaction is calculated by its single matching policy`() {
        val fee = registry.calculate(transaction())

        assertEquals("mobile-top-up-fiat-v1", fee.policyId)
        assertEquals(150L, fee.feeMinor)
    }

    @Test
    fun `no matching policy is a terminal unsupported-policy error`() {
        val error = assertFailsWith<FeeValidationException> {
            registry.calculate(transaction(assetType = AssetType.CRYPTO))
        }
        assertEquals("UNSUPPORTED_FEE_POLICY", error.code)
    }

    @Test
    fun `two matching policies are a configuration error, never a silent choice`() {
        val ambiguous = FeePolicyRegistry(listOf(MobileTopUpFiatPolicy, MobileTopUpFiatPolicy))

        val error = assertFailsWith<FeeValidationException> { ambiguous.calculate(transaction()) }
        assertEquals("UNSUPPORTED_FEE_POLICY", error.code)
    }

    private fun transaction(assetType: AssetType = AssetType.FIAT) = Transaction(
        transactionId = "txn_001",
        amountMinor = 100_000,
        asset = "USD",
        assetType = assetType,
        type = TransactionType.MOBILE_TOP_UP,
        state = TransactionState.SETTLED_PENDING_FEE,
        createdAt = Instant.parse("2023-08-30T15:42:17.610059Z"),
    )
}
