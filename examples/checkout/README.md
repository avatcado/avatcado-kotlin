# Checkout review

The application accepts four synthetic VAT checks and prints `VERIFIED`, `NEGATIVE`, `EDIT_NUMBER` and `TRY_LATER` in order. It sends stale, national fallback and unknown source statuses for review. The caller decides how those outcomes affect an order.

After the SDK is available in the [Avatcado Maven repository](https://www.avatcado.com/maven), run `./gradlew -p examples/checkout run` from the repository root. Until then, the [clean installation check](../../CONTRIBUTING.md#check-a-local-core) builds the same application against the local candidate.

To exercise the test service, supply an `avat_test_` key through `AVATCADO_TEST_KEY` and append `--args=--test`. The application rejects other key prefixes and sends just one synthetic validation.
