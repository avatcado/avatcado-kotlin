package com.avatcado.kotlin

import com.avatcado.core.WireJson
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

internal class GatewayTest {
    @TempDir lateinit var directory: Path

    private fun runGateway(origin: String?, succeeds: Boolean) {
        val process =
            ProcessBuilder(
                    Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-cp",
                    System.getProperty("gateway.cp"),
                    "com.avatcado.gateway.GatewayCheck",
                )
                .apply {
                    environment().clear()
                    if (origin != null) environment()["AVATCADO_BASE_URL"] = origin
                    directory(directory.toFile())
                    redirectErrorStream(true)
                }
                .start()
        try {
            assertTrue(process.waitFor(24, TimeUnit.SECONDS))
            val output = process.inputStream.bufferedReader().use { it.readText().trim() }
            assertEquals("Kotlin gateway checks " + if (succeeds) "passed" else "failed", output)
            assertEquals(if (succeeds) 0 else 1, process.exitValue())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    @Test
    fun `missing gateway or invalid origin fails before any fixture request`() {
        for (origin in
            listOf(
                null,
                "https://api.avatcado.com",
                "http://127.0.0.1:0",
                "http://127.0.0.1:1/path",
            )) {
            runGateway(origin, false)
        }
    }

    @Test
    fun `the runner submits all cases before the first response and checks callbacks`() {
        val fixture = WireJson.write(corpus)
        directory.resolve("contract.json").toFile().writeBytes(fixture)
        val byId = examples.associateBy {
            it.child("request").child("headers").text("x-request-id")
        }
        val seen = ConcurrentHashMap.newKeySet<String>()
        val barrier = CountDownLatch(53)
        val workers = Executors.newFixedThreadPool(53)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 80)
        server.executor = workers
        server.createContext("/") { exchange ->
            exchange.use {
                check(it.requestHeaders.getFirst("authorization") == "Bearer avat_test_sdk_fixture")
                val path = it.requestURI.toString()
                val status: Int
                val payload: ByteArray
                if (path == "/__sdk/callbacks") {
                    check(barrier.count == 0L)
                    status = 200
                    payload =
                        WireJson.write(
                            examples.flatMap { sample ->
                                if ("callbacks" in sample) sample.rows("callbacks") else emptyList()
                            }
                        )
                } else {
                    val trace = it.requestHeaders.getFirst("x-request-id")
                    check(seen.add(trace))
                    val sample = byId.getValue(trace)
                    val request = sample.child("request")
                    check(request["method"] == it.requestMethod && request["path"] == path)
                    val bytes = it.requestBody.readBytes()
                    if ("body" in request) check(request["body"] == WireJson.readObject(bytes))
                    else check(bytes.isEmpty())
                    barrier.countDown()
                    check(barrier.await(10, TimeUnit.SECONDS))
                    val response = sample.child("response")
                    status = response.integer("status")
                    payload = WireJson.write(response.child("body"))
                    response.child("headers").strings().forEach { (k, v) ->
                        it.responseHeaders.add(k, v)
                    }
                }
                it.sendResponseHeaders(status, payload.size.toLong())
                it.responseBody.write(payload)
            }
        }
        try {
            server.start()
            runGateway("http://127.0.0.1:${server.address.port}", true)
            assertEquals<Set<String>>(byId.keys, seen)
        } finally {
            server.stop(0)
            workers.shutdownNow()
        }
    }
}
