package com.avatcado.kotlin

import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

internal class ResponseTest {
    private val job = "00000000-0000-4000-8000-000000000001"
    private val number = "DE000000000"
    private val meta = """{"request_id":"trace","request_duration_ms":2}"""

    private fun reply(body: String, status: Int = 200) =
        Avatcado(key, transport = Transport { HttpResponse(status, body) })

    private fun malformed(result: Outcome<*, *>, status: Int = 200) {
        val error = assertIs<AvatcadoError.InvalidResponse>(assertIs<Outcome.Failure>(result).error)
        assertEquals(status, error.status)
        assertEquals("trace", error.requestId)
        assertFalse(error.retryable)
    }

    @Test
    fun `adapter cancellation leaves the caller active and never retries`() = runBlocking {
        val calls = AtomicInteger()
        val sdk =
            Avatcado(
                key,
                maxRetries = 1,
                transport =
                    Transport {
                        if (calls.incrementAndGet() == 1)
                            throw CancellationException("private $key")
                        HttpResponse(200, negative)
                    },
            )
        val error = assertFailsWith<CancellationException> { sdk.vat.validate(number) }
        assertFalse(error.stackTraceToString().contains(key))
        assertEquals(1, calls.get())
        currentCoroutineContext().ensureActive()
        assertFalse(sdk.vat.validate(number).getOrThrow().data.valid)
    }

    @Test
    fun `self cancelled exchange cannot retry even if it returns a response`() = runBlocking {
        val calls = AtomicInteger()
        val sdk =
            Avatcado(
                key,
                maxRetries = 1,
                transport =
                    Transport {
                        if (calls.incrementAndGet() == 1)
                            currentCoroutineContext().cancel(CancellationException("private $key"))
                        HttpResponse(200, negative)
                    },
            )
        val error = assertFailsWith<CancellationException> { sdk.vat.validate(number) }
        assertFalse(error.stackTraceToString().contains(key))
        assertEquals(1, calls.get())
        currentCoroutineContext().ensureActive()
    }

    @Test
    fun `observer exceptions cannot strand a successful write`() = runBlocking {
        val calls = AtomicInteger()
        val sdk =
            Avatcado(
                key,
                transport =
                    Transport {
                        calls.incrementAndGet()
                        HttpResponse(200, """{"data":{"deleted":true},"meta":$meta}""")
                    },
                onAttempt = { throw IOException("private $key") },
            )
        val result = withTimeout(2_000) { sdk.webhooks.deleteConfig() }
        assertTrue(result.getOrThrow().data.deleted)
        assertEquals(1, calls.get())
    }

    @Test
    fun `malformed or misleading error fields preserve HTTP context`() = runBlocking {
        for (extra in
            listOf(
                """"docs_url":"https://docs.avatcado.com/errors/other","upgrade_url":"https://avatcado.com@invalid.example/dashboard/billing"""",
                """"limit":"unknown","details":null""",
            )) {
            val body =
                """{"error":{"code":"timeout","message":"private $key",$extra},"meta":$meta}"""
            val error = assertIs<Outcome.Failure>(reply(body, 401).vat.validate(number)).error
            assertIs<AvatcadoError.Unauthorized>(error)
            assertEquals(401, error.status)
            assertEquals("trace", error.requestId)
            assertFalse(error.toString().contains(key))
            assertNull(error.info.docsUrl)
            assertNull(error.info.upgradeUrl)
        }
        val docs = "https://docs.avatcado.com/errors/tier_insufficient"
        for (billing in
            listOf(
                "https://avatcado.com/dashboard/billing",
                "https://www.avatcado.com/dashboard/billing",
            )) {
            val body =
                """{"error":{"code":"tier_insufficient","docs_url":"$docs","upgrade_url":"$billing"},"meta":$meta}"""
            val error = assertIs<Outcome.Failure>(reply(body, 403).vat.validate(number)).error
            assertEquals(docs, error.info.docsUrl)
            assertEquals(billing, error.info.upgradeUrl)
        }
    }

    @Test
    fun `unreliable provenance is never a completed registration`() = runBlocking {
        for ((key, value) in
            listOf(
                "source" to "\"  \"",
                "cached" to "true",
                "stale" to "true",
                "source_status" to "\"cached\"",
                "source_status" to "\" \"",
                "request_duration_ms" to "-1",
                "mode" to "\"unknown\"",
            )) {
            val body = negative.replace(Regex(""""$key":[^,}]+"""), """"$key":$value""")
            malformed(reply(body).vat.validate(number))
        }
        val fallback = negative.replace("vat_number", "eori_number").replace("live", "fallback")
        malformed(reply(fallback).eori.validate(number))
        malformed(reply(negative.replace("DE000000000", "")).vat.validate(number))
        malformed(
            reply(negative.replace("\"country_code\":\"DE\"", "\"country_code\":\"?\""))
                .vat
                .validate(number)
        )
    }

    @Test
    fun `completed and queued batches must account for submitted duplicates`() = runBlocking {
        val values = listOf(number, number)
        val batch =
            """{"data":{"results":[$negative],"summary":{"total":1,"succeeded":1,"failed":0}},"meta":$meta}"""
        malformed(reply(batch).vat.validateBatch(values))
        val queued =
            """{"data":{"batch_id":"$job","status":"pending","total":1,"accepted":1,"rejected":[]},"meta":$meta}"""
        malformed(reply(queued, 202).vat.submitBatch(values), 202)
        for (body in listOf(queued.replace("pending", "done"), queued.replace(job, "short"))) {
            malformed(reply(body, 202).vat.submitBatch(listOf(number)), 202)
        }
        val submission =
            """{"data":{"request_id":"$job","status":"pending","vat_number":"$number"},"meta":$meta}"""
        malformed(reply(submission.replace(job, "short"), 202).vat.submit(number), 202)
        malformed(reply(submission.replace("pending", "done"), 202).vat.submit(number), 202)
    }

    @Test
    fun `webhook operations and rates require coherent evidence`() = runBlocking {
        fun sdk(data: String) = reply("""{"data":$data,"meta":$meta}""")
        malformed(sdk("""{"deleted":false}""").webhooks.deleteConfig())
        malformed(sdk("""{"has_more":true,"deliveries":[]}""").webhooks.listDeliveries())
        malformed(sdk("""{"success":false,"status_code":701,"duration_ms":0}""").webhooks.test())
        malformed(sdk("""{"success":false,"status_code":null,"duration_ms":-1}""").webhooks.test())
        malformed(reply("""{"data":[],"meta":{"request_id":"trace","count":1}}""").rates.list())
        val config =
            """{"enabled":true,"url":"https://example.test/receive","signing_secret":"example-key","created_at":"$now"}"""
        for (body in
            listOf(config.replace("https:", "http:"), config.replace("example-key", " "))) {
            malformed(sdk(body).webhooks.getConfig())
        }
        val row =
            """{"id":"$job","event_type":"test","url":"https://example.test/receive","response_status":200,"duration_ms":0,"success":true,"attempt_number":1,"created_at":"$now"}"""
        for (value in
            listOf(
                row.replace(job, "short"),
                row.replace("number\":1", "number\":0"),
                row.replace("status\":200", "status\":7"),
            )) {
            malformed(sdk("""{"has_more":true,"deliveries":[$value]}""").webhooks.listDeliveries())
        }
    }
}
