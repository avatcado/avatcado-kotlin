package com.avatcado.kotlin

import com.avatcado.core.Operation
import java.net.URI
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Account-wide configuration. Keep [signingSecret] in a server-side secret store. */
public data class WebhookConfig(
    val url: String,
    val signingSecret: String,
    val enabled: Boolean,
    val createdAt: Instant,
) : RedactedValue()

public data class DeletedWebhook(val deleted: Boolean)

/**
 * An HTTP 200 from the API can still contain [success] false. [statusCode] is the receiver's HTTP
 * status.
 */
public data class WebhookAttempt(
    val success: Boolean,
    val statusCode: Int?,
    val duration: Duration,
)

public enum class DeliveryStatus {
    SUCCESS,
    FAILED,
}

public data class DeliverySummary(
    val id: String,
    val eventType: String,
    val url: String,
    val success: Boolean,
    val responseStatus: Int?,
    val duration: Duration?,
    val attemptNumber: Int,
    val createdAt: Instant,
) : RedactedValue()

public data class DeliveryPage(
    val deliveries: List<DeliverySummary>,
    val hasMore: Boolean,
) : RedactedValue() {
    /** Supply this to [Webhooks.listDeliveries] without changing the status filter. */
    public val nextCursor: String?
        get() = if (hasMore) deliveries.lastOrNull()?.id else null
}

/**
 * [requestPayload] is historical parsed JSON. Verify new callbacks using the original bytes
 * instead.
 */
public data class WebhookDelivery(
    val summary: DeliverySummary,
    val requestPayload: Map<String, Any?>,
    val requestHeaders: Map<String, String>,
    val responseBody: String?,
) : RedactedValue()

/**
 * Paid accounts have a single configuration shared by live and test keys. Test events and replays
 * send real deliveries. Check the destination before sending.
 */
public class Webhooks internal constructor(private val requests: Requests) {
    public suspend fun getConfig(requestId: String? = null): Outcome<WebhookConfig, RequestMeta> =
        call(Operation.GET_WEBHOOK_CONFIG, emptyMap(), requestId, Json::config)

    /**
     * Omitting [enabled] enables the endpoint, including when updating a disabled configuration.
     */
    public suspend fun putConfig(
        url: String,
        enabled: Boolean? = null,
        requestId: String? = null,
    ): Outcome<WebhookConfig, RequestMeta> =
        call(
            Operation.PUT_WEBHOOK_CONFIG,
            buildMap {
                put("url", url)
                enabled?.let { put("enabled", it) }
            },
            requestId,
            Json::config,
        )

    /** Deletes settings and the signing secret. Delivery history remains available. */
    public suspend fun deleteConfig(
        requestId: String? = null
    ): Outcome<DeletedWebhook, RequestMeta> =
        call(Operation.DELETE_WEBHOOK_CONFIG, emptyMap(), requestId) {
            DeletedWebhook(it.bool("deleted").also { deleted -> if (!deleted) invalid() })
        }

    /** Sends a signed test event to the current enabled URL. */
    public suspend fun test(requestId: String? = null): Outcome<WebhookAttempt, RequestMeta> =
        call(Operation.TEST_WEBHOOK, emptyMap(), requestId, Json::attempt)

    /** List newest first. Omit [limit] for the default of 20 or supply 1 through 50. */
    public suspend fun listDeliveries(
        limit: Int? = null,
        cursor: String? = null,
        status: DeliveryStatus? = null,
        requestId: String? = null,
    ): Outcome<DeliveryPage, RequestMeta> =
        call(
            Operation.LIST_WEBHOOK_DELIVERIES,
            buildMap {
                limit?.let { put("limit", it) }
                cursor?.let { put("cursor", it) }
                status?.let { put("status", it.name.lowercase()) }
            },
            requestId,
        ) { page ->
            val rows = page.rows("deliveries").map { it.summary() }
            val more = page.bool("has_more")
            if (more && rows.isEmpty()) invalid()
            DeliveryPage(rows, more)
        }

    /** The returned headers can contain a signature and the body may contain customer data. */
    public suspend fun getDelivery(
        id: String,
        requestId: String? = null,
    ): Outcome<WebhookDelivery, RequestMeta> =
        call(Operation.GET_WEBHOOK_DELIVERY, mapOf("id" to id), requestId) {
            WebhookDelivery(
                it.summary(),
                it.child("request_payload"),
                it.child("request_headers").mapValues { entry ->
                    entry.value as? String ?: invalid()
                },
                it.optional("response_body"),
            )
        }

    /** Replay a saved event to the current URL. The delivery ID and signature can change. */
    public suspend fun replay(
        id: String,
        requestId: String? = null,
    ): Outcome<WebhookAttempt, RequestMeta> =
        call(Operation.REPLAY_WEBHOOK_DELIVERY, mapOf("id" to id), requestId, Json::attempt)

    private suspend fun <T> call(
        operation: Operation,
        arguments: Map<String, Any>,
        requestId: String?,
        decode: (Json) -> T,
    ): Outcome<T, RequestMeta> =
        requests.call(
            operation,
            arguments,
            requestId,
            { decode(it.objectData()) },
            Json::requestMeta,
        )
}

private fun Json.receiver(): String =
    id("url").also {
        val uri =
            try {
                URI.create(it)
            } catch (_: IllegalArgumentException) {
                invalid()
            }
        if (
            !"https".equals(uri.scheme, ignoreCase = true) ||
                uri.host.isNullOrBlank() ||
                uri.userInfo != null ||
                uri.fragment != null
        )
            invalid()
    }

private fun Json.statusCode(key: String): Int? =
    nullableInt(key)?.also { if (it !in 100..599) invalid() }

private fun Json.config(): WebhookConfig =
    WebhookConfig(receiver(), id("signing_secret"), bool("enabled"), time("created_at"))

private fun Json.attempt(): WebhookAttempt =
    WebhookAttempt(bool("success"), statusCode("status_code"), integer("duration_ms").milliseconds)

private fun Json.nullableInt(key: String): Int? {
    if (!containsKey(key)) invalid()
    return this[key]?.let { integer(key) }
}

private fun Json.summary(): DeliverySummary =
    DeliverySummary(
        uuid("id"),
        id("event_type"),
        receiver(),
        bool("success"),
        statusCode("response_status"),
        nullableInt("duration_ms")?.milliseconds,
        integer("attempt_number").also { if (it == 0) invalid() },
        time("created_at"),
    )
