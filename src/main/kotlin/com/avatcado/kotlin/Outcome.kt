package com.avatcado.kotlin

import java.time.Instant
import kotlin.time.Duration

/**
 * Default string rendering never prints response bodies, endpoint URLs, credentials or customer
 * data.
 */
public abstract class RedactedValue protected constructor() {
    final override fun toString(): String = "${javaClass.simpleName}(redacted)"
}

/** HTTP limits can be absent, for example on a test validation. */
public data class RateLimit(
    val limit: Int? = null,
    val remaining: Int? = null,
    val reset: Instant? = null,
    val burstLimit: Int? = null,
    val burstRemaining: Int? = null,
    val retryAfter: Duration? = null,
)

/** The HTTP trace ID differs from an accepted job ID. */
public sealed interface Metadata {
    public val requestId: String
}

/** A returned negative registry answer is a [Success]. Cancellation is never a [Failure]. */
public sealed class Outcome<out T, out M : Metadata> : RedactedValue() {
    public data class Success<out T, out M : Metadata>(
        val data: T,
        val meta: M,
        val status: Int,
        val rateLimit: RateLimit,
    ) : Outcome<T, M>()

    public data class Failure(val error: AvatcadoError) : Outcome<Nothing, Nothing>()

    /** Use when a surrounding error boundary already handles [AvatcadoException]. */
    public fun getOrThrow(): Success<T, M> =
        when (this) {
            is Success -> this
            is Failure -> throw AvatcadoException(error)
        }
}

/** An input field and a description of its validation issue. Keep both out of logs. */
public data class FieldIssue(val field: String, val message: String) : RedactedValue()

/** Details from the structured error envelope. [status] is zero for a local transport failure. */
public data class ErrorInfo(
    val code: String,
    val status: Int,
    val requestId: String?,
    val retryable: Boolean,
    val rateLimit: RateLimit,
    val message: String? = null,
    val docsUrl: String? = null,
    val issues: List<FieldIssue> = emptyList(),
    val vatNumber: String? = null,
    val requesterVatNumber: String? = null,
    val eoriNumber: String? = null,
    val validationId: String? = null,
    val plan: String? = null,
    val limit: Int? = null,
    val resetsAt: Instant? = null,
    val upgradeUrl: String? = null,
) : RedactedValue()

/** Match the failure category or inspect [code]. Treat [info] as sensitive. */
public sealed class AvatcadoError(public val info: ErrorInfo) : RedactedValue() {
    public val code: String
        get() = info.code

    public val status: Int
        get() = info.status

    public val requestId: String?
        get() = info.requestId

    public val rateLimit: RateLimit
        get() = info.rateLimit

    public val retryable: Boolean
        get() = info.retryable

    public class InvalidInput(info: ErrorInfo) : AvatcadoError(info)

    public class Unauthorized(info: ErrorInfo) : AvatcadoError(info)

    public class Forbidden(info: ErrorInfo) : AvatcadoError(info)

    public class NotFound(info: ErrorInfo) : AvatcadoError(info)

    public class RateLimited(info: ErrorInfo) : AvatcadoError(info)

    public class Unavailable(info: ErrorInfo) : AvatcadoError(info)

    public class Network(info: ErrorInfo) : AvatcadoError(info)

    public class Timeout(info: ErrorInfo) : AvatcadoError(info)

    public class InvalidResponse(info: ErrorInfo) : AvatcadoError(info)

    public class Other(info: ErrorInfo) : AvatcadoError(info)
}

/** A safe exception wrapper for [Outcome.getOrThrow]. Inspect [error] for structured details. */
public class AvatcadoException(public val error: AvatcadoError) :
    RuntimeException("Avatcado request failed (status ${error.status})")
