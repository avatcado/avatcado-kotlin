package com.avatcado.kotlin

import com.avatcado.core.CoreException
import com.avatcado.core.RateLimit as CoreRateLimit
import java.time.Instant
import java.time.format.DateTimeParseException
import java.util.UUID
import kotlin.time.toKotlinDuration

internal typealias Json = Map<String, Any?>

internal class InvalidPayload : RuntimeException()

internal fun invalid(): Nothing = throw InvalidPayload()

internal inline fun <reified T> Json.required(key: String): T = this[key] as? T ?: invalid()

internal inline fun <reified T> Json.optional(key: String): T? =
    this[key]?.let { it as? T ?: invalid() }

internal fun Json.text(key: String): String = required(key)

internal fun Json.id(key: String): String = text(key).takeIf { it.isNotBlank() } ?: invalid()

internal fun Json.country(): String =
    id("country_code").takeIf { code ->
        code.length == 2 && code.all { it in 'A'..'Z' || it in 'a'..'z' }
    } ?: invalid()

internal fun Json.uuid(key: String): String =
    id(key).also {
        val canonical =
            try {
                UUID.fromString(it).toString()
            } catch (_: IllegalArgumentException) {
                invalid()
            }
        if (!canonical.equals(it, ignoreCase = true)) invalid()
    }

internal fun Json.mode(): String? = optional<String>("mode")?.also { if (it != "test") invalid() }

internal fun Json.bool(key: String): Boolean = required(key)

internal fun Json.integer(key: String): Int =
    when (val value = this[key]) {
        is Int -> if (value >= 0) value else invalid()
        is Long -> if (value in 0..Int.MAX_VALUE) value.toInt() else invalid()
        else -> invalid()
    }

internal fun instant(value: String): Instant =
    try {
        Instant.parse(value)
    } catch (_: DateTimeParseException) {
        invalid()
    }

internal fun Json.time(key: String): Instant = instant(text(key))

internal fun Json.optionalTime(key: String): Instant? = optional<String>(key)?.let(::instant)

// JSON object keys are strings by construction in the shared parser.
@Suppress("UNCHECKED_CAST") internal fun Any?.json(): Json = this as? Json ?: invalid()

internal fun Json.child(key: String): Json = this[key].json()

internal fun Json.rows(key: String): List<Json> = required<List<*>>(key).map { it.json() }

internal fun Json.company(): Company? {
    if (!containsKey("company")) invalid()
    return this["company"]?.json()?.let { Company(it.text("name"), it.optional("address")) }
}

internal fun Json.vat(): VatValidation =
    VatValidation(
        bool("valid"),
        id("vat_number"),
        country(),
        company(),
        time("requested_at"),
        optional("consultation_number"),
    )

internal fun Json.sourceStatus(eori: Boolean = false, historical: Boolean = false): SourceStatus {
    val value = id("source_status")
    if (!historical) {
        id("source")
        val cached = bool("cached")
        val stale = bool("stale")
        if (cached != (this["cached_at"] != null) || (stale && !cached)) invalid()
        when (value) {
            "live" -> if (cached) invalid()
            "cached" -> if (!cached || stale) invalid()
            "unavailable" -> if (!cached) invalid()
            "fallback" -> if (eori || cached) invalid()
            "degraded" -> if (eori || !cached) invalid()
        }
    }
    return when (value) {
        "live" -> SourceStatus.Live
        "cached" -> SourceStatus.Cached
        "unavailable" -> SourceStatus.Unavailable
        "degraded" -> SourceStatus.Degraded
        "fallback" -> SourceStatus.Fallback
        else -> SourceStatus.Unknown(value)
    }
}

internal fun Json.vatMeta(): VatMeta =
    VatMeta(
        text("request_id"),
        text("source"),
        sourceStatus(),
        bool("cached"),
        bool("stale"),
        optionalTime("cached_at"),
        duration(),
        mode(),
    )

internal fun CoreRateLimit.asLimits(): RateLimit =
    RateLimit(
        limit(),
        remaining(),
        reset(),
        burstLimit(),
        burstRemaining(),
        retryAfter()?.toKotlinDuration(),
    )

internal fun malformed(
    requestId: String?,
    rateLimit: RateLimit,
    status: Int,
): AvatcadoError.InvalidResponse =
    AvatcadoError.InvalidResponse(
        ErrorInfo("invalid_response", status, requestId, false, rateLimit)
    )

internal fun CoreException.toError(requestId: String?): AvatcadoError {
    val raw = error()
    val trace = meta()["request_id"] as? String ?: requestId
    val limits = rateLimit().asLimits()
    val info =
        try {
            ErrorInfo(
                code(),
                status(),
                trace,
                retryable(),
                limits,
                raw.optional("message"),
                raw.optional<String>("docs_url")?.takeIf {
                    it == "https://docs.avatcado.com/errors/${code()}"
                },
                if ("details" in raw)
                    raw.rows("details").map { FieldIssue(it.text("field"), it.text("message")) }
                else emptyList(),
                raw.optional("vat_number"),
                raw.optional("requester_vat_number"),
                raw.optional("eori_number"),
                meta().optional("validation_id"),
                raw.optional("plan"),
                raw.optional<Int>("limit"),
                raw.optionalTime("resets_at"),
                raw.optional<String>("upgrade_url")?.takeIf {
                    it == "https://avatcado.com/dashboard/billing" ||
                        it == "https://www.avatcado.com/dashboard/billing"
                },
            )
        } catch (_: InvalidPayload) {
            ErrorInfo(code(), status(), trace, retryable(), limits)
        }
    return when {
        status() == 0 && code() == "network_error" -> AvatcadoError.Network(info)
        status() == 0 && code() == "timeout" -> AvatcadoError.Timeout(info)
        code() == "invalid_response" -> AvatcadoError.InvalidResponse(info)
        status() == 400 || status() == 422 -> AvatcadoError.InvalidInput(info)
        status() == 401 -> AvatcadoError.Unauthorized(info)
        status() == 403 -> AvatcadoError.Forbidden(info)
        status() == 404 -> AvatcadoError.NotFound(info)
        status() == 429 -> AvatcadoError.RateLimited(info)
        status() in 500..599 -> AvatcadoError.Unavailable(info)
        else -> AvatcadoError.Other(info)
    }
}
