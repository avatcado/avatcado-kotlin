package com.avatcado.kotlin

import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

internal class SignatureTest {
    private fun sign(body: ByteArray, offset: Long = 0): Map<String, String> {
        val timestamp = (now.epochSecond + offset).toString()
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.encodeToByteArray(), "HmacSHA256"))
        mac.update("$timestamp.".encodeToByteArray())
        val signature = "sha256=" + HexFormat.of().formatHex(mac.doFinal(body))
        return mapOf("X-Avatcado-Timestamp" to timestamp, "X-Avatcado-Signature" to signature)
    }

    @Test
    fun `signature covers exact bytes and timestamp in both directions`() {
        val body =
            " { \"event\":\"test\", \"data\":{\"message\":\"café\"}, \"created_at\":\"$now\" }\n"
                .encodeToByteArray()
        val headers = sign(body)
        for (offset in listOf(-300L, 0L, 300L)) {
            val event = WebhookVerifier.verify(body, sign(body, offset), secret, now)
            assertEquals("café", assertIs<WebhookEvent.Test>(event).message)
        }
        val legacy = headers.mapKeys { (k, _) -> k.replace("Avatcado", "Vatly") }
        assertIs<WebhookEvent.Test>(WebhookVerifier.verify(body, legacy, secret, now))
        for (invalid in
            listOf(
                emptyMap(),
                sign(body, 301),
                sign(body, -301),
                headers - "X-Avatcado-Timestamp",
                headers + ("X-Avatcado-Signature" to "bad"),
                headers + ("X-Avatcado-Timestamp" to "not a time"),
            )) {
            val error =
                assertFailsWith<InvalidWebhookException> {
                    WebhookVerifier.verify(body, invalid, secret, now)
                }
            assertFalse(error.stackTraceToString().contains(secret))
        }
        assertFailsWith<InvalidWebhookException> {
            WebhookVerifier.verify(body.copyOf(body.size - 1), headers, secret, now)
        }
        assertFailsWith<InvalidWebhookException> {
            WebhookVerifier.verify(body, headers, "wrong", now)
        }
        assertFailsWith<IllegalArgumentException> {
            WebhookVerifier.verify(body, headers, secret, now, 301.seconds)
        }
    }

    @Test
    fun `typed callback failures and future events remain safe`() {
        for (body in listOf("""{"event":"test","data":{},"created_at":"$now"}""", "{")) {
            val bytes = body.encodeToByteArray()
            assertFailsWith<InvalidWebhookException> {
                WebhookVerifier.verify(bytes, sign(bytes), secret, now)
            }
        }
        val body =
            """{"event":"future","data":{"reference":"sensitive"},"created_at":"$now"}"""
                .encodeToByteArray()
        val event =
            assertIs<WebhookEvent.Unknown>(WebhookVerifier.verify(body, sign(body), secret, now))
        assertEquals("future", event.type)
        assertFalse(event.toString().contains("sensitive"))
    }

    @Test
    fun `a valid signature cannot replace the signed job identifier`() {
        fun callback(id: String) =
            examples.single { it["id"] == id }.rows("callbacks").single().text("body")
        val keyPattern = Regex(""""request_id":"[^"]+"""")
        val batchPattern = Regex(""""batch_id":"[^"]+"""")
        val cases =
            listOf(
                callback("async").replace(keyPattern, """"request_id":" """"),
                callback("async-failed").replace(keyPattern, """"request_id":" """"),
                callback("async-failed").replaceFirst("DE999999999", "DE000000000"),
                callback("async-batch").replace(batchPattern, """"batch_id":"short""""),
                """{"event":"test","data":{"message":" "},"created_at":"$now"}""",
            )
        for (invalid in cases) {
            val body = invalid.encodeToByteArray()
            assertFailsWith<InvalidWebhookException> {
                WebhookVerifier.verify(body, sign(body), secret, now)
            }
        }
    }

    @Test
    fun `legacy batch success can have empty metadata`() {
        val saved =
            examples.first { it["id"] == "async-batch" }.rows("callbacks").single().text("body")
        val bytes =
            saved
                .replace(Regex(""""meta":\{[^}]*"source_status":"live"\}"""), """"meta":{}""")
                .encodeToByteArray()
        val event =
            assertIs<WebhookEvent.BatchCompleted>(
                WebhookVerifier.verify(bytes, sign(bytes), secret, now)
            )
        val success = assertIs<BatchItem.Checked>(event.batch.results.first())
        assertNull(success.meta.cached)
        assertNull(success.meta.source)
    }
}
