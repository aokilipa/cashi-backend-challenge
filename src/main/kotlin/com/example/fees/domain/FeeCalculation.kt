package com.example.fees.domain

import kotlinx.serialization.Serializable
import java.math.BigDecimal

/** The immutable result of a fee policy. Stored as calculated, so later policy changes cannot alter it. */
@Serializable
data class FeeCalculation(
    val feeMinor: Long,
    val asset: String,
    val policyId: String,
    val policyVersion: Int,
    @Serializable(with = DecimalSerializer::class) val rate: BigDecimal,
    val description: String,
)
