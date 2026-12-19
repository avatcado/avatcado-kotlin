import com.avatcado.kotlin.*
import com.avatcado.kotlin.testing.MockTransport
import java.io.File
import java.time.Instant
import kotlinx.coroutines.runBlocking

fun main() = runBlocking {
    docs0.main()
    val replies =
        MockTransport(
            MockTransport.vat("DE111111111", valid = true),
            MockTransport.vat("DE000000000", valid = false),
            MockTransport.failure(422, "invalid_vat_format"),
            MockTransport.failure(503, "upstream_unavailable"),
        )
    val api = Avatcado("avat_test_sdk_fixture", transport = replies)
    check(docs1.checkCustomer(api, "DE111111111") == "Verified")
    check(docs1.checkCustomer(api, "DE000000000") == "Negative")
    check(docs1.checkCustomer(api, "DE123") == "Correct the format")
    check(docs1.checkCustomer(api, "DE999999999") == "Try later")
    replies.assertSatisfied()
    val body = File("event.json").readBytes()
    val headers =
        File("headers.txt").readLines().associate {
            it.substringBefore('=') to it.substringAfter('=')
        }
    val secret = File("secret.txt").readText()
    val clock = Instant.ofEpochSecond(headers.getValue("x-avatcado-timestamp").toLong())
    val event = docs2.receive(body, headers, secret, clock)
    check(event is WebhookEvent.ValidationCompleted)
    check(docs2.receive(body + 32.toByte(), headers, secret, clock) == null)
    check(docs2.receive(body, headers, secret, clock.plusSeconds(301)) == null)
    println("README checks passed")
}
