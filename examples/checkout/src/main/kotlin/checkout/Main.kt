package checkout

import com.avatcado.kotlin.Avatcado
import com.avatcado.kotlin.AvatcadoError
import com.avatcado.kotlin.Outcome
import com.avatcado.kotlin.SourceStatus
import com.avatcado.kotlin.testing.MockTransport
import kotlinx.coroutines.runBlocking

// This application assigns a verification status. Keep tax decisions in your business rules.
private enum class Review {
    VERIFIED,
    NEGATIVE,
    EDIT_NUMBER,
    REVIEW_SOURCE,
    TRY_LATER,
    CONTACT_SUPPORT,
}

private suspend fun review(api: Avatcado, number: String): Review =
    when (val result = api.vat.validate(number)) {
        is Outcome.Success ->
            when {
                result.meta.stale ||
                    result.meta.sourceStatus is SourceStatus.Fallback ||
                    result.meta.sourceStatus is SourceStatus.Unknown -> Review.REVIEW_SOURCE
                result.data.valid -> Review.VERIFIED
                else -> Review.NEGATIVE
            }
        is Outcome.Failure ->
            when (result.error) {
                is AvatcadoError.InvalidInput -> Review.EDIT_NUMBER
                is AvatcadoError.Network,
                is AvatcadoError.Timeout,
                is AvatcadoError.Unavailable,
                is AvatcadoError.RateLimited -> Review.TRY_LATER
                else -> Review.CONTACT_SUPPORT
            }
    }

fun main(args: Array<String>) = runBlocking {
    when (args.toList()) {
        emptyList<String>() -> {
            val offline =
                MockTransport(
                    MockTransport.vat("DE111111111", valid = true),
                    MockTransport.vat("DE000000000", valid = false),
                    MockTransport.failure(422, "invalid_vat_format"),
                    MockTransport.failure(503, "upstream_unavailable"),
                )
            val client = Avatcado("avat_test_sdk_fixture", transport = offline)
            for (number in listOf("DE111111111", "DE000000000", "DE123", "DE999999999")) {
                println(review(client, number))
            }
            offline.assertSatisfied()
        }
        listOf("--test") -> {
            val key = requireNotNull(System.getenv("AVATCADO_TEST_KEY")) { "Set AVATCADO_TEST_KEY" }
            require(key.startsWith("avat_test_")) { "Use a test key" }
            println(review(Avatcado(key), "DE111111111"))
        }
        else -> error("Usage: checkout [--test]")
    }
}
