package com.avatcado.kotlin

import java.time.Instant
import kotlin.time.Duration

/** A registry may withhold the address or all company details. */
public data class Company(val name: String, val address: String?) : RedactedValue()

/**
 * The registry result for VAT or Australian GST. Only the registry can issue a consultation number.
 */
public data class VatValidation(
    val valid: Boolean,
    val vatNumber: String,
    val countryCode: String,
    val company: Company?,
    val requestedAt: Instant,
    val consultationNumber: String? = null,
) : RedactedValue()

/** How a validation result was obtained. Future values remain inspectable. */
public sealed class SourceStatus {
    public data object Live : SourceStatus()

    public data object Cached : SourceStatus()

    public data object Unavailable : SourceStatus()

    public data object Degraded : SourceStatus()

    public data object Fallback : SourceStatus()

    public data class Unknown(val value: String) : SourceStatus() {
        override fun toString(): String = "Unknown"
    }
}

public data class VatMeta(
    override val requestId: String,
    val source: String,
    val sourceStatus: SourceStatus,
    val cached: Boolean,
    val stale: Boolean,
    val cachedAt: Instant?,
    val requestDuration: Duration,
    val mode: String?,
) : RedactedValue(), Metadata
