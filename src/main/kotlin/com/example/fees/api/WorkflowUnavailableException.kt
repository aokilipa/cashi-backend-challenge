package com.example.fees.api

/** Restate ingress could not accept or answer the request. The caller may retry; no charge was started by this call. */
class WorkflowUnavailableException(message: String, cause: Throwable? = null) : RuntimeException(message, cause)
