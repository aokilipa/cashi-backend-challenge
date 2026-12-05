package com.example.fees.api

import com.example.fees.domain.FeeValidationException
import com.example.fees.domain.Outcome
import com.example.fees.domain.Money
import com.example.fees.domain.RawTransaction
import com.example.fees.domain.RequestFingerprint
import com.example.fees.domain.Transaction
import com.example.fees.domain.TransactionId
import com.example.fees.domain.TransactionNormalizer
import com.example.fees.domain.getOrReturn
import com.example.fees.domain.mapError
import com.fasterxml.jackson.core.JsonProcessingException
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
import org.slf4j.LoggerFactory
import java.math.BigDecimal

/**
 * Thin HTTP adapter. Each route is a pipeline of steps that return [Outcome]; the first failed step
 * becomes the response, so the route bodies read as a sequence and carry no error branching.
 */
class TransactionFeeRoutes(private val fees: FeeSubmission) {

    private val log = LoggerFactory.getLogger(TransactionFeeRoutes::class.java)

    val handler: HttpHandler = routes(
        "/transaction/fee" bind POST to ::submit,
        "/transaction/{transactionId}/fee" bind GET to ::status,
    )

    private fun submit(request: Request): Response {
        val body = readBody(request).getOrReturn { return it }
        checkIdempotencyKey(request, body).getOrReturn { return it }
        val transaction = normalize(body).getOrReturn { return it }
        val result = submitTransaction(transaction, body.transactionId).getOrReturn { return it }
        return submitResponse(result, body.transactionId)
    }

    private fun status(request: Request): Response {
        val path = request.uri.path
        val id = request.path("transactionId")?.takeIf { TransactionId.isValid(it) }
            ?: return problem(ProblemCode.FEE_NOT_FOUND, NOT_FOUND_DETAIL, path)
        val view = findView(id, path).getOrReturn { return it }
        return json(Status.OK, statusBody(view))
    }

    // Submit steps: each returns the value for the next step, or the Response to send.

    private fun readBody(request: Request): Step<FeeRequestDto> {
        val raw = readBounded(request)
            ?: return fail(ProblemCode.INVALID_REQUEST, "The request body is too large", SUBMIT_PATH)
        return try {
            Outcome.Ok(FeeJson.mapper.readValue<FeeRequestDto>(raw))
        } catch (_: JsonProcessingException) {
            fail(ProblemCode.INVALID_REQUEST, "The request body is not a valid fee request", SUBMIT_PATH)
        }
    }

    private fun checkIdempotencyKey(request: Request, body: FeeRequestDto): Step<Unit> {
        val headerKey = request.header("Idempotency-Key") ?: return Outcome.Ok(Unit)
        if (headerKey == body.transactionId) return Outcome.Ok(Unit)
        return fail(ProblemCode.IDEMPOTENCY_KEY_MISMATCH, "Idempotency-Key must equal transaction_id", SUBMIT_PATH, body.transactionId)
    }

    private fun normalize(body: FeeRequestDto): Step<Transaction> =
        TransactionNormalizer.normalize(body.toRaw()).mapError { e ->
            problem(ProblemCode.fromDomain(e.code), e.message ?: "Invalid fee request", SUBMIT_PATH, body.transactionId)
        }

    private fun submitTransaction(transaction: Transaction, transactionId: String): Step<SubmitResult> = try {
        Outcome.Ok(fees.submit(transaction, RequestFingerprint.of(transaction)))
    } catch (_: WorkflowUnavailableException) {
        fail(ProblemCode.WORKFLOW_UNAVAILABLE, UNAVAILABLE_DETAIL, SUBMIT_PATH, transactionId)
    }

    private fun submitResponse(result: SubmitResult, transactionId: String): Response = when (result) {
        is SubmitResult.Settled -> json(Status.OK, successBody(result.view))
        is SubmitResult.Declined -> problem(ProblemCode.FEE_CHARGE_DECLINED, "The provider declined the fee", SUBMIT_PATH, transactionId)
        is SubmitResult.Pending -> json(
            Status.ACCEPTED,
            PendingBody(transactionId, result.view.status.name, "/transaction/$transactionId/fee"),
        )
        is SubmitResult.Conflict -> problem(ProblemCode.TRANSACTION_CONFLICT, "transaction_id was already used with a different request", SUBMIT_PATH, result.transactionId)
    }

    // Status step.

    private fun findView(id: String, path: String): Step<FeeView> {
        val view = try {
            fees.status(id)
        } catch (_: WorkflowUnavailableException) {
            return fail(ProblemCode.WORKFLOW_UNAVAILABLE, UNAVAILABLE_DETAIL, path, id)
        }
        return view?.let { Outcome.Ok(it) } ?: fail(ProblemCode.FEE_NOT_FOUND, NOT_FOUND_DETAIL, path, id)
    }

    // Response builders.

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

    private fun problem(code: ProblemCode, detail: String, instance: String, transactionId: String? = null): Response {
        log.warn("request.rejected code={} status={} transaction_id={} instance={}", code.name, code.status.code, transactionId, instance)
        val body = ProblemBody(
            type = "https://example.test/problems/${code.name.lowercase().replace('_', '-')}",
            title = code.name.lowercase().split('_').joinToString(" ") { it.replaceFirstChar(Char::uppercase) },
            status = code.status.code,
            detail = detail,
            instance = instance,
            code = code.name,
            transactionId = transactionId,
        )
        return Response(code.status).header("Content-Type", "application/problem+json").body(FeeJson.mapper.writeValueAsString(body))
    }

    private fun fail(code: ProblemCode, detail: String, instance: String, transactionId: String? = null) =
        Outcome.Fail(problem(code, detail, instance, transactionId))

    private companion object {
        const val SUBMIT_PATH = "/transaction/fee"
        const val NOT_FOUND_DETAIL = "No fee workflow for this transaction"
        const val UNAVAILABLE_DETAIL = "The fee workflow engine is unavailable, retry later"
    }
}

/** Route-level failure codes. Each carries its HTTP status, so a code cannot be paired with the wrong status. */
private enum class ProblemCode(val status: Status) {
    INVALID_REQUEST(Status.BAD_REQUEST),
    IDEMPOTENCY_KEY_MISMATCH(Status.BAD_REQUEST),
    UNSUPPORTED_FEE_POLICY(Status.UNPROCESSABLE_ENTITY),
    VALIDATION_FAILED(Status.UNPROCESSABLE_ENTITY),
    FEE_CHARGE_DECLINED(Status.UNPROCESSABLE_ENTITY),
    TRANSACTION_CONFLICT(Status.CONFLICT),
    FEE_NOT_FOUND(Status.NOT_FOUND),
    WORKFLOW_UNAVAILABLE(Status.SERVICE_UNAVAILABLE);

    companion object {
        /** Domain validation codes map to their route codes; anything unrecognised is a validation failure. */
        fun fromDomain(code: String): ProblemCode = entries.firstOrNull { it.name == code } ?: VALIDATION_FAILED
    }
}

/** A step either yields its value or fails with the response to send. */
private typealias Step<T> = Outcome<T, Response>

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
