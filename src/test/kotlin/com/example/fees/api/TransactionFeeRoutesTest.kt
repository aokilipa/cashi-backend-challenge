package com.example.fees.api

import com.example.fees.domain.AssetType
import com.example.fees.domain.ChargeReceipt
import com.example.fees.domain.ChargeStatus
import com.example.fees.domain.FeeCalculation
import com.example.fees.domain.Transaction
import com.example.fees.domain.TransactionState
import com.example.fees.domain.TransactionType
import com.example.fees.domain.WorkflowStatus
import org.http4k.core.Method
import org.http4k.core.Request
import org.http4k.core.Status
import java.math.BigDecimal
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class TransactionFeeRoutesTest {

    private val fees = FakeFeeSubmission()
    private val handler = TransactionFeeRoutes(fees).handler

    private val sampleBody = """
        {"transaction_id":"txn_001","amount":1000,"asset":"USD","asset_type":"FIAT",
         "type":"Mobile Top Up","state":"SETTLED - PENDING FEE","created_at":"2023-08-30 15:42:17.610059"}
    """.trimIndent()

    private val transaction = Transaction(
        transactionId = "txn_001",
        amountMinor = 100_000,
        asset = "USD",
        assetType = AssetType.FIAT,
        type = TransactionType.MOBILE_TOP_UP,
        state = TransactionState.SETTLED_PENDING_FEE,
        createdAt = Instant.parse("2023-08-30T15:42:17.610059Z"),
    )

    private val calculation = FeeCalculation(
        feeMinor = 150,
        asset = "USD",
        policyId = "mobile-top-up-fiat-v1",
        policyVersion = 1,
        rate = BigDecimal("0.0015"),
        description = "Standard fee rate of 0.15%",
    )

    private fun view(status: WorkflowStatus, charge: ChargeReceipt? = null, failureCode: String? = null) = FeeView(
        transaction = transaction,
        fingerprint = "fp",
        status = status,
        fee = calculation,
        charge = charge,
        failureCode = failureCode,
        updatedAt = Instant.parse("2026-12-04T10:00:00Z"),
    )

    private fun post(body: String, idempotencyKey: String? = null): Request =
        Request(Method.POST, "/transaction/fee")
            .header("Content-Type", "application/json")
            .let { if (idempotencyKey != null) it.header("Idempotency-Key", idempotencyKey) else it }
            .body(body)

    @Test
    fun `the supplied sample returns exactly the challenge response shape with plain numbers`() {
        fees.nextSubmit = SubmitResult.Settled(view(WorkflowStatus.RECORDED))

        val response = handler(post(sampleBody))

        assertEquals(Status.OK, response.status)
        assertEquals(
            """{"transaction_id":"txn_001","amount":1000,"asset":"USD","type":"Mobile Top Up","fee":1.5,"rate":0.0015,"description":"Standard fee rate of 0.15%"}""",
            response.bodyString(),
        )
    }

    @Test
    fun `a legacy timestamp is accepted and the same transaction is submitted`() {
        fees.nextSubmit = SubmitResult.Settled(view(WorkflowStatus.RECORDED))

        handler(post(sampleBody))

        assertEquals(Instant.parse("2023-08-30T15:42:17.610059Z"), fees.lastTransaction?.createdAt)
    }

    @Test
    fun `a zero fee returns 200 with a zero fee`() {
        fees.nextSubmit = SubmitResult.Settled(
            view(WorkflowStatus.NO_CHARGE).copy(fee = calculation.copy(feeMinor = 0)),
        )

        val response = handler(post(sampleBody))

        assertEquals(Status.OK, response.status)
        assertTrue(response.bodyString().contains("\"fee\":0,"))
    }

    @Test
    fun `malformed JSON returns Problem Details with INVALID_REQUEST`() {
        val response = handler(post("{not json"))

        assertEquals(Status.BAD_REQUEST, response.status)
        assertEquals("application/problem+json", response.header("Content-Type"))
        assertTrue(response.bodyString().contains("\"code\":\"INVALID_REQUEST\""))
    }

    @Test
    fun `an unsupported transaction type returns 422 UNSUPPORTED_FEE_POLICY`() {
        val response = handler(post(sampleBody.replace("Mobile Top Up", "Card Payment")))

        assertEquals(Status.UNPROCESSABLE_ENTITY, response.status)
        assertTrue(response.bodyString().contains("\"code\":\"UNSUPPORTED_FEE_POLICY\""))
    }

    @Test
    fun `a different payload for an existing transaction returns 409 TRANSACTION_CONFLICT`() {
        fees.nextSubmit = SubmitResult.Conflict("txn_001")

        val response = handler(post(sampleBody))

        assertEquals(Status.CONFLICT, response.status)
        assertTrue(response.bodyString().contains("\"code\":\"TRANSACTION_CONFLICT\""))
    }

    @Test
    fun `a permanent provider decline returns 422 FEE_CHARGE_DECLINED`() {
        fees.nextSubmit = SubmitResult.Declined(view(WorkflowStatus.FAILED, failureCode = "FEE_CHARGE_DECLINED"))

        val response = handler(post(sampleBody))

        assertEquals(Status.UNPROCESSABLE_ENTITY, response.status)
        assertTrue(response.bodyString().contains("\"code\":\"FEE_CHARGE_DECLINED\""))
    }

    @Test
    fun `a still-running workflow returns 202 with a status URL`() {
        fees.nextSubmit = SubmitResult.Pending(view(WorkflowStatus.CHARGING))

        val response = handler(post(sampleBody))

        assertEquals(Status.ACCEPTED, response.status)
        assertEquals(
            """{"transaction_id":"txn_001","state":"CHARGING","status_url":"/transaction/txn_001/fee"}""",
            response.bodyString(),
        )
    }

    @Test
    fun `an Idempotency-Key that differs from transaction_id is rejected`() {
        val response = handler(post(sampleBody, idempotencyKey = "txn_999"))

        assertEquals(Status.BAD_REQUEST, response.status)
        assertTrue(response.bodyString().contains("\"code\":\"IDEMPOTENCY_KEY_MISMATCH\""))
    }

    @Test
    fun `an unreachable workflow engine returns 503 WORKFLOW_UNAVAILABLE`() {
        fees.submitError = WorkflowUnavailableException("ingress down")

        val response = handler(post(sampleBody))

        assertEquals(Status.SERVICE_UNAVAILABLE, response.status)
        assertTrue(response.bodyString().contains("\"code\":\"WORKFLOW_UNAVAILABLE\""))
    }

    @Test
    fun `GET while the workflow engine is unreachable returns 503 WORKFLOW_UNAVAILABLE`() {
        fees.statusError = WorkflowUnavailableException("ingress down")

        val response = handler(Request(Method.GET, "/transaction/txn_001/fee"))

        assertEquals(Status.SERVICE_UNAVAILABLE, response.status)
        assertTrue(response.bodyString().contains("\"code\":\"WORKFLOW_UNAVAILABLE\""))
    }

    @Test
    fun `GET of an unknown transaction returns 404 FEE_NOT_FOUND`() {
        val response = handler(Request(Method.GET, "/transaction/txn_404/fee"))

        assertEquals(Status.NOT_FOUND, response.status)
        assertTrue(response.bodyString().contains("\"code\":\"FEE_NOT_FOUND\""))
    }

    @Test
    fun `GET of a recorded fee returns the status and record with a canonical UTC timestamp`() {
        val charge = ChargeReceipt(
            chargeId = "chg_1",
            idempotencyKey = "fee:txn_001:mobile-top-up-fiat-v1",
            status = ChargeStatus.CHARGED,
            processedAt = Instant.parse("2026-12-04T10:00:00Z"),
        )
        fees.statusResult = view(WorkflowStatus.RECORDED, charge = charge)

        val response = handler(Request(Method.GET, "/transaction/txn_001/fee"))

        assertEquals(Status.OK, response.status)
        val body = response.bodyString()
        assertTrue(body.contains("\"status\":\"RECORDED\""), body)
        assertTrue(body.contains("\"created_at\":\"2023-08-30T15:42:17.610059Z\""), body)
        assertTrue(body.contains("\"fee\":1.5"), body)
        assertTrue(body.contains("\"chg_1\""), body)
    }

    private class FakeFeeSubmission : FeeSubmission {
        var nextSubmit: SubmitResult? = null
        var statusResult: FeeView? = null
        var lastTransaction: Transaction? = null
        var submitError: RuntimeException? = null
        var statusError: RuntimeException? = null

        override fun submit(transaction: Transaction, fingerprint: String): SubmitResult {
            submitError?.let { throw it }
            lastTransaction = transaction
            return nextSubmit ?: error("no scripted submit result")
        }

        override fun status(transactionId: String): FeeView? {
            statusError?.let { throw it }
            return statusResult
        }
    }

    @Test
    fun `a blank transaction ID returns 400 INVALID_REQUEST instead of a server error`() {
        val response = handler(post(sampleBody.replace("txn_001", "")))

        assertEquals(Status.BAD_REQUEST, response.status)
        assertTrue(response.bodyString().contains("\"code\":\"INVALID_REQUEST\""), response.bodyString())
    }

    @Test
    fun `a transaction ID that would corrupt the workflow path returns 400`() {
        val response = handler(post(sampleBody.replace("txn_001", "a/b")))

        assertEquals(Status.BAD_REQUEST, response.status)
        assertTrue(response.bodyString().contains("\"code\":\"INVALID_REQUEST\""), response.bodyString())
    }

    @Test
    fun `an oversized body is rejected before it is parsed`() {
        val response = handler(post(sampleBody + " ".repeat(20_000)))

        assertEquals(Status.BAD_REQUEST, response.status)
        assertTrue(response.bodyString().contains("\"code\":\"INVALID_REQUEST\""), response.bodyString())
    }

    @Test
    fun `GET with a transaction ID outside the allowed characters is not found`() {
        val response = handler(Request(Method.GET, "/transaction/bad\$id/fee"))

        assertEquals(Status.NOT_FOUND, response.status)
    }

    @Test
    fun `GET reports recorded_at from the persisted record, not the last update`() {
        fees.statusResult = FeeView(
            transaction = transaction,
            fingerprint = "fp",
            status = WorkflowStatus.RECORDED,
            fee = calculation,
            charge = null,
            failureCode = null,
            updatedAt = Instant.parse("2026-12-04T10:00:05Z"),
            recordedAt = Instant.parse("2026-12-04T10:00:00Z"),
        )

        val body = handler(Request(Method.GET, "/transaction/txn_001/fee")).bodyString()

        assertTrue(body.contains("\"recorded_at\":\"2026-12-04T10:00:00Z\""), body)
    }

    @Test
    fun `an endless body is refused after reading no more than the byte limit`() {
        val endless = object : java.io.InputStream() {
            var consumed = 0L
            override fun read(): Int {
                consumed++
                return 'a'.code
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                consumed += len
                java.util.Arrays.fill(b, off, off + len, 'a'.code.toByte())
                return len
            }
        }

        val response = handler(
            Request(Method.POST, "/transaction/fee")
                .header("Content-Type", "application/json")
                .body(org.http4k.core.Body(endless)),
        )

        assertEquals(Status.BAD_REQUEST, response.status)
        assertTrue(endless.consumed <= 8 * 1024 + 1, "read ${endless.consumed} bytes")
    }

    @Test
    fun `GET not-found reports the request path as instance, not the submit path`() {
        val response = handler(Request(Method.GET, "/transaction/txn_404/fee"))

        assertTrue(response.bodyString().contains("\"instance\":\"/transaction/txn_404/fee\""), response.bodyString())
    }

    @Test
    fun `a body that is not a fee request object returns 400 INVALID_REQUEST`() {
        for (body in listOf("[]", "\"text\"", sampleBody.replace("\"amount\":1000,", ""))) {
            val response = handler(post(body))

            assertEquals(Status.BAD_REQUEST, response.status, body)
            assertTrue(response.bodyString().contains("\"code\":\"INVALID_REQUEST\""), response.bodyString())
        }
    }
}
