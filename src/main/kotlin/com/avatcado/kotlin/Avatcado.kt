package com.avatcado.kotlin

import com.avatcado.core.AvatcadoCore
import com.avatcado.core.CoreException
import com.avatcado.core.Operation
import com.avatcado.core.WireReply
import com.avatcado.core.WireResponse
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.future
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Reuse a client across coroutines. [timeout] bounds each attempt, [totalTimeout] includes backoff.
 * Retries are opt-in. The callback [onAttempt] must be fast and safe to call concurrently. Use
 * [transport] for an offline test or a custom HTTP engine that never follows redirects.
 */
public class Avatcado(
    apiKey: String =
        System.getenv("AVATCADO_API_KEY")
            ?: throw IllegalArgumentException("Set AVATCADO_API_KEY or pass apiKey"),
    baseUrl: String = "https://api.avatcado.com",
    timeout: Duration = 10.seconds,
    totalTimeout: Duration = 30.seconds,
    maxRetries: Int = 0,
    maxRetryDelay: Duration = 5.seconds,
    transport: Transport? = null,
    onAttempt: (Attempt) -> Unit = {},
) : RedactedValue() {
    private val requests =
        Requests(transport) {
            val uri =
                try {
                    URI.create(baseUrl)
                } catch (_: IllegalArgumentException) {
                    throw IllegalArgumentException("Invalid API base URL")
                }
            AvatcadoCore.builder()
                .apiKey(apiKey)
                .userAgent("avatcado-kotlin/0.1.0")
                .baseUrl(uri)
                .timeout(timeout.toJavaDuration())
                .totalTimeout(totalTimeout.toJavaDuration())
                .maxRetries(maxRetries)
                .maxRetryDelay(maxRetryDelay.toJavaDuration())
                .onAttempt {
                    try {
                        onAttempt(
                            Attempt(
                                it.operation().name,
                                it.number(),
                                it.status(),
                                it.code(),
                                it.requestId(),
                                it.elapsed().toKotlinDuration(),
                                it.willRetry(),
                            )
                        )
                    } catch (_: Exception) {
                        // A checked exception from telemetry cannot change the API outcome.
                    }
                }
        }

    public val vat: Vat = Vat(requests)
    public val eori: Eori = Eori(requests)
    public val rates: Rates = Rates(requests)
    public val webhooks: Webhooks = Webhooks(requests)
}

/** Validation and queued checks for VAT and GST. */
public class Vat internal constructor(private val requests: Requests) {
    /**
     * With a requester VAT number, cache and national fallback default to off. Pass true or false
     * independently to override either server default.
     */
    public suspend fun validate(
        vatNumber: String,
        requesterVatNumber: String? = null,
        cache: Boolean? = null,
        fallback: Boolean? = null,
        requestId: String? = null,
    ): Outcome<VatValidation, VatMeta> =
        requests.call(
            Operation.VALIDATE_VAT_NUMBER,
            vatArguments("vat_number", vatNumber, requesterVatNumber, cache, fallback),
            requestId,
            { it.objectData().vat() },
            { it.vatMeta() },
        )

    /** Check up to 50 numbers. Results follow the input order, including duplicates. */
    public suspend fun validateBatch(
        vatNumbers: List<String>,
        requesterVatNumber: String? = null,
        cache: Boolean? = null,
        fallback: Boolean? = null,
        requestId: String? = null,
    ): Outcome<VatBatch, BatchMeta> =
        requests.call(
            Operation.BATCH_VALIDATE_VAT_NUMBERS,
            vatArguments("vat_numbers", vatNumbers.toList(), requesterVatNumber, cache, fallback),
            requestId,
            { it.objectData().batch() },
            { BatchMeta(it.text("request_id"), it.duration(), it.mode()) },
        )

    /** Queue a validation. The returned job ID matches the signed callback's request ID. */
    public suspend fun submit(
        vatNumber: String,
        requesterVatNumber: String? = null,
        cache: Boolean? = null,
        fallback: Boolean? = null,
        requestId: String? = null,
    ): Outcome<Submission, RequestMeta> =
        requests.call(
            Operation.ASYNC_VALIDATE_VAT_NUMBER,
            vatArguments("vat_number", vatNumber, requesterVatNumber, cache, fallback),
            requestId,
            {
                it.objectData().run {
                    if (text("status") != "pending") invalid()
                    Submission(uuid("request_id"), "pending", id("vat_number"))
                }
            },
            Json::requestMeta,
        )

    /**
     * Queue a batch. Read [BatchSubmission.rejected] immediately, including when no job was
     * created.
     */
    public suspend fun submitBatch(
        vatNumbers: List<String>,
        requesterVatNumber: String? = null,
        cache: Boolean? = null,
        fallback: Boolean? = null,
        requestId: String? = null,
    ): Outcome<BatchSubmission, RequestMeta> =
        requests.call(
            Operation.ASYNC_BATCH_VALIDATE_VAT_NUMBERS,
            vatArguments("vat_numbers", vatNumbers.toList(), requesterVatNumber, cache, fallback),
            requestId,
            { it.objectData().submission() },
            Json::requestMeta,
        )
}

internal fun vatArguments(
    key: String,
    numbers: Any,
    requester: String?,
    cache: Boolean?,
    fallback: Boolean?,
): Map<String, Any> = buildMap {
    put(key, numbers)
    requester?.let { put("requester_vat_number", it) }
    cache?.let { put("cache", it) }
    fallback?.let { put("fallback", it) }
}

internal class Requests(
    private val transport: Transport?,
    private val builder: () -> AvatcadoCore.Builder,
) {
    private val shared = if (transport == null) builder().build() else null

    private fun client(scope: CoroutineScope): AvatcadoCore {
        shared?.let {
            return it
        }
        val custom = requireNotNull(transport)
        return builder()
            .transport { request ->
                val adapter =
                    scope.future(Dispatchers.IO) {
                        val response =
                            custom.send(
                                HttpRequest(
                                    request.method(),
                                    request.uri(),
                                    request.headers(),
                                    request.body(),
                                    request.timeout().toKotlinDuration(),
                                )
                            )
                        ensureActive()
                        WireReply(response.status, response.headers, response.body)
                    }
                // A cancellation from the core is an attempt timeout or the caller
                // stopping. A cancellation from the adapter must instead stop this
                // request scope before the core can retry it as a network failure.
                val exchange = CompletableFuture<WireReply>()
                exchange.whenComplete { _, _ -> if (exchange.isCancelled) adapter.cancel(true) }
                adapter.whenComplete { response, failure ->
                    when {
                        adapter.isCancelled -> {
                            if (!exchange.isCancelled) scope.cancel("Avatcado exchange cancelled")
                            exchange.cancel(false)
                        }
                        failure != null -> exchange.completeExceptionally(failure)
                        else -> exchange.complete(response)
                    }
                }
                exchange
            }
            .build()
    }

    suspend fun <T, M : Metadata> call(
        operation: Operation,
        arguments: Map<String, Any>,
        requestId: String?,
        data: (WireResponse) -> T,
        meta: (Json) -> M,
    ): Outcome<T, M> = supervisorScope {
        ensureActive()
        val response =
            try {
                client(this).executeAsync(operation, arguments, requestId).awaitResponse()
            } catch (error: CoreException) {
                return@supervisorScope Outcome.Failure(error.toError(requestId))
            }
        val limits = response.rateLimit().asLimits()
        try {
            val result = data(response)
            val metadata = meta(response.meta())
            val rows = arguments["vat_numbers"] as? List<*>
            val submitted =
                when (result) {
                    is VatBatch -> result.summary.total
                    is BatchSubmission -> result.total
                    else -> null
                }
            if (submitted != rows?.size) invalid()
            if (metadata is RatesMeta && metadata.count != (result as? List<*>)?.size) invalid()
            ensureActive()
            Outcome.Success(result, metadata, response.status(), limits)
        } catch (_: InvalidPayload) {
            Outcome.Failure(
                malformed(
                    response.meta()["request_id"] as? String ?: requestId,
                    limits,
                    response.status(),
                )
            )
        } catch (_: CoreException) {
            Outcome.Failure(malformed(requestId, limits, response.status()))
        }
    }
}

// Propagate cancellation to the original core future, including a scheduled retry.
// An intermediate future would only detach the caller from the in-flight exchange.
private suspend fun CompletableFuture<WireResponse>.awaitResponse(): WireResponse =
    suspendCancellableCoroutine { continuation ->
        continuation.invokeOnCancellation { cancel(true) }
        whenComplete { response, failure ->
            if (failure == null) {
                continuation.resumeWith(Result.success(response))
            } else {
                val error = (failure as? CompletionException)?.cause ?: failure
                continuation.resumeWith(Result.failure(error))
            }
        }
    }
