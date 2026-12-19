package com.avatcado.kotlin

import com.avatcado.core.Operation
import java.math.BigDecimal
import java.time.Instant
import kotlin.time.Duration

/** An EORI check can succeed with no published trader details. */
public data class EoriValidation(
    val valid: Boolean,
    val eoriNumber: String,
    val countryCode: String,
    val company: Company?,
    val requestedAt: Instant,
) : RedactedValue()

public data class EoriMeta(
    override val requestId: String,
    val source: String,
    val sourceStatus: SourceStatus,
    val cached: Boolean,
    val stale: Boolean,
    val cachedAt: Instant?,
    val requestDuration: Duration,
    val mode: String?,
) : RedactedValue(), Metadata

/** EU, Northern Ireland and Great Britain EORI validation. */
public class Eori internal constructor(private val requests: Requests) {
    /** Pass [cache] as false for a fresh lookup. */
    public suspend fun validate(
        eoriNumber: String,
        cache: Boolean? = null,
        requestId: String? = null,
    ): Outcome<EoriValidation, EoriMeta> =
        requests.call(
            Operation.VALIDATE_EORI_NUMBER,
            buildMap {
                put("eori_number", eoriNumber)
                cache?.let { put("cache", it) }
            },
            requestId,
            {
                it.objectData().run {
                    EoriValidation(
                        bool("valid"),
                        id("eori_number"),
                        country(),
                        company(),
                        time("requested_at"),
                    )
                }
            },
            {
                EoriMeta(
                    it.text("request_id"),
                    it.text("source"),
                    it.sourceStatus(eori = true),
                    it.bool("cached"),
                    it.bool("stale"),
                    it.optionalTime("cached_at"),
                    it.duration(),
                    it.mode(),
                )
            },
        )
}

/** A rate in percentage points, represented exactly as a decimal. */
public data class OtherRate(val rate: BigDecimal, val type: String)

public data class VatRates(
    val countryCode: String,
    val countryName: String,
    val currency: String,
    val standardRate: BigDecimal,
    val otherRates: List<OtherRate>,
    val updatedAt: Instant,
) : RedactedValue()

public data class RatesMeta(override val requestId: String, val count: Int) :
    RedactedValue(), Metadata

/** Current VAT rates for supported countries. */
public class Rates internal constructor(private val requests: Requests) {
    public suspend fun list(requestId: String? = null): Outcome<List<VatRates>, RatesMeta> =
        requests.call(
            Operation.LIST_VAT_RATES,
            emptyMap(),
            requestId,
            { it.listData().map { row -> row.rates() } },
            { RatesMeta(it.text("request_id"), it.integer("count")) },
        )

    public suspend fun get(
        countryCode: String,
        requestId: String? = null,
    ): Outcome<VatRates, RequestMeta> =
        requests.call(
            Operation.GET_VAT_RATE_BY_COUNTRY,
            mapOf("country_code" to countryCode),
            requestId,
            { it.objectData().rates() },
            Json::requestMeta,
        )
}

private fun Json.decimal(key: String): BigDecimal = required<Number>(key).toString().toBigDecimal()

private fun Json.rates(): VatRates =
    VatRates(
        text("country_code"),
        text("country_name"),
        text("currency"),
        decimal("standard_rate"),
        rows("other_rates").map { OtherRate(it.decimal("rate"), it.text("type")) },
        time("updated_at"),
    )
