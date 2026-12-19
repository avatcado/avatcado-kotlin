package com.avatcado.kotlin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

internal const val key = "avat_test_local_only"

internal val negative =
    """
    {"data":{"valid":false,"vat_number":"DE000000000","country_code":"DE","company":null,
    "requested_at":"2026-01-15T12:00:00.000Z","future_field":"new"},
    "meta":{"request_id":"trace","request_duration_ms":2,"mode":"test","source":"test",
    "source_status":"live","cached":false,"stale":false}}
    """
        .trimIndent()

internal class ValidationTest {
    @Test
    fun `completed negative is a result and unknown fields are harmless`() = runBlocking {
        val client =
            Avatcado(
                apiKey = key,
                transport =
                    Transport { request ->
                        assertEquals("GET", request.method)
                        assertEquals("vat_number=DE000000000", request.uri.rawQuery)
                        assertEquals("trace", request.headers["x-request-id"])
                        assertEquals("Bearer $key", request.headers["authorization"])
                        assertFalse(request.toString().contains(key))
                        HttpResponse(200, negative)
                    },
            )
        val result = client.vat.validate("DE000000000", requestId = "trace").getOrThrow()
        assertFalse(result.data.valid)
        assertNull(result.data.company)
        assertNull(result.data.consultationNumber)
        assertEquals(SourceStatus.Live, result.meta.sourceStatus)
        assertFalse(result.meta.cached)
        assertFalse(result.toString().contains("DE000000000"))
    }

    @Test
    fun `bad input and outages remain separate`() = runBlocking {
        for ((status, code) in listOf(422 to "invalid_vat_format", 503 to "upstream_unavailable")) {
            val client =
                Avatcado(
                    key,
                    transport =
                        Transport {
                            HttpResponse(
                                status,
                                """{"error":{"code":"$code","message":"customer DE123","vat_number":"DE123"},"meta":{"request_id":"trace"}}""",
                            )
                        },
                )
            val failure = assertIs<Outcome.Failure>(client.vat.validate("DE123"))
            if (status == 422) assertIs<AvatcadoError.InvalidInput>(failure.error)
            else assertIs<AvatcadoError.Unavailable>(failure.error)
            assertEquals(code, failure.error.code)
            assertEquals("trace", failure.error.requestId)
            assertFalse(failure.toString().contains("DE123"))
        }
    }

    @Test
    fun `cancellation propagates to a suspended transport`() = runBlocking {
        withTimeout(3_000) {
            val started = CompletableDeferred<Unit>()
            val stopped = CompletableDeferred<Unit>()
            val client =
                Avatcado(
                    key,
                    transport =
                        Transport {
                            started.complete(Unit)
                            try {
                                awaitCancellation()
                            } finally {
                                stopped.complete(Unit)
                            }
                        },
                )
            val job = launch { client.vat.validate("DE111111111") }
            started.await()
            job.cancelAndJoin()
            assertTrue(job.isCancelled)
            stopped.await()
        }
    }
}
