package com.avatcado.kotlin

import java.net.URI
import kotlin.time.Duration

/** A single attempt containing credentials. Implementations must not log it or follow redirects. */
public class HttpRequest
internal constructor(
    public val method: String,
    public val uri: URI,
    public val headers: Map<String, String>,
    public val body: ByteArray,
    public val timeout: Duration,
) : RedactedValue()

/** Raw response for an injected [Transport]. JSON text is encoded as UTF-8. */
public class HttpResponse(
    public val status: Int,
    public val body: ByteArray,
    public val headers: Map<String, String> = emptyMap(),
) : RedactedValue() {
    public constructor(
        status: Int,
        body: String,
        headers: Map<String, String> = emptyMap(),
    ) : this(status, body.encodeToByteArray(), headers)
}

/**
 * Implement one cancellable exchange. Return HTTP errors as responses. Let the SDK handle
 * authentication, retry decisions and overall time limits.
 */
public fun interface Transport {
    public suspend fun send(request: HttpRequest): HttpResponse
}

/** Observation after an attempt. Do not put request IDs in metric labels. */
public data class Attempt(
    val operation: String,
    val number: Int,
    val status: Int,
    val code: String?,
    val requestId: String?,
    val elapsed: Duration,
    val willRetry: Boolean,
) : RedactedValue()
