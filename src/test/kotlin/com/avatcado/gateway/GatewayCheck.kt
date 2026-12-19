package com.avatcado.gateway

import com.avatcado.core.RateLimit as CoreRateLimit
import com.avatcado.core.WireJson
import com.avatcado.kotlin.*
import java.io.File
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest as CallbackRequest
import java.net.http.HttpResponse as CallbackResponse
import java.time.Instant
import kotlin.system.exitProcess
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

private typealias Fields = Map<String, Any?>

@Suppress("UNCHECKED_CAST") private fun Any?.fields(): Fields = this as Fields

private fun Fields.text(key: String) = getValue(key) as String

private fun Fields.child(key: String) = getValue(key).fields()

private inline fun <reified T> Fields.optional(key: String): T? = get(key) as T?

private fun Fields.rows(key: String) = (getValue(key) as List<*>).map { it.fields() }

private fun Fields.headers() = child("headers").mapValues { it.value as String }

/**
 * This separate runner consumes the packaged client. It has no production origin or credentials.
 * The broker releases its responses only after it has seen the complete, concurrent request set.
 */
internal object GatewayCheck {
    private const val KEY = "avat_test_sdk_fixture"
    private val budget = 5.minutes

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            val url = requireNotNull(System.getenv("AVATCADO_BASE_URL"))
            require(Regex("http://127[.]0[.]0[.]1:[1-9][0-9]{0,4}").matches(url))
            require(URI.create(url).port in 1..65535)
            val fixture =
                WireJson.readObject(File(args.firstOrNull() ?: "contract.json").readBytes())
            require(fixture["version"] == 1)
            val samples = fixture.rows("cases")
            require(samples.size == 53 && samples.map { it.text("id") }.distinct().size == 53)
            val api =
                Avatcado(
                    KEY,
                    baseUrl = url,
                    timeout = budget,
                    totalTimeout = budget,
                    maxRetries = 0,
                )
            runBlocking {
                withTimeout(budget) {
                    samples
                        .map { sample -> async { compareResponse(sample, invoke(api, sample)) } }
                        .awaitAll()
                }
            }
            val expected = samples.flatMap {
                if ("callbacks" in it) it.rows("callbacks") else emptyList()
            }
            val events = callbacks(url)
            check(expected.size == 5 && expected == events)
            events.forEach { verifyEvent(it, fixture.text("webhook_secret")) }
            println("Kotlin gateway checks passed")
        } catch (_: Exception) {
            System.err.println("Kotlin gateway checks failed")
            exitProcess(1)
        }
    }

    private fun callbacks(url: String): List<Fields> {
        val client =
            HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build()
        val request =
            CallbackRequest.newBuilder(URI.create("$url/__sdk/callbacks"))
                .header("authorization", "Bearer $KEY")
                .timeout(budget.toJavaDuration())
                .build()
        val response = client.send(request, CallbackResponse.BodyHandlers.ofString(Charsets.UTF_8))
        check(response.statusCode() == 200)
        return WireJson.readObject("""{"events":${response.body()}}""".encodeToByteArray())
            .rows("events")
    }

    private fun verifyEvent(callback: Fields, secret: String) {
        val headers = callback.headers()
        val now = Instant.ofEpochSecond(headers.getValue("x-avatcado-timestamp").toLong())
        val bytes = callback.text("body").encodeToByteArray()
        val event = WebhookVerifier.verify(bytes, headers, secret, now)
        val fields = WireJson.readObject(bytes)
        compare(fields["created_at"], event.createdAt)
        when (event) {
            is WebhookEvent.ValidationCompleted -> {
                check(fields["event"] == "validation.completed")
                compare(fields["data"], event.data)
                val meta = fields.child("meta")
                check(meta["request_id"] == event.requestId)
                compare(meta - "request_id", event.meta)
            }
            is WebhookEvent.ValidationFailed -> {
                check(fields["event"] == "validation.failed")
                check(fields.child("meta")["request_id"] == event.requestId)
                compare(fields["data"], event)
                compare(fields["error"], event.error)
            }
            is WebhookEvent.BatchCompleted -> {
                check(fields["event"] == "batch.completed")
                val data = fields.child("data")
                check(data["batch_id"] == event.batchId)
                compare(data - "batch_id", event.batch)
            }
            is WebhookEvent.Test -> {
                check(fields["event"] == "test")
                compare(fields["data"], event)
            }
            is WebhookEvent.Unknown -> error("Unexpected callback")
        }
        fun reject(body: ByteArray, time: Instant) {
            try {
                WebhookVerifier.verify(body, headers, secret, time)
                error("Expected callback rejection")
            } catch (_: InvalidWebhookException) {
                // Both the signed bytes and timestamp must be valid.
            }
        }
        reject(bytes, now.plusSeconds(301))
        reject(bytes + 32.toByte(), now)
    }

    internal fun compareResponse(sample: Fields, outcome: Outcome<*, *>) {
        val response = sample.child("response")
        val body = response.child("body")
        val actual =
            when (outcome) {
                is Outcome.Success -> {
                    check(response["status"] == outcome.status)
                    compare(body.getValue("data"), outcome.data)
                    compare(body.getValue("meta"), outcome.meta)
                    outcome.rateLimit
                }
                is Outcome.Failure -> {
                    check(response["status"] == outcome.error.status)
                    check(body.child("meta")["request_id"] == outcome.error.requestId)
                    compare(body.getValue("error"), outcome.error.info)
                    outcome.error.rateLimit
                }
            }
        val expected = CoreRateLimit.parse(response.headers())
        check(
            actual ==
                RateLimit(
                    expected.limit(),
                    expected.remaining(),
                    expected.reset(),
                    expected.burstLimit(),
                    expected.burstRemaining(),
                    expected.retryAfter()?.toKotlinDuration(),
                )
        )
    }

    private fun compare(expected: Any?, actual: Any?) {
        when {
            expected is Map<*, *> ->
                expected.forEach { (k, v) ->
                    compare(v, readField(requireNotNull(actual), k as String))
                }
            expected is List<*> -> {
                check(actual is List<*> && actual.size == expected.size)
                expected.forEachIndexed { index, item -> compare(item, actual[index]) }
            }
            actual is BigDecimal -> check(actual.compareTo(expected.toString().toBigDecimal()) == 0)
            actual is Instant -> check(actual == Instant.parse(expected as String))
            actual is SourceStatus -> check(actual.javaClass.simpleName.lowercase() == expected)
            else -> check(expected == actual)
        }
    }

    // Every key in the contract needs a matching public accessor, including nested objects.
    private fun readField(value: Any, key: String): Any? =
        when {
            value is Map<*, *> -> value.fields().getValue(key)
            value is BatchItem.Failed && key == "meta" ->
                mapOf("vat_number" to value.error.vatNumber)
            value is ItemError && key == "error" -> value
            value is WebhookDelivery &&
                key !in setOf("request_payload", "request_headers", "response_body") ->
                readField(value.summary, key)
            key == "request_duration_ms" ->
                when (value) {
                        is VatMeta -> value.requestDuration
                        is EoriMeta -> value.requestDuration
                        is BatchMeta -> value.requestDuration
                        else -> error("Missing request duration")
                    }
                    .inWholeMilliseconds
                    .toInt()
            key == "duration_ms" ->
                when (value) {
                        is WebhookAttempt -> value.duration
                        is DeliverySummary -> value.duration
                        else -> error("Missing delivery duration")
                    }
                    ?.inWholeMilliseconds
                    ?.toInt()
            else -> {
                val suffix =
                    key.split('_').joinToString("") { it.replaceFirstChar(Char::uppercaseChar) }
                value.javaClass.getMethod("get$suffix").invoke(value)
            }
        }

    internal suspend fun invoke(client: Avatcado, sample: Fields): Outcome<*, *> {
        val request = sample.child("request")
        val path = request.text("path")
        val id = request.child("headers").text("x-request-id")
        val query =
            path.substringAfter('?', "").split('&').filter(String::isNotEmpty).associate {
                it.substringBefore('=') to it.substringAfter('=')
            }
        val body = if ("body" in request) request.child("body") else emptyMap()
        fun numbers() = (body.getValue("vat_numbers") as List<*>).map { it as String }
        return when (sample.text("operation")) {
            "validateVatNumber" ->
                client.vat.validate(
                    query.getValue("vat_number"),
                    query["requester_vat_number"],
                    query["cache"]?.toBooleanStrict(),
                    query["fallback"]?.toBooleanStrict(),
                    id,
                )
            "validateEoriNumber" ->
                client.eori.validate(
                    query.getValue("eori_number"),
                    query["cache"]?.toBooleanStrict(),
                    id,
                )
            "listVatRates" -> client.rates.list(id)
            "getVatRateByCountry" -> client.rates.get(path.substringAfterLast('/'), id)
            "batchValidateVatNumbers" ->
                client.vat.validateBatch(
                    numbers(),
                    body.optional("requester_vat_number"),
                    body.optional("cache"),
                    body.optional("fallback"),
                    id,
                )
            "asyncValidateVatNumber" ->
                client.vat.submit(
                    body.text("vat_number"),
                    body.optional("requester_vat_number"),
                    body.optional("cache"),
                    body.optional("fallback"),
                    id,
                )
            "asyncBatchValidateVatNumbers" ->
                client.vat.submitBatch(
                    numbers(),
                    body.optional("requester_vat_number"),
                    body.optional("cache"),
                    body.optional("fallback"),
                    id,
                )
            "getWebhookConfig" -> client.webhooks.getConfig(id)
            "putWebhookConfig" ->
                client.webhooks.putConfig(body.text("url"), body.optional("enabled"), id)
            "deleteWebhookConfig" -> client.webhooks.deleteConfig(id)
            "testWebhook" -> client.webhooks.test(id)
            "listWebhookDeliveries" ->
                client.webhooks.listDeliveries(
                    query["limit"]?.toInt(),
                    query["cursor"],
                    query["status"]?.let { DeliveryStatus.valueOf(it.uppercase()) },
                    id,
                )
            "getWebhookDelivery" -> client.webhooks.getDelivery(path.substringAfterLast('/'), id)
            "replayWebhookDelivery" ->
                client.webhooks.replay(path.removeSuffix("/replay").substringAfterLast('/'), id)
            else -> error("Uncovered operation")
        }
    }
}
