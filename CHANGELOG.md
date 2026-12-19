# Changelog

## Unreleased

## 0.1.0

* Added a Kotlin/JVM client with suspending methods for VAT, Australian GST, EORI, rates, batches and all webhook management operations.
* Added sealed outcomes and typed callback events, coroutine cancellation, bounded retries, request tracing and rate limit metadata.
* Added deterministic test replies, a checkout application and clean Maven installation checks.
* Preserve cancellation from custom exchanges and isolate failures in attempt callbacks.
* Validate response provenance, batch counts, webhook evidence and approved error links. Check the JVM core before use and again at gateway handoff.
