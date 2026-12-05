package com.example.fees.api

import com.example.fees.domain.FeeValidationException
import com.example.fees.domain.Money
import com.example.fees.domain.RawTransaction
import com.example.fees.domain.RequestFingerprint
import com.example.fees.domain.TransactionId
import com.example.fees.domain.TransactionNormalizer
import com.fasterxml.jackson.module.kotlin.readValue
import org.http4k.core.HttpHandler
import org.http4k.core.Method.GET
import org.http4k.core.Method.POST
import org.http4k.core.Request
import org.http4k.core.Response
import org.http4k.core.Status
import org.http4k.routing.bind
import org.http4k.routing.path
import org.http4k.routing.routes
import java.math.BigDecimal

/** Thin HTTP adapter: parses, normalizes, delegates to [FeeSubmission], and maps outcomes to HTTP. */
class TransactionFeeRoutes(private val fees: FeeSubmission) {

    val handler: HttpHandler = routes(
        "/transaction/fee" bind POST to ::submit,
        "/transaction/{transactionId}/fee" bind GET to ::status,
    )

    private fun submit(request: Request): Response {
        val raw = readBounded(request)
            ?: return problem(Status.BAD_REQUEST, "INVALID_REQUEST", "The request body is too large")
        val body = try {
            FeeJson.mapper.readValue<FeeRequestDto>(raw)
        } catch (_: Exception) {
            return problem(Status.BAD_REQUEST, "INVALID_REQUEST", "The request body is not a valid fee request")
        }
        val headerKey = request.header("Idempotency-Key")
        if (headerKey != null && headerKey != body.transactionId) {
            return problem(Status.BAD_REQUEST, "IDEMPOTENCY_KEY_MISMATCH", "Idempotency-Key must equal transaction_id", body.transactionId)
        }
        val transaction = try {
            TransactionNormalizer.normalize(body.toRaw())
        } catch (e: FeeValidationException) {
            val status = if (e.code == "INVALID_REQUEST") Status.BAD_REQUEST else Status.UNPROCESSABLE_ENTITY
            return problem(status, e.code, e.message ?: "Invalid fee request", body.transactionId)
        }
        val result = try {
            fees.submit(transaction, RequestFingerprint.of(transaction))
        } catch (e: WorkflowUnavailableException) {
            return problem(Status.SERVICE_UNAVAILABLE, "WORKFLOW_UNAVAILABLE", "The fee workflow engine is unavailable, retry later", body.transactionId)
        }
        return when (result) {
            is SubmitResult.Settled -> json(Status.OK, successBody(result.view))
            is SubmitResult.Declined -> problem(Status.UNPROCESSABLE_ENTITY, "FEE_CHARGE_DECLINED", "The provider declined the fee", body.transactionId)
            is SubmitResult.Pending -> json(
                Status.ACCEPTED,
                PendingBody(body.transactionId, result.view.status.name, "/transaction/${body.transactionId}/fee"),
            )
            is SubmitResult.Conflict -> problem(Status.CONFLICT, "TRANSACTION_CONFLICT", "transaction_id was already used with a different request", result.transactionId)
        }
    }

    private fun status(request: Request): Response {
        val id = request.path("transactionId")
        if (id == null || !TransactionId.isValid(id)) {
            return problem(Status.NOT_FOUND, "FEE_NOT_FOUND", "No fee workflow for this transaction")
        }
        val view = try {
            fees.status(id)
        } catch (e: WorkflowUnavailableException) {
            return problem(Status.SERVICE_UNAVAILABLE, "WORKFLOW_UNAVAILABLE", "The fee workflow engine is unavailable, retry later", id)
        } ?: return problem(Status.NOT_FOUND, "FEE_NOT_FOUND", "No fee workflow for this transaction", id)
        return json(Status.OK, statusBody(view))
    }

    private fun successBody(view: FeeView): SuccessBody {
        val fee = requireNotNull(view.fee) { "a settled fee always has a calculation" }
        return SuccessBody(
            transactionId = view.transaction.transactionId,
            amount = Money.toMajor(view.transaction.amountMinor, view.transaction.asset),
            asset = view.transaction.asset,
            type = view.transaction.type.wireValue,
            fee = Money.toMajor(fee.feeMinor, fee.asset),
            rate = fee.rate,
            description = fee.description,
        )
    }

    private fun statusBody(view: FeeView) = StatusBody(
        transactionId = view.transaction.transactionId,
        status = view.status.name,
        amount = Money.toMajor(view.transaction.amountMinor, view.transaction.asset),
        asset = view.transaction.asset,
        assetType = view.transaction.assetType.name,
        type = view.transaction.type.wireValue,
        state = view.transaction.state.wireValue,
        createdAt = view.transaction.createdAt.toString(),
        fee = view.fee?.let { Money.toMajor(it.feeMinor, it.asset) },
        rate = view.fee?.rate,
        description = view.fee?.description,
        policy = view.fee?.let { PolicyBody(it.policyId, it.policyVersion) },
        charge = view.charge?.let { ChargeBody(it.chargeId, it.status.name, it.processedAt.toString()) },
        recordedAt = view.recordedAt?.toString(),
        failureCode = view.failureCode,
        updatedAt = view.updatedAt.toString(),
    )

    private fun json(status: Status, body: Any): Response =
        Response(status).header("Content-Type", "application/json").body(FeeJson.mapper.writeValueAsString(body))

    private fun problem(status: Status, code: String, detail: String, transactionId: String? = null): Response {
        val body = ProblemBody(
            type = "https://example.test/problems/${code.lowercase().replace('_', '-')}",
            title = code.lowercase().split('_').joinToString(" ") { it.replaceFirstChar(Char::uppercase) },
            status = status.code,
            detail = detail,
            instance = "/transaction/fee",
            code = code,
            transactionId = transactionId,
        )
        return Response(status).header("Content-Type", "application/problem+json").body(FeeJson.mapper.writeValueAsString(body))
    }
}

data class FeeRequestDto(
    val transactionId: String,
    val amount: BigDecimal,
    val asset: String,
    val assetType: String,
    val type: String,
    val state: String,
    val createdAt: String,
) {
    fun toRaw() = RawTransaction(transactionId, amount, asset, assetType, type, state, createdAt)
}

data class SuccessBody(
    val transactionId: String,
    val amount: BigDecimal,
    val asset: String,
    val type: String,
    val fee: BigDecimal,
    val rate: BigDecimal,
    val description: String,
)

data class PendingBody(val transactionId: String, val state: String, val statusUrl: String)

data class PolicyBody(val id: String, val version: Int)

data class ChargeBody(val chargeId: String?, val status: String, val processedAt: String)

data class StatusBody(
    val transactionId: String,
    val status: String,
    val amount: BigDecimal,
    val asset: String,
    val assetType: String,
    val type: String,
    val state: String,
    val createdAt: String,
    val fee: BigDecimal?,
    val rate: BigDecimal?,
    val description: String?,
    val policy: PolicyBody?,
    val charge: ChargeBody?,
    val recordedAt: String?,
    val failureCode: String?,
    val updatedAt: String,
)

data class ProblemBody(
    val type: String,
    val title: String,
    val status: Int,
    val detail: String,
    val instance: String,
    val code: String,
    val transactionId: String?,
)

/** Generous for the fee request (about 300 bytes). Counted in bytes, and read with a bound so memory stays capped. */
private const val MAX_BODY_BYTES = 8 * 1024

/** Reads at most [MAX_BODY_BYTES] bytes; returns null when the body is longer. */
private fun readBounded(request: Request): String? {
    val bytes = request.body.stream.readNBytes(MAX_BODY_BYTES + 1)
    return if (bytes.size > MAX_BODY_BYTES) null else String(bytes, Charsets.UTF_8)
}
