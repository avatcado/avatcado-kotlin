package com.avatcado.kotlin.testing

import com.avatcado.core.WireJson
import com.avatcado.kotlin.HttpRequest
import com.avatcado.kotlin.HttpResponse
import com.avatcado.kotlin.Transport
import java.util.concurrent.atomic.AtomicInteger

/**
 * Deterministic FIFO transport for offline app tests. Make a separate instance per test. Only the
 * number of calls is retained. An unexpected call fails locally and is counted. Use
 * [assertSatisfied] after all jobs finish, even if your application handles network errors.
 */
public class MockTransport(vararg replies: HttpResponse) : Transport {
    private val responses = replies.map {
        HttpResponse(it.status, it.body.copyOf(), it.headers.toMap())
    }
    private val calls = AtomicInteger()

    public val callCount: Int
        get() = calls.get()

    override suspend fun send(request: HttpRequest): HttpResponse =
        checkNotNull(responses.getOrNull(calls.getAndIncrement())) { "Unexpected offline request" }

    /** Fail the test for both unconsumed replies and extra attempts. */
    public fun assertSatisfied() {
        check(callCount == responses.size) {
            "Expected ${responses.size} attempts, observed $callCount"
        }
    }

    public companion object {
        /** A deterministic single validation with no company or consultation number. */
        public fun vat(
            vatNumber: String,
            valid: Boolean,
            countryCode: String = vatNumber.take(2),
        ): HttpResponse =
            HttpResponse(
                200,
                WireJson.write(
                    mapOf(
                        "data" to
                            mapOf(
                                "valid" to valid,
                                "vat_number" to vatNumber,
                                "country_code" to countryCode,
                                "company" to null,
                                "requested_at" to "2026-01-15T12:00:00Z",
                            ),
                        "meta" to
                            mapOf(
                                "request_id" to "offline-check",
                                "request_duration_ms" to 0,
                                "source" to "test",
                                "source_status" to "live",
                                "cached" to false,
                                "stale" to false,
                                "mode" to "test",
                            ),
                    )
                ),
            )

        /**
         * An error envelope. For rate limit headers or custom fields, supply an [HttpResponse]
         * directly.
         */
        public fun failure(status: Int, code: String): HttpResponse =
            HttpResponse(
                status,
                WireJson.write(
                    mapOf(
                        "error" to mapOf("code" to code, "message" to "Offline test"),
                        "meta" to mapOf("request_id" to "offline-error"),
                    )
                ),
            )
    }
}
