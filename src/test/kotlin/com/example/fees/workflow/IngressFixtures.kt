package com.example.fees.workflow

import com.example.fees.domain.AssetType
import com.example.fees.domain.RawTransaction
import com.example.fees.domain.RequestFingerprint
import com.example.fees.domain.Transaction
import com.example.fees.domain.TransactionNormalizer
import com.example.fees.domain.getOrThrow
import com.example.fees.infra.RestateFeeSubmission
import org.http4k.client.JavaHttpClient
import org.http4k.core.Uri
import org.http4k.filter.ClientFilters
import org.http4k.core.then
import java.math.BigDecimal
import kotlin.time.Duration.Companion.seconds

/** The production adapter, pointed at the sdk-testing ingress. Exercises the same HTTP path as the running app. */
fun submissionAgainst(ingressUrl: String) = RestateFeeSubmission(
    ClientFilters.SetBaseUriFrom(Uri.of(ingressUrl)).then(JavaHttpClient()),
    waitBudget = 30.seconds,
)

fun mobileTopUp(id: String, amount: String = "1000"): Pair<Transaction, String> {
    val transaction = TransactionNormalizer.normalize(
        RawTransaction(
            transactionId = id,
            amount = BigDecimal(amount),
            asset = "USD",
            assetType = AssetType.FIAT.name,
            type = "Mobile Top Up",
            state = "SETTLED - PENDING FEE",
            createdAt = "2023-08-30 15:42:17.610059",
        ),
    ).getOrThrow()
    return transaction to RequestFingerprint.of(transaction)
}
