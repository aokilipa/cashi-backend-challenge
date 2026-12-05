package com.example.fees.domain

/**
 * Transaction IDs become Restate keys and URL path segments, so only a bounded, URL-safe alphabet is accepted.
 */
object TransactionId {
    private val allowed = Regex("[A-Za-z0-9_.:-]{1,128}")

    fun isValid(id: String): Boolean = allowed.matches(id)
}
