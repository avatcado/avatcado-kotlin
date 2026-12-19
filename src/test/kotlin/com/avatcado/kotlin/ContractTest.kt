package com.avatcado.kotlin

import com.avatcado.core.WireJson
import com.avatcado.gateway.GatewayCheck
import java.io.File
import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory

internal val corpus = WireJson.readObject(File("tests/fixtures/contract-v1.json").readBytes())
internal val examples = corpus.rows("cases")
internal val now = Instant.parse("2026-01-15T12:00:00Z")
internal val secret = corpus.text("webhook_secret")

internal fun Json.strings(): Map<String, String> = mapValues { (_, value) -> value as String }

internal class ContractTest {
    @Test
    fun `fixture has all operations and every event kind`() {
        assertEquals(53, examples.size)
        assertEquals(examples.size, examples.map { it.text("id") }.distinct().size)
        assertEquals(14, examples.map { it.text("operation") }.distinct().size)
        assertEquals(
            setOf("test", "validation.completed", "validation.failed", "batch.completed"),
            examples
                .filter { "callbacks" in it }
                .flatMap { it.rows("callbacks") }
                .map { it.child("headers").text("x-avatcado-event") }
                .toSet(),
        )
    }

    @TestFactory
    fun `canonical requests and responses`(): List<DynamicTest> = examples.map { sample ->
        DynamicTest.dynamicTest(sample.text("id")) {
            runBlocking {
                val request = sample.child("request")
                val response = sample.child("response")
                val expected = response.child("body")
                val sent = ConcurrentLinkedQueue<HttpRequest>()
                val api =
                    Avatcado(
                        key,
                        transport =
                            Transport {
                                sent.add(it)
                                HttpResponse(
                                    response.integer("status"),
                                    WireJson.write(expected),
                                    response.child("headers").strings(),
                                )
                            },
                    )
                val result = GatewayCheck.invoke(api, sample)
                GatewayCheck.compareResponse(sample, result)
                val actual = sent.single()
                assertEquals(request.text("method"), actual.method)
                assertEquals(
                    "https://api.avatcado.com" + request.text("path"),
                    actual.uri.toString(),
                )
                for ((name, value) in request.child("headers")) assertEquals(
                    value,
                    actual.headers[name],
                )
                assertEquals("Bearer $key", actual.headers["authorization"])
                assertTrue(actual.headers.getValue("user-agent").startsWith("avatcado-kotlin/"))
                if ("body" in request)
                    assertEquals(request["body"], WireJson.readObject(actual.body))
                else assertTrue(actual.body.isEmpty())
                val trace = expected.child("meta").text("request_id")
                when (result) {
                    is Outcome.Failure -> {
                        assertEquals(response.integer("status"), result.error.status)
                        assertEquals(expected.child("error").text("code"), result.error.code)
                        assertEquals(trace, result.error.requestId)
                        assertEquals(expected.child("error")["limit"], result.error.info.limit)
                    }
                    is Outcome.Success -> {
                        assertTrue("data" in expected)
                        assertEquals(response.integer("status"), result.status)
                        assertEquals(trace, result.meta.requestId)
                        assertTyped(sample.text("id"), result)
                        if ("callbacks" in sample)
                            sample.rows("callbacks").forEach { callback ->
                                val event =
                                    WebhookVerifier.verify(
                                        callback.text("body").encodeToByteArray(),
                                        callback.child("headers").strings(),
                                        secret,
                                        now,
                                    )
                                when (event) {
                                    is WebhookEvent.ValidationCompleted -> {
                                        assertEquals(
                                            (result.data as Submission).requestId,
                                            event.requestId,
                                        )
                                        assertTrue(event.data.valid)
                                    }
                                    is WebhookEvent.ValidationFailed -> {
                                        assertEquals(
                                            (result.data as Submission).requestId,
                                            event.requestId,
                                        )
                                        assertEquals(
                                            "upstream_member_state_unavailable",
                                            event.error.code,
                                        )
                                        assertNull(event.requesterVatNumber)
                                    }
                                    is WebhookEvent.BatchCompleted -> {
                                        assertEquals(
                                            (result.data as BatchSubmission).batchId,
                                            event.batchId,
                                        )
                                        assertEquals(BatchSummary(2, 1, 1), event.batch.summary)
                                        assertIs<BatchItem.Checked>(event.batch.results[0])
                                        assertIs<BatchItem.Failed>(event.batch.results[1])
                                    }
                                    is WebhookEvent.Test -> assertTrue(event.message.isNotBlank())
                                    is WebhookEvent.Unknown -> error("Unrecognized fixture event")
                                }
                            }
                    }
                }
            }
        }
    }

    private fun assertTyped(id: String, result: Outcome.Success<*, *>) {
        when (id) {
            "valid" -> assertTrue((result.data as VatValidation).valid)
            "invalid" -> assertFalse((result.data as VatValidation).valid)
            "missing-details" -> assertNull((result.data as VatValidation).company)
            "gst" -> assertEquals("AU", (result.data as VatValidation).countryCode)
            "requester" ->
                assertEquals("WAPITEST000001", (result.data as VatValidation).consultationNumber)
            "stale",
            "stale-accepted" -> {
                val meta = result.meta as VatMeta
                assertTrue(meta.stale && meta.cached)
                assertNotNull(meta.cachedAt)
            }
            "fallback",
            "fallback-accepted" -> {
                assertEquals(SourceStatus.Fallback, (result.meta as VatMeta).sourceStatus)
                assertNull((result.data as VatValidation).consultationNumber)
            }
            "eori-eu",
            "eori-uk" -> {
                assertIs<EoriMeta>(result.meta)
                assertTrue((result.data as EoriValidation).valid)
            }
            "rates" -> assertEquals((result.meta as RatesMeta).count, (result.data as List<*>).size)
            "rate" -> assertEquals("21", (result.data as VatRates).standardRate.toPlainString())
            "batch-mixed" -> {
                val batch = result.data as VatBatch
                assertIs<BatchMeta>(result.meta)
                assertEquals(BatchSummary(4, 3, 1), batch.summary)
                assertFalse((batch.results[1] as BatchItem.Checked).data.valid)
                assertIs<BatchItem.Failed>(batch.results[2])
                assertEquals(batch.results.first(), batch.results.last())
            }
            "async" -> assertEquals(9999, result.rateLimit.remaining)
            "async-rejected" -> assertNull((result.data as BatchSubmission).batchId)
            "hooks-disabled" -> assertFalse((result.data as WebhookConfig).enabled)
            "hooks-default" -> assertTrue((result.data as WebhookConfig).enabled)
            "delivery" ->
                assertEquals("test", (result.data as WebhookDelivery).requestPayload["event"])
            "deliveries" ->
                assertEquals("test", (result.data as DeliveryPage).deliveries.single().eventType)
            "replay",
            "hooks-test" -> assertTrue((result.data as WebhookAttempt).success)
        }
    }
}
