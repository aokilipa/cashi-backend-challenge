package com.example.fees.workflow

import dev.restate.sdk.kotlin.Restate
import dev.restate.sdk.kotlin.state
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/** Deterministic time for handler code: Restate journals the value, so replay returns the same instant. */
@OptIn(ExperimentalTime::class)
suspend fun restateNow(): java.time.Instant {
    val now = Clock.Restate.now()
    return java.time.Instant.ofEpochSecond(now.epochSeconds, now.nanosecondsOfSecond.toLong())
}
