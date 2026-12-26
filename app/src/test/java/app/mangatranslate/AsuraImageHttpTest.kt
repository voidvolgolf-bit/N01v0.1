package app.mangatranslate

import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Test

class AsuraImageHttpTest {
    private fun request(server: MockWebServer): Request = Request.Builder()
        .url(server.url("/page.webp").newBuilder()
            .fragment("{\"tiles\":[0],\"tileCols\":1,\"tileRows\":1}").build())
        .build()

    @Test
    fun retriesRateLimitBeforeImageDecoding() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(429).setBody("not an image"))
            server.enqueue(MockResponse().setResponseCode(403).setBody("forbidden"))
            AsuraScansApi.imageHttpClient().newCall(request(server)).execute().use {
                assertEquals(403, it.code)
            }
            assertEquals(2, server.requestCount)
        }
    }

    @Test
    fun longRetryAfterIsNotRetriedImmediately() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(503).setHeader("Retry-After", "60").setBody("busy"))
            AsuraScansApi.imageHttpClient().newCall(request(server)).execute().use {
                assertEquals(503, it.code)
            }
            assertEquals(1, server.requestCount)
        }
    }

    @Test
    fun permanentHttpErrorsRemainHttpErrors() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(404).setBody("not found"))
            AsuraScansApi.imageHttpClient().newCall(request(server)).execute().use {
                assertEquals(404, it.code)
            }
            assertEquals(1, server.requestCount)
        }
    }
}
