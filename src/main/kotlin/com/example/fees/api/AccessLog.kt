package com.example.fees.api

import org.http4k.core.Filter
import org.slf4j.LoggerFactory

/**
 * One line per request: method, path, status and duration. Bodies and headers are never logged.
 * A request that throws is logged with status 500 and the exception still propagates.
 */
object AccessLog {
    private val log = LoggerFactory.getLogger("fee.http")

    fun filter(): Filter = Filter { next ->
        { request ->
            val started = System.nanoTime()
            var status = 500
            try {
                next(request).also { status = it.status.code }
            } finally {
                log.info("http.request method={} path={} status={} duration_ms={}", request.method, request.uri.path, status, (System.nanoTime() - started) / 1_000_000)
            }
        }
    }
}
