package com.example.fees.domain

/** A terminal, non-retryable problem with a fee request. [code] is the stable machine code from the API contract. */
class FeeValidationException(val code: String, message: String) : RuntimeException(message)
