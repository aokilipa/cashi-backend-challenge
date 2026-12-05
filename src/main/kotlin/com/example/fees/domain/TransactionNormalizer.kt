package com.example.fees.domain

import java.math.BigDecimal
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** Turns wire values into the normalized [Transaction]. Checks run in order and the first failure is returned. */
object TransactionNormalizer {

    fun normalize(raw: RawTransaction): Outcome<Transaction, FeeValidationException> {
        checkTransactionId(raw.transactionId).getOrReturn { return Outcome.Fail(it) }
        checkAmountRange(raw.amount).getOrReturn { return Outcome.Fail(it) }
        val assetType = parseAssetType(raw.assetType).getOrReturn { return Outcome.Fail(it) }
        val type = parseType(raw.type).getOrReturn { return Outcome.Fail(it) }
        val state = parseState(raw.state).getOrReturn { return Outcome.Fail(it) }
        val amountMinor = Money.toMinorUnits(raw.amount, raw.asset).getOrReturn { return Outcome.Fail(it) }
        val createdAt = parseCreatedAt(raw.createdAt).getOrReturn { return Outcome.Fail(it) }
        return Outcome.Ok(
            Transaction(
                transactionId = raw.transactionId,
                amountMinor = amountMinor,
                asset = raw.asset,
                assetType = assetType,
                type = type,
                state = state,
                createdAt = createdAt,
            ),
        )
    }

    private fun checkTransactionId(id: String): Outcome<Unit, FeeValidationException> =
        if (TransactionId.isValid(id)) Outcome.Ok(Unit)
        else rejected("INVALID_REQUEST", "transaction_id must be 1-128 letters, digits, _ . : or -")

    // Reject extreme exponents before Money expands them into a huge integer.
    private fun checkAmountRange(amount: BigDecimal): Outcome<Unit, FeeValidationException> =
        if (amount.precision() > 30 || amount.scale() > 18 || amount.scale() < -18) rejected("VALIDATION_FAILED", "Amount is out of range")
        else Outcome.Ok(Unit)

    private fun parseAssetType(value: String): Outcome<AssetType, FeeValidationException> {
        val assetType = AssetType.entries.firstOrNull { it.name == value }
            ?: return rejected("VALIDATION_FAILED", "Unexpected asset_type $value")
        return if (assetType == AssetType.CRYPTO) rejected("UNSUPPORTED_FEE_POLICY", "No fee policy supports CRYPTO")
        else Outcome.Ok(assetType)
    }

    private fun parseType(value: String): Outcome<TransactionType, FeeValidationException> =
        TransactionType.entries.firstOrNull { it.wireValue == value }?.let { Outcome.Ok(it) }
            ?: rejected("UNSUPPORTED_FEE_POLICY", "No fee policy supports $value")

    private fun parseState(value: String): Outcome<TransactionState, FeeValidationException> =
        TransactionState.entries.firstOrNull { it.wireValue == value }?.let { Outcome.Ok(it) }
            ?: rejected("VALIDATION_FAILED", "Unexpected state $value")

    /** Readers in the order they are tried. The challenge's zoneless form is read as UTC. */
    private val timestampReaders: List<(String) -> Instant> = listOf(
        { Instant.parse(it) },
        { OffsetDateTime.parse(it).toInstant() },
        { LocalDateTime.parse(it.replace(' ', 'T')).toInstant(ZoneOffset.UTC) },
    )

    /** Accepts the challenge's zoneless "yyyy-MM-dd HH:mm:ss[.ffffff]", ISO-8601 with 'T', and ISO-8601 with an offset. */
    internal fun parseCreatedAt(raw: String): Outcome<Instant, FeeValidationException> {
        if (raw.length > 64) return rejected("VALIDATION_FAILED", "created_at is too long")
        val instant = timestampReaders.firstNotNullOfOrNull { readOrNull(it, raw) }
            ?: return rejected("VALIDATION_FAILED", "created_at is not a valid timestamp")
        return Outcome.Ok(instant)
    }

    private fun readOrNull(reader: (String) -> Instant, raw: String): Instant? = try {
        reader(raw)
    } catch (_: DateTimeException) {
        null
    }

    private fun <T> rejected(code: String, message: String): Outcome<T, FeeValidationException> =
        Outcome.Fail(FeeValidationException(code, message))
}
