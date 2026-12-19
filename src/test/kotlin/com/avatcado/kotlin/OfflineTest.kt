package com.avatcado.kotlin

import com.avatcado.core.WireJson
import com.avatcado.kotlin.testing.MockTransport
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking

internal class OfflineTest {
    @Test
    fun `scripted responses are private and unexpected exchanges fail closed`() = runBlocking {
        val fake =
            MockTransport(
                MockTransport.vat("DE111111111", valid = true),
                MockTransport.vat("DE000000000", valid = false),
                MockTransport.failure(503, "upstream_unavailable"),
            )
        val client = Avatcado(key, transport = fake)
        assertTrue(client.vat.validate("DE111111111").getOrThrow().data.valid)
        assertFalse(client.vat.validate("DE000000000").getOrThrow().data.valid)
        assertFailsWith<IllegalStateException> { fake.assertSatisfied() }
        val error = assertIs<Outcome.Failure>(client.vat.validate("DE999999999")).error
        assertIs<AvatcadoError.Unavailable>(error)
        assertEquals(3, fake.callCount)
        fake.assertSatisfied()
        assertIs<Outcome.Failure>(client.vat.validate("DE111111111"))
        val excess = assertFailsWith<IllegalStateException> { fake.assertSatisfied() }
        assertFalse(excess.stackTraceToString().contains(key))
        assertFalse(fake.toString().contains("DE111111111"))
    }

    @Test
    fun `the same client can serve parallel calls while other fakes stay isolated`() = runBlocking {
        val positive = MockTransport(*Array(40) { MockTransport.vat("DE111111111", valid = true) })
        val negative = MockTransport(*Array(40) { MockTransport.vat("DE000000000", valid = false) })
        val yes = Avatcado(key, transport = positive)
        val no = Avatcado(key, transport = negative)
        List(40) {
                async {
                    assertTrue(yes.vat.validate("DE111111111").getOrThrow().data.valid)
                    assertFalse(no.vat.validate("DE000000000").getOrThrow().data.valid)
                }
            }
            .awaitAll()
        positive.assertSatisfied()
        negative.assertSatisfied()
    }

    @Test
    fun `null booleans stay absent and explicit overrides survive all VAT methods`() = runBlocking {
        val requests = ConcurrentLinkedQueue<HttpRequest>()
        val client =
            Avatcado(
                key,
                transport =
                    Transport {
                        requests.add(it)
                        HttpResponse(
                            503,
                            """{"error":{"code":"upstream_unavailable","message":"offline"},"meta":{"request_id":"trace"}}""",
                        )
                    },
            )
        val number = "DE111111111"
        val requester = "NL123456789B01"
        val options = listOf(null, true, false)
        for (cache in options) for (fallback in options) {
            client.vat.validate(number, requester, cache, fallback)
            client.vat.validateBatch(listOf(number), requester, cache, fallback)
            client.vat.submit(number, requester, cache, fallback)
            client.vat.submitBatch(listOf(number), requester, cache, fallback)
            val expected = buildMap {
                put("requester_vat_number", requester)
                cache?.let { put("cache", it) }
                fallback?.let { put("fallback", it) }
            }
            val query =
                requests.remove().uri.rawQuery.split('&').drop(1).associate {
                    it.substringBefore('=') to it.substringAfter('=')
                }
            assertEquals(expected.mapValues { it.value.toString() }, query)
            repeat(3) {
                val body =
                    WireJson.readObject(requests.remove().body) - "vat_numbers" - "vat_number"
                assertEquals<Map<String, Any?>>(expected, body)
            }
        }
        assertTrue(requests.isEmpty())
    }

    @Test
    fun `new source names round trip without pretending to be fresh`() = runBlocking {
        val fake = MockTransport(HttpResponse(200, negative.replace("\"live\"", "\"future\"")))
        val result = Avatcado(key, transport = fake).vat.validate("DE000000000").getOrThrow()
        assertEquals(SourceStatus.Unknown("future"), result.meta.sourceStatus)
    }
}
