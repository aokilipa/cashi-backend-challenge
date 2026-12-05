package com.example.fees.workflow

import dev.restate.sdk.annotation.Handler
import dev.restate.sdk.annotation.Shared
import dev.restate.sdk.annotation.VirtualObject
import dev.restate.sdk.common.StateKey
import dev.restate.sdk.common.TerminalException
import dev.restate.sdk.kotlin.state
import dev.restate.sdk.kotlin.stateKey

/** Keyed by transaction ID. Holds the final record until explicitly cleared, beyond workflow retention. */
@VirtualObject
class FeeLedgerObject {

    private val recordKey: StateKey<FeeRecord> = stateKey("record")

    /** Write-once: the same record returns the stored one; a different record is a terminal conflict. */
    @Handler
    suspend fun record(record: FeeRecord): FeeRecord {
        val state = state()
        val existing = state.get(recordKey)
        if (existing != null) {
            if (sameIdentity(existing, record)) return existing
            throw TerminalException(409, "TRANSACTION_CONFLICT")
        }
        state.set(recordKey, record)
        return record
    }

    @Shared
    suspend fun get(): FeeRecord? = state().get(recordKey)

    private fun sameIdentity(a: FeeRecord, b: FeeRecord) =
        a.requestFingerprint == b.requestFingerprint && a.fee == b.fee && a.charge == b.charge
}
