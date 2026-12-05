package com.example.fees.api

import org.http4k.core.Method
import org.http4k.core.Request
import org.http4k.core.Response
import org.http4k.core.Status
import org.http4k.core.then
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AccessLogTest {

    @Test
    fun `the filter passes the response through unchanged`() {
        val handler = AccessLog.filter().then { Response(Status.ACCEPTED).body("kept") }

        val response = handler(Request(Method.POST, "/transaction/fee"))

        assertEquals(Status.ACCEPTED, response.status)
        assertEquals("kept", response.bodyString())
    }

    @Test
    fun `an exception still propagates so the server can answer 500`() {
        val handler = AccessLog.filter().then { error("boom") }

        assertFailsWith<IllegalStateException> { handler(Request(Method.GET, "/transaction/txn_001/fee")) }
    }
}
