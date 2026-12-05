package com.example.fees.adapters.charge

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull

class FakeFeeProviderTest {

    private val key = "fee:txn_001:mobile-top-up-fiat-v1"
    private val command = ChargeCommand(idempotencyKey = key, amountMinor = 150, asset = "USD")

    @Test
    fun `the same idempotency key charges once and returns the same receipt`() {
        val provider = FakeFeeProvider()

        val first = assertIs<ProviderResult.Charged>(provider.charge(command))
        val second = assertIs<ProviderResult.Charged>(provider.charge(command))

        assertEquals(first.chargeId, second.chargeId)
        assertEquals(1, provider.logicalChargeCount(key))
    }

    @Test
    fun `transient failures are retried with the same key until the provider answers`() {
        val provider = FakeFeeProvider(transientFailures = 2)

        assertIs<ProviderResult.TransientFailure>(provider.charge(command))
        assertIs<ProviderResult.TransientFailure>(provider.charge(command))
        assertIs<ProviderResult.Charged>(provider.charge(command))

        assertEquals(1, provider.logicalChargeCount(key))
    }

    @Test
    fun `a commit whose response is lost is recovered by replaying the key`() {
        val provider = FakeFeeProvider(commitThenLoseResponse = true)

        assertIs<ProviderResult.TransientFailure>(provider.charge(command))
        val replay = assertIs<ProviderResult.Charged>(provider.charge(command))

        assertNotNull(replay.chargeId)
        assertEquals(1, provider.logicalChargeCount(key))
    }

    @Test
    fun `a decline is terminal and replays without a new charge`() {
        val provider = FakeFeeProvider(declineWith = "CARD_DECLINED")

        val first = assertIs<ProviderResult.Declined>(provider.charge(command))
        val second = assertIs<ProviderResult.Declined>(provider.charge(command))

        assertEquals("CARD_DECLINED", first.code)
        assertEquals(first.code, second.code)
        assertEquals(0, provider.logicalChargeCount(key))
    }

    @Test
    fun `concurrent requests for one key charge once and share the receipt`() {
        val provider = FakeFeeProvider()
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8)
        try {
            val results = (1..400).map { pool.submit<ProviderResult> { provider.charge(command) } }.map { it.get() }

            assertEquals(1, provider.logicalChargeCount(key))
            assertEquals(1, results.map { (it as ProviderResult.Charged).chargeId }.toSet().size)
        } finally {
            pool.shutdownNow()
        }
    }
}
