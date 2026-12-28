package io.github.inductiveautomation.kindling.livediagnostics

import io.github.inductiveautomation.kindling.livediagnostics.model.BundleStatus
import io.github.inductiveautomation.kindling.livediagnostics.model.CurrentPerformanceData
import io.github.inductiveautomation.kindling.livediagnostics.model.CurrentThreadData
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.RedirectResponseException
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.request
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentDisposition
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.IllegalHeaderValueException
import io.ktor.http.URLParserException
import io.ktor.http.contentLength
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.jvm.javaio.copyTo
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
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
    cause: Throwable? = null,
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
                header(TOKEN_HEADER, token)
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
            header(TOKEN_HEADER, token)
        }.body<T>()
    }

    companion object {
        private const val TOKEN_HEADER = "X-Ignition-API-Token"

        private const val GENERATE_BUNDLE = "/data/api/v1/diagnostics/bundle/generate"
        private const val BUNDLE_STATUS = "/data/api/v1/diagnostics/bundle/status"
        private const val DOWNLOAD_BUNDLE = "/data/api/v1/diagnostics/bundle/download"
        private const val THREAD_EXECUTION_DATA = "/data/api/v1/systemPerformance/threads"
        private const val LIVE_PERF_DATA = "/data/api/v1/systemPerformance/currentGauges"

        private val ILLEGAL_FILENAME_CHARACTERS = """[\\/:*?"<>|]""".toRegex()

        private val client by lazy {
            HttpClient(CIO) {
                expectSuccess = true
                // Following a redirect could send the API key to a different server
                followRedirects = false
                install(HttpTimeout) {
                    connectTimeoutMillis = 10_000
                    requestTimeoutMillis = 15_000
                    socketTimeoutMillis = 30_000
                }
                install(ContentNegotiation) {
                    json(
                        Json {
                            ignoreUnknownKeys = true
                            coerceInputValues = true
                        },
                    )
                }
            }
        }

        private const val TOO_SLOW = "The gateway took too long to respond."
        private const val UNEXPECTED_RESPONSE =
            "The gateway sent an unexpected response. Check that the URL has the right port, that it correctly " +
                "starts with http:// or https://, and that the gateway is version 8.3 or later."

        private suspend fun <T> translateErrors(block: suspend () -> T): T = try {
            withContext(Dispatchers.IO) { block() }
        } catch (e: Exception) {
            // Not a failure if the caller was cancelled
            currentCoroutineContext().ensureActive()
            throw e.toGatewayApiException()
        }

        private fun Exception.toGatewayApiException(): GatewayApiException = when (this) {
            is ResponseException -> toGatewayApiException()

            is URLParserException -> GatewayApiException("The URL is not valid.", this, retryable = false)

            is IllegalHeaderValueException ->
                GatewayApiException("The API key contains invalid characters.", this, retryable = false)

            is UnresolvedAddressException ->
                GatewayApiException("Could not find the gateway. Check the URL.", this)

            is HttpRequestTimeoutException, is SocketTimeoutException -> GatewayApiException(TOO_SLOW, this)

            is ConnectException ->
                GatewayApiException("Could not connect to the gateway. Check the URL and that it is running.", this)

            is GeneralSecurityException -> GatewayApiException(
                "The gateway's security certificate is not trusted by this computer.",
                this,
                retryable = false,
            )

            is IOException -> {
                val timedOut = generateSequence(cause) { it.cause }.any { it is SocketTimeoutException }
                val details = message?.let { ": $it" } ?: "."
                GatewayApiException(if (timedOut) TOO_SLOW else "The request to the gateway failed$details", this)
            }

            // The HTTP client throws many types of exception if the response isn't valid HTTP, TLS or JSON
            else -> GatewayApiException(UNEXPECTED_RESPONSE, this, retryable = false)
        }

        private fun ResponseException.toGatewayApiException(): GatewayApiException {
            val status = response.status
            val message = when {
                // Keys require a secure connection by default, and fail in the same way as a wrong key without one
                status == HttpStatusCode.Unauthorized ->
                    "The gateway did not accept the API key. Check that the key is correct, and use the gateway's " +
                        "https:// URL if the key requires a secure connection."

                status == HttpStatusCode.Forbidden ->
                    "The API key does not have permission to do this. Live values need read access to the gateway, " +
                        "and bundles need write access."

                status == HttpStatusCode.NotFound -> UNEXPECTED_RESPONSE

                this is RedirectResponseException ->
                    "The gateway redirected the request. If it requires a secure connection, use its https:// URL."

                else -> return GatewayApiException("The gateway returned an error: $status", this)
            }
            return GatewayApiException(message, this, retryable = false)
        }
    }
}
