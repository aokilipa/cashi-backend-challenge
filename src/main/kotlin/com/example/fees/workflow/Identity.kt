package com.example.fees.workflow

import com.example.fees.domain.RequestFingerprint
import com.example.fees.domain.Transaction
import dev.restate.sdk.common.TerminalException

/**
 * The ingress can call any handler directly, so each one that writes checks that its key and fingerprint
 * belong to the transaction it was given. Terminal: retrying the same input cannot succeed.
 */
internal fun requireIdentity(key: String, transaction: Transaction, fingerprint: String) {
    if (key != transaction.transactionId) throw TerminalException(400, "transaction_id does not match the key")
    if (fingerprint != RequestFingerprint.of(transaction)) throw TerminalException(400, "fingerprint does not match the transaction")
}
