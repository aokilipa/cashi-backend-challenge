package com.example.fees.domain

/** A step's result: its value, or the failure that ends the pipeline. */
sealed interface Outcome<out T, out E> {
    data class Ok<T>(val value: T) : Outcome<T, Nothing>
    data class Fail<E>(val error: E) : Outcome<Nothing, E>
}

/** Unwraps the value, or returns the failure from the enclosing function. */
inline fun <T, E> Outcome<T, E>.getOrReturn(onFail: (E) -> Nothing): T = when (this) {
    is Outcome.Ok -> value
    is Outcome.Fail -> onFail(error)
}

inline fun <T, E, F> Outcome<T, E>.mapError(transform: (E) -> F): Outcome<T, F> = when (this) {
    is Outcome.Ok -> this
    is Outcome.Fail -> Outcome.Fail(transform(error))
}

/** For callers that already know the input is valid, such as fixtures and rendering known assets. */
fun <T, E : Throwable> Outcome<T, E>.getOrThrow(): T = when (this) {
    is Outcome.Ok -> value
    is Outcome.Fail -> throw error
}
