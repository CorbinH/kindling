package io.github.inductiveautomation.kindling.livediagnostics

import io.github.inductiveautomation.kindling.livediagnostics.model.BundleStatus
import io.github.inductiveautomation.kindling.livediagnostics.model.CurrentPerformanceData
import io.github.inductiveautomation.kindling.livediagnostics.model.CurrentThreadData
import io.ktor.client.HttpClient
import io.ktor.client.call.NoTransformationFoundException
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.request
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentDisposition
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.IllegalHeaderValueException
import io.ktor.http.URLParserException
import io.ktor.http.contentLength
import io.ktor.http.contentType
import io.ktor.serialization.ContentConvertException
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.jvm.javaio.copyTo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.nio.channels.UnresolvedAddressException
import java.nio.file.Path
import java.security.GeneralSecurityException
import kotlin.io.path.createTempDirectory
import kotlin.io.path.div
import kotlin.io.path.outputStream

/**
 * A failed call to the gateway, with a [message] suitable for display to the end user.
 *
 * @param retryable false if repeating the same request can't be expected to help, e.g. a rejected API key.
 */
class GatewayApiException(
    override val message: String,
    cause: Throwable,
    val retryable: Boolean = true,
) : Exception(message, cause)

/**
 * The subset of the gateway's REST API used by the Live Diagnostics tool.
 *
 * All functions throw [GatewayApiException] on failure.
 */
class GatewayApi(url: String, private val token: String) {
    private val baseUrl = url.trimEnd('/')

    suspend fun generateBundle(): BundleStatus = call(GENERATE_BUNDLE, HttpMethod.Post)

    suspend fun bundleStatus(): BundleStatus = call(BUNDLE_STATUS)

    suspend fun performanceData(): CurrentPerformanceData = call(LIVE_PERF_DATA)

    suspend fun threadData(): CurrentThreadData = call(THREAD_EXECUTION_DATA)

    /**
     * Streams the gateway's current bundle to a new temporary file, keeping the name given to it by the gateway.
     */
    suspend fun downloadBundle(): Path = translateErrors {
        val tempDirectory = createTempDirectory("kindling-diagnostic-bundle").apply {
            toFile().deleteOnExit()
        }
        try {
            client.prepareRequest(baseUrl + DOWNLOAD_BUNDLE) {
                authorize()
                timeout {
                    // Bundles can be large, so only give up if the gateway stops sending data
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                }
            }.execute { response ->
                val bundle = tempDirectory / response.fileName()
                // Files are deleted in reverse order, so this happens before deleting the directory
                bundle.toFile().deleteOnExit()
                val received = bundle.outputStream().use { output ->
                    response.bodyAsChannel().copyTo(output)
                }
                // A dropped connection just looks like the end of the response
                val expected = response.contentLength()
                if (expected != null && received != expected) {
                    throw IOException("received $received of $expected bytes")
                }
                bundle
            }
        } catch (e: Throwable) {
            tempDirectory.toFile().deleteRecursively()
            throw e
        }
    }

    private fun HttpResponse.fileName(): String {
        val suggested = headers[HttpHeaders.ContentDisposition]
            ?.let(ContentDisposition::parse)
            ?.parameter(ContentDisposition.Parameters.FileName)
        // The name includes the gateway's own name, which can contain characters that aren't allowed in file names
        return suggested?.replace(ILLEGAL_FILENAME_CHARACTERS, "_")?.takeIf { it.endsWith(".zip") }
            ?: "diagnostic_bundle.zip"
    }

    private suspend inline fun <reified T> call(
        path: String,
        httpMethod: HttpMethod = HttpMethod.Get,
    ): T = translateErrors {
        client.request(baseUrl + path) {
            method = httpMethod
            authorize()
        }.body<T>()
    }

    private fun HttpRequestBuilder.authorize() {
        contentType(ContentType.Application.Json)
        header("X-Ignition-API-Token", token)
    }

    companion object {
        private const val GENERATE_BUNDLE = "/data/api/v1/diagnostics/bundle/generate"
        private const val BUNDLE_STATUS = "/data/api/v1/diagnostics/bundle/status"
        private const val DOWNLOAD_BUNDLE = "/data/api/v1/diagnostics/bundle/download"
        private const val THREAD_EXECUTION_DATA = "/data/api/v1/systemPerformance/threads"
        private const val LIVE_PERF_DATA = "/data/api/v1/systemPerformance/currentGauges"

        private val ILLEGAL_FILENAME_CHARACTERS = """[\\/:*?"<>|]""".toRegex()

        private val client by lazy {
            HttpClient(CIO) {
                expectSuccess = true
                install(HttpTimeout) {
                    connectTimeoutMillis = 10_000
                    requestTimeoutMillis = 15_000
                    socketTimeoutMillis = 30_000
                }
                install(ContentNegotiation) {
                    json(
                        Json {
                            isLenient = true
                            ignoreUnknownKeys = true
                            coerceInputValues = true
                        },
                    )
                }
            }
        }

        private suspend fun <T> translateErrors(block: suspend () -> T): T = try {
            withContext(Dispatchers.IO) { block() }
        } catch (e: CancellationException) {
            throw e
        } catch (e: ResponseException) {
            val status = e.response.status
            throw when (status) {
                // Keys require a secure connection by default, and fail in the same way as a wrong key without one
                HttpStatusCode.Unauthorized -> GatewayApiException(
                    "The gateway did not accept the API key. Check that the key is correct, and use an " +
                        "https:// URL if the key requires a secure connection.",
                    e,
                    retryable = false,
                )
                HttpStatusCode.Forbidden -> GatewayApiException(
                    "The API key does not have permission to do this. Live values need read access to the " +
                        "gateway, and bundles need write access.",
                    e,
                    retryable = false,
                )
                else -> GatewayApiException("The gateway returned an error: $status", e)
            }
        } catch (e: ContentConvertException) {
            throw GatewayApiException(UNEXPECTED_RESPONSE, e)
        } catch (e: SerializationException) {
            throw GatewayApiException(UNEXPECTED_RESPONSE, e)
        } catch (e: NoTransformationFoundException) {
            throw GatewayApiException(UNEXPECTED_RESPONSE, e)
        } catch (e: UnresolvedAddressException) {
            throw GatewayApiException("Could not find the gateway. Check the URL.", e)
        } catch (e: HttpRequestTimeoutException) {
            throw GatewayApiException(TOO_SLOW, e)
        } catch (e: SocketTimeoutException) {
            throw GatewayApiException(TOO_SLOW, e)
        } catch (e: ConnectException) {
            throw GatewayApiException("Could not connect to the gateway. Check the URL and that it is running.", e)
        } catch (e: GeneralSecurityException) {
            throw GatewayApiException("The gateway's security certificate is not trusted by this computer.", e, retryable = false)
        } catch (e: IOException) {
            throw GatewayApiException("Lost contact with the gateway: ${e.message ?: e::class.simpleName}", e)
        } catch (e: URLParserException) {
            throw GatewayApiException("The URL is not valid.", e, retryable = false)
        } catch (e: IllegalHeaderValueException) {
            throw GatewayApiException("The API key contains invalid characters.", e, retryable = false)
        }

        private const val TOO_SLOW = "The gateway took too long to respond."
        private const val UNEXPECTED_RESPONSE =
            "The gateway sent an unexpected response. Check that the URL points to an Ignition 8.3+ gateway."
    }
}
