# Kotlin API guide

Import `com.avatcado.kotlin` from a Kotlin/JVM service. Every HTTP method suspends and takes an optional final `requestId: String?`. Omit the ID to generate a trace or pass an opaque value without customer data. A returned `Outcome.Success<T, M>` carries typed `data` and `meta`, the HTTP status and parsed quota headers. A failure carries an `AvatcadoError`. The [general API documentation](https://docs.avatcado.com) describes plans, country coverage and test mode.

## Registry checks

| Call | Data | Metadata |
| --- | --- | --- |
| `vat.validate(vatNumber)` | `VatValidation` | `VatMeta` |
| `vat.validateBatch(vatNumbers)` | `VatBatch` | `BatchMeta` |
| `vat.submit(vatNumber)` | `Submission` | `RequestMeta` |
| `vat.submitBatch(vatNumbers)` | `BatchSubmission` | `RequestMeta` |
| `eori.validate(eoriNumber, cache)` | `EoriValidation` | `EoriMeta` |
| `rates.list()` | `List<VatRates>` | `RatesMeta` with a count |
| `rates.get(countryCode)` | `VatRates` | `RequestMeta` |

All four VAT methods also support `requesterVatNumber`, `cache` and `fallback`. A null option is omitted. Both flags default to off on the server when a requester is supplied. Pass `true` or `false` to override each independently. Use `cache = false` and `fallback = false` when you need a fresh VIES response. EORI supports the cache option alone. Rates are `BigDecimal` percentages, so `21` represents 21 percent.

For a completed check distinguish the following.

* `data.valid == false` is a negative registry answer. A malformed number and a registry outage are failures.
* `company` and its `address` can be absent, even on a valid result. Only the server can supply a `consultationNumber`.
* Inspect `meta.source`, `sourceStatus`, `cached`, `cachedAt` and `stale` together. A cached answer may be stale during an outage. `SourceStatus.Fallback` indicates a national source. A valid fallback answer does not establish a fresh VIES consultation. Review `SourceStatus.Unknown.value` before relying on a new status.
* Keep the server timestamp `requestedAt` and the trace `meta.requestId` separate from business identifiers. Time values use `java.time.Instant`. Durations use `kotlin.time.Duration`.

A synchronous batch accepts up to 50 numbers. Match `BatchItem.Checked` for a completed response, including a negative result, or `BatchItem.Failed` for an error. Read `summary.total`, `succeeded` and `failed` separately from the number of positive answers.

A queued check responds before registry processing. Correlate a single job using `Submission.requestId`, or a batch using `BatchSubmission.batchId`. A null batch ID means no items were accepted and no callback follows. Review each `rejected` entry immediately. Test keys cannot queue work.

## Webhook configuration and history

One account configuration serves all keys. Restrict changes to trusted backend operations. Both test delivery and replay can make an outbound request. Confirm the destination before sending anything. These methods return `RequestMeta` alongside the data.

| Method | Result | Detail |
| --- | --- | --- |
| `getConfig()` | `WebhookConfig` | Contains the signing secret. Store it privately. |
| `putConfig(url, enabled)` | `WebhookConfig` | Omit `enabled` to enable the URL, even on update. |
| `deleteConfig()` | `DeletedWebhook` | Removes the configuration and secret. History remains. |
| `test()` | `WebhookAttempt` | Check `success` and the receiver's nullable `statusCode` even on HTTP 200. |
| `listDeliveries(limit, cursor, status)` | `DeliveryPage` | Newest first. Limit 1 through 50, default 20. Use `DeliveryStatus.SUCCESS` or `FAILED` and keep the filter while paging with `nextCursor`. |
| `getDelivery(id)` | `WebhookDelivery` | Sensitive historical payload, headers and response body. |
| `replay(id)` | `WebhookAttempt` | Sends the event to the current endpoint. Deduplicate using the signed job identifier. |

### Receive an event

The [verified README handler](../README.md#verify-signed-callbacks) accepts a byte array, headers and a signing secret. Preserve the exact bytes at the HTTP boundary. Reject duplicate security headers before converting to a map. Verification authenticates the timestamp and body with HMAC-SHA256. The default tolerance is five minutes in either direction. A complete current `X-Avatcado-` or legacy `X-Vatly-` header pair is required.

Match `WebhookEvent.ValidationCompleted`, `ValidationFailed`, `BatchCompleted`, `Test` or `Unknown`. A failed validation carries a typed `ItemError`. Batch callbacks may contain successes and failures with partial historical metadata. The signed body determines the event type. A header or delivery ID alone cannot authorize processing. Insert a unique record for the account and signed job identifier before returning success. Acknowledge duplicates and process saved work separately. See [delivery behavior](https://docs.avatcado.com/webhooks).

## Failures and cancellation

| Category | Suggested response |
| --- | --- |
| `InvalidInput` | Correct the input. Read `info.issues` for field details. |
| `Unauthorized`, `Forbidden` | Check authentication, plan and test mode. |
| `NotFound` | Check the requested resource or saved configuration. |
| `RateLimited` | Distinguish a burst rejection from exhausted monthly quota. |
| `Network`, `Timeout`, `Unavailable` | Defer the decision and check whether an attempted write already succeeded. |
| `InvalidResponse`, `Other` | Investigate with a trace ID. Avoid treating the check as negative. |

Inspect `error.code` and `error.status`. Local failures have status zero. `error.info` can include `validationId`, `message`, `docsUrl`, submitted numbers, `plan`, `limit`, `resetsAt` and `upgradeUrl`. Treat these values as sensitive and untrusted. Invalid local arguments can raise `IllegalArgumentException` before dispatch. `getOrThrow()` converts only a failure to `AvatcadoException`. Coroutine cancellation propagates to the original HTTP exchange or retry delay.

The client defaults to `https://api.avatcado.com`. For isolated tests it also accepts `http://127.0.0.1:PORT`. Set `timeout` per attempt and `totalTimeout` for all attempts including waits. The defaults are ten and thirty seconds. `maxRetries` accepts zero through ten and defaults to zero. `maxRetryDelay` defaults to five seconds. A required wait exceeding either the cap or remaining budget ends retries. Reads can retry network failures, timeouts, 502, 503 or 504. A write can retry only an explicit `429 burst_limit_exceeded` refusal before dispatch. Never blindly repeat a submission or delivery after an ambiguous failure.

Rate limits expose nullable `limit`, `remaining`, `reset`, `burstLimit`, `burstRemaining` and `retryAfter`. `onAttempt` receives a one-based attempt number, operation, status, code, request ID, elapsed time and retry decision. Keep callbacks fast and thread-safe. Avoid including raw identifiers, dynamic messages and customer data in traces or metric tags.

## Customize HTTP and tests

Use one `com.avatcado.kotlin.testing.MockTransport` per test. It returns queued replies, counts calls and keeps no request history. An extra request fails locally. `assertSatisfied()` detects missing or extra attempts. `MockTransport.vat` supplies a deterministic result. `MockTransport.failure` supplies a structured error. For other cases construct an `HttpResponse` with status, body and optional headers.

Implement `Transport.send` for one cancellable exchange. Honor the supplied timeout and return all HTTP statuses, including errors. Avoid redirects and extra retries. The request URI, body and headers can contain confidential material. The built-in transport uses the JDK HTTP client. See the [request tests](../src/test/kotlin/com/avatcado/kotlin/ValidationTest.kt) for an injected implementation.
