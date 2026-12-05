package com.example.fees.domain

import java.math.BigDecimal
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals

class TransactionNormalizerTest {

    private val sample = RawTransaction(
        transactionId = "txn_001",
        amount = BigDecimal("1000"),
        asset = "USD",
        assetType = "FIAT",
        type = "Mobile Top Up",
        state = "SETTLED - PENDING FEE",
        createdAt = "2023-08-30 15:42:17.610059",
    )

    @Test
    fun `the supplied sample normalizes to a USD top-up in cents with a UTC timestamp`() {
        val tx = TransactionNormalizer.normalize(sample)

        assertEquals("txn_001", tx.transactionId)
        assertEquals(100_000L, tx.amountMinor)
        assertEquals(AssetType.FIAT, tx.assetType)
        assertEquals(TransactionType.MOBILE_TOP_UP, tx.type)
        assertEquals(TransactionState.SETTLED_PENDING_FEE, tx.state)
        assertEquals(Instant.parse("2023-08-30T15:42:17.610059Z"), tx.createdAt)
    }

    @Test
    fun `the legacy timestamp and the ISO-8601 form of the same instant produce the same fingerprint`() {
        val legacy = RequestFingerprint.of(TransactionNormalizer.normalize(sample))
        val iso = RequestFingerprint.of(
            TransactionNormalizer.normalize(sample.copy(createdAt = "2023-08-30T15:42:17.610059Z")),
        )

        assertEquals(legacy, iso)
    }

    @Test
    fun `changing the amount changes the fingerprint`() {
        val original = RequestFingerprint.of(TransactionNormalizer.normalize(sample))
        val changed = RequestFingerprint.of(TransactionNormalizer.normalize(sample.copy(amount = BigDecimal("2000"))))

        assertNotEquals(original, changed)
    }

    @Test
    fun `an unknown transaction type is an unsupported fee policy`() {
        val error = assertFailsWith<FeeValidationException> {
            TransactionNormalizer.normalize(sample.copy(type = "Card Payment"))
        }
        assertEquals("UNSUPPORTED_FEE_POLICY", error.code)
    }

    @Test
    fun `a crypto asset has no fee policy yet`() {
        val error = assertFailsWith<FeeValidationException> {
            TransactionNormalizer.normalize(sample.copy(assetType = "CRYPTO", asset = "BTC"))
        }
        assertEquals("UNSUPPORTED_FEE_POLICY", error.code)
    }

    @Test
    fun `an unexpected state is a validation failure`() {
        val error = assertFailsWith<FeeValidationException> {
            TransactionNormalizer.normalize(sample.copy(state = "PENDING"))
        }
        assertEquals("VALIDATION_FAILED", error.code)
    }

    @Test
    fun `an unparseable timestamp is a validation failure`() {
        val error = assertFailsWith<FeeValidationException> {
            TransactionNormalizer.normalize(sample.copy(createdAt = "30/08/2023"))
        }
        assertEquals("VALIDATION_FAILED", error.code)
    }

    @Test
    fun `a blank transaction ID is an invalid request, not a crash`() {
        val error = assertFailsWith<FeeValidationException> {
            TransactionNormalizer.normalize(sample.copy(transactionId = " "))
        }
        assertEquals("INVALID_REQUEST", error.code)
    }

    @Test
    fun `a transaction ID with path characters is an invalid request`() {
        for (id in listOf("a/b", "a?b", "a b", "a%2Fb")) {
            val error = assertFailsWith<FeeValidationException> {
                TransactionNormalizer.normalize(sample.copy(transactionId = id))
            }
            assertEquals("INVALID_REQUEST", error.code, id)
        }
    }

    @Test
    fun `a transaction ID longer than 128 characters is an invalid request`() {
        val error = assertFailsWith<FeeValidationException> {
            TransactionNormalizer.normalize(sample.copy(transactionId = "x".repeat(129)))
        }
        assertEquals("INVALID_REQUEST", error.code)
    }

    @Test
    fun `an over-long created_at is a validation failure`() {
        val error = assertFailsWith<FeeValidationException> {
            TransactionNormalizer.normalize(sample.copy(createdAt = "2023-08-30 " + "1".repeat(100)))
        }
        assertEquals("VALIDATION_FAILED", error.code)
    }

    @Test
    fun `an amount with an extreme exponent is rejected without expanding it`() {
        val error = assertFailsWith<FeeValidationException> {
            TransactionNormalizer.normalize(sample.copy(amount = BigDecimal("1E+1000000000")))
        }
        assertEquals("VALIDATION_FAILED", error.code)
    }

    @Test
    fun `dot-segments are invalid transaction IDs because URL clients may normalize them away`() {
        for (id in listOf(".", "..", "-leading")) {
            val error = assertFailsWith<FeeValidationException> {
                TransactionNormalizer.normalize(sample.copy(transactionId = id))
            }
            assertEquals("INVALID_REQUEST", error.code, id)
        }
    }
}
