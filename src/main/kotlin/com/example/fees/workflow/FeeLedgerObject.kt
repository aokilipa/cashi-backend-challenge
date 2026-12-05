package com.example.fees.workflow

import dev.restate.sdk.annotation.Handler
import dev.restate.sdk.annotation.Shared
import dev.restate.sdk.annotation.VirtualObject
import dev.restate.sdk.common.StateKey
import dev.restate.sdk.common.TerminalException
import dev.restate.sdk.kotlin.objectKey
import dev.restate.sdk.kotlin.runBlock
import dev.restate.sdk.kotlin.state
import dev.restate.sdk.kotlin.stateKey
import org.slf4j.LoggerFactory

/**
 * Test seam for the recording step. Production uses [None]; tests inject failures before the ledger write.
 */
fun interface LedgerFaults {
    fun beforeWrite(transactionId: String)

    companion object {
        val None = LedgerFaults { }
    }
}

/** Keyed by transaction ID. Holds the final record until explicitly cleared, beyond workflow retention. */
@VirtualObject
class FeeLedgerObject(private val faults: LedgerFaults = LedgerFaults.None) {

    private val log = LoggerFactory.getLogger(FeeLedgerObject::class.java)

    private val recordKey: StateKey<FeeRecord> = stateKey("record")

    /** Write-once: the same record returns the stored one; a different record is a terminal conflict. */
    @Handler
    suspend fun record(record: FeeRecord): FeeRecord {
        requireIdentity(objectKey(), record.transaction, record.requestFingerprint)
        val state = state()
        val existing = state.get(recordKey)
        if (existing != null) {
            if (sameIdentity(existing, record)) return existing
            log.warn("fee.ledger_conflict transaction_id={}", objectKey())
            throw TerminalException(409, "TRANSACTION_CONFLICT")
        }
        // Inside runBlock so a fault is retried by Restate; the write only happens once the step succeeds.
        runBlock("write-ledger") { faults.beforeWrite(objectKey()) }
        state.set(recordKey, record)
        log.info("fee.ledger_write transaction_id={} status={}", objectKey(), record.status)
        return record
    }

    @Shared
    suspend fun get(): FeeRecord? = state().get(recordKey)

    private fun sameIdentity(a: FeeRecord, b: FeeRecord) =
        a.requestFingerprint == b.requestFingerprint && a.fee == b.fee && a.charge == b.charge
}
