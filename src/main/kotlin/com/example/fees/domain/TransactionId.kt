package com.example.fees.domain

/**
 * Transaction IDs become Restate keys and URL path segments, so only a bounded, URL-safe alphabet is accepted.
 */
object TransactionId {
    // The first character must be alphanumeric, so "." and ".." can never be a path segment.
    private val allowed = Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")

    fun isValid(id: String): Boolean = allowed.matches(id)
}
