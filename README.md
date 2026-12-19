# Avatcado for Kotlin

<img src="https://www.avatcado.com/logo-512.png" width="64" height="64" alt="" />

[![CI](https://github.com/avatcado/avatcado-kotlin/actions/workflows/ci.yml/badge.svg)](https://github.com/avatcado/avatcado-kotlin/actions/workflows/ci.yml)
![JVM 17+](https://img.shields.io/badge/JVM-17%2B-126544)
[![MIT](https://img.shields.io/badge/license-MIT-126544)](LICENSE)

Validate VAT, Australian GST and EORI numbers, look up VAT rates, queue checks and verify signed webhooks with [Avatcado](https://www.avatcado.com). Each API call suspends, returns a typed outcome and follows the lifetime of the calling coroutine.

[API guide](docs/api.md) · [Checkout app](examples/checkout) · [Test numbers](https://docs.avatcado.com/test-mode) · [Compatibility](COMPATIBILITY.md) · [Changelog](CHANGELOG.md)

## Install

**0.1.0 is a release candidate.** Publication to the Avatcado Maven repository is pending. To try the candidate now, follow the [local build instructions](CONTRIBUTING.md#check-a-local-core). Once published, add the following to a server-side Kotlin/JVM build. If the project manages repositories centrally, put the repository block in `dependencyResolutionManagement` in `settings.gradle.kts`.

```kotlin-dsl
repositories {
    exclusiveContent {
        forRepository { maven { url = uri("https://www.avatcado.com/maven") } }
        filter { includeGroup("com.avatcado") }
    }
    mavenCentral()
}
dependencies { implementation("com.avatcado:avatcado-kotlin:0.1.0") }
```

Gradle fetches only the `com.avatcado` group from Avatcado. The JVM core arrives transitively. The build needs no account or repository credentials.

## Try it offline

```kotlin
import com.avatcado.kotlin.Avatcado
import com.avatcado.kotlin.testing.MockTransport
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    val offline = MockTransport(MockTransport.vat("DE111111111", valid = true))
    val api = Avatcado("avat_test_sdk_fixture", transport = offline)
    val result = api.vat.validate("DE111111111").getOrThrow()
    check(result.data.valid)
    offline.assertSatisfied()
}
```

The example uses a deterministic response and a synthetic key. The checkout app also covers a negative answer, malformed input and a registry outage. It never uses the network unless you explicitly pass `--test`.

## Make your first test request

[Create a free account](https://www.avatcado.com/sign-up), create an `avat_test_` key and set `AVATCADO_TEST_KEY` on the server. With the released package installed, run the example from this checkout.

```sh
./gradlew -p examples/checkout run --args=--test
```

Only the application in [Main.kt](examples/checkout/src/main/kotlin/checkout/Main.kt) reads `AVATCADO_TEST_KEY`. The client itself accepts a key explicitly or reads `AVATCADO_API_KEY`. Keep API keys on your server and out of mobile apps, source control and logs. Reuse an `Avatcado` instance across coroutines.

### Choose the next step from the outcome

```kotlin
import com.avatcado.kotlin.Avatcado
import com.avatcado.kotlin.AvatcadoError
import com.avatcado.kotlin.Outcome
import com.avatcado.kotlin.SourceStatus

suspend fun checkCustomer(api: Avatcado, number: String): String =
    when (val result = api.vat.validate(number)) {
        is Outcome.Success -> when {
            result.meta.stale -> "Review stale answer"
            result.meta.sourceStatus == SourceStatus.Fallback -> "Review national source"
            result.data.valid -> "Verified"
            else -> "Negative"
        }
        is Outcome.Failure -> when (result.error) {
            is AvatcadoError.InvalidInput -> "Correct the format"
            is AvatcadoError.Network, is AvatcadoError.Timeout,
            is AvatcadoError.Unavailable, is AvatcadoError.RateLimited -> "Try later"
            else -> "Check account and integration"
        }
    }
```

| Test value | Expected behavior |
| --- | --- |
| `DE111111111` | Completed, valid |
| `DE000000000` | Completed, negative |
| `DE123` | Invalid format |
| `DE999999999` | Registry unavailable |
| `DE666666666` and `DE777777777` | Short burst or monthly quota exceeded |

`Outcome.Success` contains `data`, typed `meta`, HTTP `status` and `rateLimit`. `Outcome.Failure` exposes a sealed `AvatcadoError` with a stable `code`, `status`, `requestId` and `rateLimit`. Use `getOrThrow()` when your boundary handles `AvatcadoException`. Cancellation propagates through a suspended call and any retry delay. An adapter that cancels its own exchange also stops the request without a retry. A cancelled operation can still have reached the server.

Contradictory source or cache information, incomplete batches and malformed job acknowledgements return `AvatcadoError.InvalidResponse`. The error retains the HTTP status and request ID. Unknown source statuses remain inspectable. Check for an explicitly live result before treating it as fresh.

## API at a glance

| Task | Suspending methods |
| --- | --- |
| VAT and Australian GST | `vat.validate`, `vat.validateBatch` |
| Async checks | `vat.submit`, `vat.submitBatch` |
| EORI | `eori.validate` |
| VAT rates | `rates.list`, `rates.get` |
| Webhook configuration | `webhooks.getConfig`, `putConfig`, `deleteConfig`, `test` |
| Delivery history | `webhooks.listDeliveries`, `getDelivery`, `replay` |

Omit `cache` and `fallback` for the server defaults. Supplying `requesterVatNumber` changes both defaults to off. Explicit `true` and `false` values are independent. Distinguish stale answers, national fallback, cached checks and fresh VIES consultations through the [response metadata](docs/api.md). A consultation number is optional and appears only if returned.

Batch results preserve order and duplicates. Match `BatchItem.Checked` and `BatchItem.Failed` individually. For queued jobs, store `data.requestId` or `data.batchId`, separate from the HTTP `meta.requestId`. Inspect immediately rejected entries in `data.rejected`. An all-rejected batch has no job ID and sends no callback.

## Verify signed callbacks

Use the original request bytes and the signing secret from the account configuration. Authenticate before parsing or acting on an event. In production, let the verifier read the current clock. Reject repeated signature or timestamp headers at your HTTP boundary.

```kotlin
import com.avatcado.kotlin.InvalidWebhookException
import com.avatcado.kotlin.WebhookEvent
import com.avatcado.kotlin.WebhookVerifier
import java.time.Instant

fun receive(
    body: ByteArray,
    headers: Map<String, String>,
    secret: String,
    now: Instant = Instant.now(),
): WebhookEvent? =
    try {
        WebhookVerifier.verify(body, headers, secret, now)
    } catch (_: InvalidWebhookException) {
        null
    }
```

Reject `null`. Use `ValidationCompleted.requestId`, `ValidationFailed.requestId` or `BatchCompleted.batchId` from the signed event to deduplicate jobs per account. Store the event and job key atomically before acknowledging it. Return 2xx promptly for accepted events and duplicates. Handle `Test` without recording a job and ignore unsupported `Unknown` events. Delivery IDs and timestamps can change on replay.

**Webhook settings are shared by live and test keys.** Testing and replaying deliveries can contact a real receiver. Async validation requires a live key, an enabled webhook and an eligible paid plan. Test keys cannot queue work.

## Reliability and offline tests

The defaults are 10 seconds per attempt, 30 seconds total and zero retries. Configure `timeout`, `totalTimeout`, `maxRetries` and `maxRetryDelay` using named arguments. Pass an opaque `requestId` to any method. Use `onAttempt` for durations, counts and retry decisions. Keep request IDs out of metric tags and avoid logging customer details, error text, keys, signatures and webhook URLs.

Use `MockTransport` for FIFO responses and call `assertSatisfied()` to detect missing or unexpected attempts. Supply custom `HttpResponse` values for arbitrary JSON or headers. The [API guide](docs/api.md) explains retry rules, error categories, custom transports and callback security.

## Develop

See [Contributing](CONTRIBUTING.md) to run tests, check the ABI, compile the README and install a locally packaged candidate into a clean application. Report vulnerabilities through [private disclosure](SECURITY.md).

Maintained by Remco de Jongh. [MIT license](LICENSE).
