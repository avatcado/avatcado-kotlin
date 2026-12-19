package com.avatcado.kotlin

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

internal class ReliabilityTest {
    private val tooFast =
        HttpResponse(
            429,
            """{"error":{"code":"burst_limit_exceeded","message":"wait"},"meta":{"request_id":"trace"}}""",
            mapOf("Retry-After" to "1", "X-Burst-Limit" to "20", "X-Burst-Remaining" to "0"),
        )

    @Test
    fun `cancel the actual HTTP request without waiting for its timeout`() = runBlocking {
        withTimeout(8_000) {
            ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { listener ->
                listener.soTimeout = 5_000
                val received = CompletableDeferred<Unit>()
                val stopped =
                    async(Dispatchers.IO) {
                        listener.accept().use { socket ->
                            socket.soTimeout = 4_000
                            val input = socket.getInputStream().bufferedReader()
                            assertEquals(
                                "GET /v1/validate?vat_number=DE111111111 HTTP/1.1",
                                input.readLine(),
                            )
                            while (input.readLine().isNotEmpty()) {
                                // Read to the HTTP header terminator. Leave the response pending.
                            }
                            received.complete(Unit)
                            try {
                                input.read() == -1
                            } catch (_: SocketException) {
                                true
                            }
                        }
                    }
                val client = Avatcado(key, baseUrl = "http://127.0.0.1:${listener.localPort}")
                val task = launch { client.vat.validate("DE111111111") }
                received.await()
                task.cancelAndJoin()
                assertTrue(task.isCancelled)
                assertTrue(stopped.await())
            }
        }
    }

    @Test
    fun `cancellation during Retry-After stops the scheduled second attempt`() = runBlocking {
        withTimeout(4_000) {
            val attempts = AtomicInteger()
            val retrying = CompletableDeferred<Unit>()
            val client =
                Avatcado(
                    key,
                    maxRetries = 2,
                    transport =
                        Transport {
                            attempts.incrementAndGet()
                            tooFast
                        },
                    onAttempt = { if (it.willRetry) retrying.complete(Unit) },
                )
            val task = launch { client.vat.validate("DE111111111") }
            retrying.await()
            delay(50)
            task.cancelAndJoin()
            delay(1_100)
            assertEquals(1, attempts.get())
            assertTrue(task.isCancelled)
        }
    }

    @Test
    fun `safe retries carry one trace and sanitized observations`() = runBlocking {
        val sent = ConcurrentLinkedQueue<HttpRequest>()
        val trace = ConcurrentLinkedQueue<Attempt>()
        val client =
            Avatcado(
                key,
                maxRetries = 1,
                transport =
                    Transport {
                        sent.add(it)
                        if (sent.size == 1) throw IOException("secret $key")
                        HttpResponse(200, negative)
                    },
                onAttempt = { trace.add(it) },
            )
        assertFalse(client.vat.validate("DE000000000", requestId = "trace").getOrThrow().data.valid)
        assertEquals(listOf("trace", "trace"), sent.map { it.headers["x-request-id"] })
        assertEquals(listOf(true, false), trace.map { it.willRetry })
        assertEquals(listOf(1, 2), trace.map { it.number })
        assertFalse(trace.toString().contains("trace"))
    }

    @Test
    fun `the total budget bounds transport time and Retry-After`() = runBlocking {
        withTimeout(3_000) {
            val attempts = AtomicInteger()
            val client =
                Avatcado(
                    key,
                    timeout = 2.seconds,
                    totalTimeout = 150.milliseconds,
                    maxRetries = 2,
                    transport =
                        Transport {
                            attempts.incrementAndGet()
                            tooFast
                        },
                )
            val rate = assertIs<Outcome.Failure>(client.vat.validate("DE000000000")).error
            assertIs<AvatcadoError.RateLimited>(rate)
            assertEquals(1.seconds, rate.rateLimit.retryAfter)
            assertEquals(20, rate.rateLimit.burstLimit)
            assertEquals(0, rate.rateLimit.burstRemaining)
            assertEquals(1, attempts.get())

            val interrupted = CompletableDeferred<Unit>()
            val slow =
                Avatcado(
                    key,
                    timeout = 2.seconds,
                    totalTimeout = 160.milliseconds,
                    transport =
                        Transport {
                            try {
                                awaitCancellation()
                            } finally {
                                interrupted.complete(Unit)
                            }
                        },
                )
            val result = assertIs<Outcome.Failure>(slow.vat.validate("DE000000000"))
            assertIs<AvatcadoError.Timeout>(result.error)
            assertNotNull(result.error.requestId)
            interrupted.await()
        }
    }

    @Test
    fun `ambiguous submissions and webhook actions are never retried`() = runBlocking {
        val sent = AtomicInteger()
        val client =
            Avatcado(
                key,
                maxRetries = 3,
                transport =
                    Transport {
                        sent.incrementAndGet()
                        throw IOException("private DE123 $key")
                    },
            )
        val results =
            listOf(
                client.vat.submit("DE111111111"),
                client.vat.submitBatch(listOf("DE111111111")),
                client.webhooks.test(),
                client.webhooks.replay("00000000-0000-4000-8000-000000000001"),
            )
        assertEquals(results.size, sent.get())
        for (result in results) {
            val error = assertIs<Outcome.Failure>(result).error
            assertIs<AvatcadoError.Network>(error)
            assertFalse(error.retryable)
            val thrown = assertFailsWith<AvatcadoException> { result.getOrThrow() }
            assertFalse(thrown.stackTraceToString().contains(key))
            assertFalse(thrown.stackTraceToString().contains("DE123"))
        }
    }

    @Test
    fun `malformed responses and wrong field types never become negative results`() = runBlocking {
        for (body in
            listOf(
                "not JSON",
                "{}",
                negative.replace("false", "\"false\""),
                negative.replace("2026-01-15T12:00:00.000Z", "bad timestamp"),
                negative.replace("\"company\":null,", ""),
                negative.replace("\"cached\":false", "\"cached\":null"),
            )) {
            val sdk = Avatcado(key, transport = Transport { HttpResponse(200, body) })
            val result =
                assertIs<Outcome.Failure>(sdk.vat.validate("DE000000000", requestId = "trace"))
            assertIs<AvatcadoError.InvalidResponse>(result.error)
            assertEquals("trace", result.error.requestId)
        }
    }

    @Test
    fun `unsafe endpoints and invalid inputs fail before transport`() = runBlocking {
        var sent = false
        val transport = Transport {
            sent = true
            HttpResponse(200, negative)
        }
        for (url in
            listOf(
                "https://external.example.test",
                "http://api.avatcado.com",
                "http://127.0.0.1:8888/wrong",
            )) {
            assertFailsWith<IllegalArgumentException> {
                Avatcado(key, baseUrl = url, transport = transport).rates.list()
            }
        }
        val sdk = Avatcado(key, transport = transport)
        assertFailsWith<IllegalArgumentException> {
            sdk.rates.get("NL", requestId = "invalid\nheader")
        }
        assertFailsWith<IllegalArgumentException> { sdk.webhooks.listDeliveries(limit = 51) }
        assertFailsWith<IllegalArgumentException> { sdk.webhooks.replay("not-an-id") }
        assertFalse(sent)
    }
}
