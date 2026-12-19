package com.avatcado.kotlin

import com.avatcado.core.CoreException
import com.avatcado.core.WebhookVerifier as CoreVerifier
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

/** Dispatch using the verified event. The separate event header is unsigned. */
public sealed class WebhookEvent : RedactedValue() {
    public abstract val createdAt: Instant

    public data class ValidationCompleted(
        val requestId: String,
        val data: VatValidation,
        val meta: ItemMeta,
        override val createdAt: Instant,
    ) : WebhookEvent()

    public data class ValidationFailed(
        val requestId: String,
        val vatNumber: String,
        val requesterVatNumber: String?,
        val error: ItemError,
        override val createdAt: Instant,
    ) : WebhookEvent()

    public data class BatchCompleted(
        val batchId: String,
        val batch: VatBatch,
        override val createdAt: Instant,
    ) : WebhookEvent()

    public data class Test(val message: String, override val createdAt: Instant) : WebhookEvent()

    /** A signed future event type. Acknowledge and ignore until your application supports it. */
    public data class Unknown(
        val type: String,
        val payload: Map<String, Any?>,
        override val createdAt: Instant,
    ) : WebhookEvent()
}

/**
 * Covers authentication, timestamp and event decoding failures without exposing the original input.
 */
public class InvalidWebhookException : IllegalArgumentException("Invalid webhook")

public object WebhookVerifier {
    /**
     * Authenticate raw [body] bytes before parsing. The timestamp tolerance cannot exceed five
     * minutes.
     *
     * @throws InvalidWebhookException for a rejected or malformed event.
     */
    public fun verify(
        body: ByteArray,
        headers: Map<String, String>,
        secret: String,
        now: Instant = Instant.now(),
        tolerance: Duration = 5.minutes,
    ): WebhookEvent {
        require(tolerance in Duration.ZERO..5.minutes) {
            "Tolerance must be between zero and five minutes"
        }
        return try {
            decode(CoreVerifier.verify(body, headers, secret, now, tolerance.toJavaDuration()))
        } catch (_: CoreException) {
            throw InvalidWebhookException()
        } catch (_: InvalidPayload) {
            throw InvalidWebhookException()
        }
    }

    private fun decode(event: Json): WebhookEvent {
        val created = event.time("created_at")
        val data = event.child("data")
        return when (val type = event.text("event")) {
            "validation.completed" -> {
                val meta = event.child("meta")
                WebhookEvent.ValidationCompleted(
                    meta.id("request_id"),
                    data.vat(),
                    meta.itemMeta(),
                    created,
                )
            }
            "validation.failed" ->
                WebhookEvent.ValidationFailed(
                    event.child("meta").id("request_id"),
                    data.id("vat_number"),
                    data.optional("requester_vat_number"),
                    event.child("error").itemError().also {
                        if (it.vatNumber != data.id("vat_number")) invalid()
                    },
                    created,
                )
            "batch.completed" ->
                WebhookEvent.BatchCompleted(
                    data.uuid("batch_id"),
                    data.batch(historical = true),
                    created,
                )
            "test" -> WebhookEvent.Test(data.id("message"), created)
            else -> WebhookEvent.Unknown(type, event, created)
        }
    }
}
