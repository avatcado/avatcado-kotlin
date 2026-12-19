package com.avatcado.kotlin

import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/** Trace information on queued jobs, single-country rates and webhook operations. */
public data class RequestMeta(override val requestId: String) : RedactedValue(), Metadata

/** Batch-level metadata. Each result carries its own registry information. */
public data class BatchMeta(
    override val requestId: String,
    val requestDuration: Duration,
    val mode: String?,
) : RedactedValue(), Metadata

/**
 * Per-item registry information. Older saved batch callbacks can lack some or all of these fields.
 */
public data class ItemMeta(
    val source: String?,
    val sourceStatus: SourceStatus?,
    val cached: Boolean?,
    val stale: Boolean?,
    val cachedAt: Instant?,
) : RedactedValue()

public data class ItemError(
    val code: String,
    val message: String,
    val vatNumber: String?,
) : RedactedValue()

/** [Checked] includes completed negative results. [Failed] means no determination could be made. */
public sealed class BatchItem : RedactedValue() {
    public data class Checked(val data: VatValidation, val meta: ItemMeta) : BatchItem()

    public data class Failed(val error: ItemError) : BatchItem()
}

public data class BatchSummary(val total: Int, val succeeded: Int, val failed: Int)

public data class VatBatch(val results: List<BatchItem>, val summary: BatchSummary) :
    RedactedValue()

/** [requestId] identifies the job. The HTTP trace ID is in [RequestMeta]. */
public data class Submission(val requestId: String, val status: String, val vatNumber: String) :
    RedactedValue()

/** [batchId] is null if all input was rejected immediately. No callback follows in that case. */
public data class BatchSubmission(
    val batchId: String?,
    val status: String,
    val total: Int,
    val accepted: Int,
    val rejected: List<ItemError>,
) : RedactedValue()

internal fun Json.requestMeta(): RequestMeta = RequestMeta(text("request_id"))

internal fun Json.duration(): Duration = integer("request_duration_ms").milliseconds

internal fun Json.itemError(number: String? = null): ItemError =
    ItemError(text("code"), text("message"), optional<String>("vat_number") ?: number)

internal fun Json.itemMeta(historical: Boolean = false): ItemMeta =
    ItemMeta(
        if (historical) optional("source") else text("source"),
        if (historical && this["source_status"] == null) null
        else sourceStatus(historical = historical),
        if (historical) optional("cached") else bool("cached"),
        if (historical) optional("stale") else bool("stale"),
        optionalTime("cached_at"),
    )

internal fun Json.batch(historical: Boolean = false): VatBatch {
    val items =
        rows("results").map {
            val meta = it.child("meta")
            when {
                "data" in it && "error" !in it ->
                    BatchItem.Checked(it.child("data").vat(), meta.itemMeta(historical))
                "error" in it && "data" !in it ->
                    BatchItem.Failed(
                        it.child("error").itemError(meta.optional("vat_number")).also { error ->
                            if (error.vatNumber.isNullOrBlank()) invalid()
                        }
                    )
                else -> invalid()
            }
        }
    val summary =
        child("summary").run {
            BatchSummary(integer("total"), integer("succeeded"), integer("failed"))
        }
    if (
        summary.total <= 0 ||
            summary.total != items.size ||
            summary.succeeded != items.count { it is BatchItem.Checked } ||
            summary.failed != items.count { it is BatchItem.Failed }
    )
        invalid()
    return VatBatch(items, summary)
}

internal fun Json.submission(): BatchSubmission {
    val id = this["batch_id"]?.let { uuid("batch_id") }
    val rejected = rows("rejected").map { it.child("error").itemError(it.text("vat_number")) }
    val accepted = integer("accepted")
    val total = integer("total")
    if (
        "batch_id" !in this ||
            total == 0 ||
            text("status") != (if (accepted == 0) "completed" else "pending") ||
            total != accepted + rejected.size ||
            (accepted == 0) != (id == null)
    )
        invalid()
    return BatchSubmission(id, text("status"), total, accepted, rejected)
}
