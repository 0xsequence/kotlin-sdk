package technology.polygon.omswallet.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal data class OMSWalletHttpResponse(
    val statusCode: Int,
    val body: String,
    val headers: Map<String, String>,
)

internal class OMSWalletHttpClient(
    appClient: OkHttpClient = OkHttpClient(),
) {
    // A redirect would take the signed headers to another address, so none is followed. A network
    // interceptor runs once a connection is made, which marks a call that may have sent something.
    private val okHttpClient =
        appClient
            .newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .addNetworkInterceptor { chain ->
                chain.request().tag(AtomicBoolean::class.java)?.set(true)
                chain.proceed(chain.request())
            }.build()

    suspend fun postJsonWithStatus(
        baseUrl: String,
        path: String,
        body: String,
        headers: Map<String, String>,
        /**
         * Bounds the whole call, including reading the response, by the SDK's remaining time; an
         * app client's shorter call timeout still applies. Null keeps the client's own timeouts.
         */
        timeoutMillis: Long? = null,
    ): OMSWalletHttpResponse =
        withContext(Dispatchers.IO) {
            val connected = AtomicBoolean()
            val request =
                Request
                    .Builder()
                    .url(joinUrl(baseUrl, path))
                    .tag(AtomicBoolean::class.java, connected)
                    .post(body.toRequestBody(jsonMediaType))
                    .apply {
                        headers.forEach { (name, value) -> addHeader(name, value) }
                    }.build()

            val call = okHttpClient.newCall(request)
            timeoutMillis?.let { remainingMillis ->
                // Zero means the client sets no call timeout.
                val clientCallTimeoutMillis = okHttpClient.callTimeoutMillis.toLong()
                val callTimeoutMillis =
                    if (clientCallTimeoutMillis > 0) minOf(clientCallTimeoutMillis, remainingMillis) else remainingMillis
                call.timeout().timeout(callTimeoutMillis, TimeUnit.MILLISECONDS)
            }
            // The call blocks this thread; cancelling the coroutine cancels it from another one.
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                continuation.resumeWith(runCatching { execute(call, connected) })
            }
        }

    private fun execute(
        call: Call,
        connected: AtomicBoolean,
    ): OMSWalletHttpResponse =
        try {
            call.execute().use { response ->
                val responseBody = response.body.string()
                OMSWalletHttpResponse(
                    statusCode = response.code,
                    body = responseBody,
                    headers = response.headers.associate { it.first.lowercase() to it.second },
                )
            }
        } catch (exception: IOException) {
            // The types leave out failures of an app interceptor that sends the request itself.
            val noConnection =
                exception is UnknownHostException || exception is ConnectException || exception is NoRouteToHostException
            // A retry that failed to connect may follow an attempt that was sent.
            if (noConnection && !connected.get()) exception.addSuppressed(RequestNeverSent())
            throw exception
        }

    private fun joinUrl(
        baseUrl: String,
        path: String,
    ): String = baseUrl.trimEnd('/') + "/" + path.trimStart('/')

    companion object {
        private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    }
}
