package com.example.fees.domain

import java.math.BigDecimal
import kotlin.test.Test
import kotlin.test.assertEquals

class MobileTopUpFiatPolicyTest {

    private val policy = MobileTopUpFiatPolicy

    @Test
    fun `a 1000 USD mobile top-up charges 1_50 at 0_15 percent`() {
        val fee = policy.calculate(transaction(amountMinor = 100_000))

        assertEquals(150L, fee.feeMinor)
        assertEquals(BigDecimal("0.0015"), fee.rate)
        assertEquals("Standard fee rate of 0.15%", fee.description)
        assertEquals("mobile-top-up-fiat-v1", fee.policyId)
        assertEquals(1, fee.policyVersion)
        assertEquals("USD", fee.asset)
    }

    @Test
    fun `a fee below half a cent rounds down to zero`() {
        // 333 cents * 0.0015 = 0.4995 cents
        assertEquals(0L, policy.calculate(transaction(amountMinor = 333)).feeMinor)
    }

    @Test
    fun `a fee just above half a cent rounds up to one cent`() {
        // 334 cents * 0.0015 = 0.501 cents
        assertEquals(1L, policy.calculate(transaction(amountMinor = 334)).feeMinor)
    }

    @Test
    fun `a fee of exactly half a cent rounds half up`() {
        // 1000 cents * 0.0015 = 1.5 cents
        assertEquals(2L, policy.calculate(transaction(amountMinor = 1_000)).feeMinor)
    }

    private fun transaction(amountMinor: Long) = Transaction(
        transactionId = "txn_001",
        amountMinor = amountMinor,
        asset = "USD",
        assetType = AssetType.FIAT,
        type = TransactionType.MOBILE_TOP_UP,
        state = TransactionState.SETTLED_PENDING_FEE,
        createdAt = java.time.Instant.parse("2023-08-30T15:42:17.610059Z"),
    )
}
