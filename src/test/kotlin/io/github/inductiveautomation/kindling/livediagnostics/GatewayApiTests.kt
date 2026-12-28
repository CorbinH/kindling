package io.github.inductiveautomation.kindling.livediagnostics

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import io.github.inductiveautomation.kindling.livediagnostics.model.BundleState
import io.github.inductiveautomation.kindling.livediagnostics.model.BundleStatus
import io.github.inductiveautomation.kindling.livediagnostics.model.CurrentPerformanceData
import io.github.inductiveautomation.kindling.livediagnostics.model.CurrentThreadData
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.time.Duration.Companion.milliseconds

class GatewayApiTests :
    FunSpec(
        {
            lateinit var server: HttpServer
            lateinit var api: GatewayApi

            fun respond(path: String, handler: HttpExchange.() -> Unit) {
                server.createContext("/data/api/v1/$path") { exchange -> exchange.use(handler) }
            }

            fun HttpExchange.send(body: String, status: Int = 200, contentType: String = "application/json") {
                responseHeaders.add("Content-Type", contentType)
                sendResponseHeaders(status, body.length.toLong())
                responseBody.write(body.toByteArray())
            }

            beforeTest {
                server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
                server.start()
                api = GatewayApi("http://127.0.0.1:${server.address.port}/", "name:secret")
            }

            afterTest {
                server.stop(0)
            }

            context("Responses from a real 8.3.11 gateway") {
                test("Performance data") {
                    respond("systemPerformance/currentGauges") {
                        send("""{"cpu":25.263157894736842,"heapMemory":3.50007544E8,"maxMemory":1073741824}""")
                    }
                    api.performanceData() shouldBe CurrentPerformanceData(25.263157894736842, 350007544.0, 1073741824.0)
                }

                test("Thread data") {
                    respond("systemPerformance/threads") {
                        send("""{"running":23,"waiting":26,"timedWaiting":38,"blocked":0}""")
                    }
                    api.threadData() shouldBe CurrentThreadData(running = 23, waiting = 26, timedWaiting = 38, blocked = 0)
                }

                test("Generating a bundle") {
                    var method: String? = null
                    respond("diagnostics/bundle/generate") {
                        method = requestMethod
                        send("""{"state":"Generating"}""")
                    }
                    api.generateBundle() shouldBe BundleStatus(BundleState.Generating)
                    method shouldBe "POST"
                }

                test("Bundle status") {
                    var response = """{"state":"Invalid"}"""
                    respond("diagnostics/bundle/status") { send(response) }

                    api.bundleStatus() shouldBe BundleStatus(BundleState.Invalid)
                    response = """{"state":"Valid","fileSize":80258}"""
                    api.bundleStatus() shouldBe BundleStatus(BundleState.Valid)
                }
            }

            test("Unrecognized bundle states are tolerated") {
                respond("diagnostics/bundle/status") { send("""{"state":"SomethingNew"}""") }
                api.bundleStatus().state shouldBe BundleState.Unknown
            }

            test("API key is sent with every request") {
                val tokens = mutableListOf<String?>()
                respond("diagnostics/bundle") {
                    tokens += requestHeaders.getFirst("X-Ignition-API-Token")
                    send("{}")
                }
                api.generateBundle()
                api.bundleStatus()
                api.downloadBundle()
                tokens shouldBe List(3) { "name:secret" }
            }

            context("Bundle downloads") {
                suspend fun download(contentDisposition: String?): Path {
                    respond("diagnostics/bundle/download") {
                        if (contentDisposition != null) responseHeaders.add("Content-Disposition", contentDisposition)
                        send("zip contents", contentType = "application/zip")
                    }
                    return api.downloadBundle()
                }

                test("Keep the name given by the gateway") {
                    val bundle = download("attachment; filename=Ignition_diagnostics_20261228-2216.zip")
                    bundle.name shouldBe "Ignition_diagnostics_20261228-2216.zip"
                    bundle.readText() shouldBe "zip contents"
                }

                test("Replace characters that aren't allowed in file names") {
                    download("attachment; filename=Line 1: A/B.zip").name shouldBe "Line 1_ A_B.zip"
                }

                test("Can't be written outside of the temporary directory") {
                    download("attachment; filename=../../bundle.zip").name shouldBe ".._.._bundle.zip"
                }

                test("Fall back to a default name") {
                    download(null).name shouldBe "diagnostic_bundle.zip"
                }

                test("Fail if the connection is lost partway through") {
                    respond("diagnostics/bundle/download") {
                        sendResponseHeaders(200, 1000)
                        responseBody.write(ByteArray(10))
                        responseBody.flush()
                    }
                    shouldThrow<GatewayApiException> { api.downloadBundle() }.retryable shouldBe true
                }
            }

            context("Errors") {
                suspend fun errorFor(status: Int, body: String = ""): GatewayApiException {
                    respond("diagnostics/bundle/generate") { send(body, status, "text/html") }
                    return shouldThrow { api.generateBundle() }
                }

                test("Rejected API key") {
                    val error = errorFor(401)
                    error.message shouldContain "did not accept the API key"
                    error.retryable shouldBe false
                }

                test("Missing permissions") {
                    val error = errorFor(403)
                    error.message shouldContain "does not have permission"
                    error.retryable shouldBe false
                }

                test("Redirects aren't followed") {
                    respond("diagnostics/bundle/status") {
                        responseHeaders.add("Location", "/data/api/v1/elsewhere")
                        send("", 302)
                    }
                    respond("elsewhere") { send("{}") }
                    val error = shouldThrow<GatewayApiException> { api.bundleStatus() }
                    error.message shouldContain "redirected"
                    error.retryable shouldBe false
                }

                test("Gateways without this API") {
                    errorFor(404).message shouldContain "8.3 or later"
                }

                test("Server errors can be retried") {
                    val error = errorFor(503)
                    error.message shouldContain "503"
                    error.retryable shouldBe true
                }

                test("Something other than JSON") {
                    errorFor(200, "<html></html>").message shouldContain "unexpected response"
                }

                test("https:// URL for an http:// port") {
                    val error = shouldThrow<GatewayApiException> {
                        GatewayApi("https://127.0.0.1:${server.address.port}", "").bundleStatus()
                    }
                    error.message shouldContain "http:// or https://"
                }

                test("Gateway that isn't running") {
                    val unusedPort = ServerSocket(0).use { it.localPort }
                    val error = shouldThrow<GatewayApiException> {
                        GatewayApi("http://127.0.0.1:$unusedPort", "").bundleStatus()
                    }
                    error.message shouldContain "Could not connect"
                    error.retryable shouldBe true
                }
            }

            test("Cancellation isn't reported as an error") {
                val finished = CountDownLatch(1)
                respond("diagnostics/bundle/status") { finished.await() }
                try {
                    withTimeoutOrNull(250.milliseconds) {
                        api.bundleStatus()
                    } shouldBe null
                } finally {
                    finished.countDown()
                }
            }
        },
    )
