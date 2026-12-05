package com.example.fees.domain

import java.math.BigDecimal

/** Request values exactly as received; strings are the wire values from the API contract. */
data class RawTransaction(
    val transactionId: String,
    val amount: BigDecimal,
    val asset: String,
    val assetType: String,
    val type: String,
    val state: String,
    val createdAt: String,
)
