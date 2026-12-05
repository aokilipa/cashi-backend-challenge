package com.example.fees.domain

import java.security.MessageDigest

/** SHA-256 over the normalized, immutable inputs. Two requests with the same fingerprint are the same request. */
object RequestFingerprint {
    fun of(tx: Transaction): String {
        val canonical = listOf(
            tx.transactionId,
            tx.amountMinor,
            tx.asset,
            tx.assetType,
            tx.type,
            tx.state,
            tx.createdAt,
        ).joinToString("|")
        return MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
}
