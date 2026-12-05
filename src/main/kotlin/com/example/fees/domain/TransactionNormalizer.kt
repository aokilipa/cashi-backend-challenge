package com.example.fees.domain

import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** Turns wire values into the normalized [Transaction], or throws a [FeeValidationException]. */
object TransactionNormalizer {

    fun normalize(raw: RawTransaction): Transaction {
        require(raw.transactionId.isNotBlank()) { "transaction_id is required" }
        val assetType = parseAssetType(raw.assetType)
        val type = TransactionType.entries.firstOrNull { it.wireValue == raw.type }
            ?: throw FeeValidationException("UNSUPPORTED_FEE_POLICY", "No fee policy supports ${raw.type}")
        val state = TransactionState.entries.firstOrNull { it.wireValue == raw.state }
            ?: throw FeeValidationException("VALIDATION_FAILED", "Unexpected state ${raw.state}")
        return Transaction(
            transactionId = raw.transactionId,
            amountMinor = Money.toMinorUnits(raw.amount, raw.asset),
            asset = raw.asset,
            assetType = assetType,
            type = type,
            state = state,
            createdAt = parseCreatedAt(raw.createdAt),
        )
    }

    private fun parseAssetType(value: String): AssetType {
        val assetType = AssetType.entries.firstOrNull { it.name == value }
            ?: throw FeeValidationException("VALIDATION_FAILED", "Unexpected asset_type $value")
        if (assetType == AssetType.CRYPTO) {
            throw FeeValidationException("UNSUPPORTED_FEE_POLICY", "No fee policy supports CRYPTO")
        }
        return assetType
    }

    /** Accepts the challenge's zoneless "yyyy-MM-dd HH:mm:ss[.ffffff]", ISO-8601 with 'T', and ISO-8601 with an offset. Zoneless input is UTC. */
    internal fun parseCreatedAt(raw: String): Instant = try {
        Instant.parse(raw)
    } catch (e: Exception) {
        try {
            OffsetDateTime.parse(raw).toInstant()
        } catch (e: Exception) {
            try {
                LocalDateTime.parse(raw.replace(' ', 'T')).toInstant(ZoneOffset.UTC)
            } catch (e: Exception) {
                throw FeeValidationException("VALIDATION_FAILED", "created_at is not a valid timestamp")
            }
        }
    }
}
