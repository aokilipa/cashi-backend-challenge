package com.example.fees.domain

import kotlinx.serialization.Serializable
import java.time.Instant

@Serializable
enum class AssetType { FIAT, CRYPTO }

@Serializable
enum class TransactionType(val wireValue: String) {
    MOBILE_TOP_UP("Mobile Top Up"),
}

@Serializable
enum class TransactionState(val wireValue: String) {
    SETTLED_PENDING_FEE("SETTLED - PENDING FEE"),
}

/** Normalized, immutable transaction. Money is in integer minor units. */
@Serializable
data class Transaction(
    val transactionId: String,
    val amountMinor: Long,
    val asset: String,
    val assetType: AssetType,
    val type: TransactionType,
    val state: TransactionState,
    @Serializable(with = InstantSerializer::class) val createdAt: Instant,
)
