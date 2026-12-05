package com.example.fees.domain

import kotlinx.serialization.Serializable
import java.time.Instant

@Serializable
enum class WorkflowStatus { RECEIVED, CALCULATED, CHARGING, CHARGED, RECORDED, NO_CHARGE, FAILED }

@Serializable
enum class ChargeStatus { CHARGED, DECLINED }

/** The provider's answer for one fee charge. [chargeId] is null for a decline. */
@Serializable
data class ChargeReceipt(
    val chargeId: String?,
    val idempotencyKey: String,
    val status: ChargeStatus,
    val declineCode: String? = null,
    @Serializable(with = InstantSerializer::class) val processedAt: Instant,
)
