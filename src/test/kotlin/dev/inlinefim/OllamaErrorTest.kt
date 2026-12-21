package dev.inlinefim

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.Executors

/**
 * The non-200 path used to be a silent `return`, which made the commonest
 * first-run failure -- Ollama up, model never pulled -- look exactly like the
 * plugin having nothing to say. It now throws, and the provider turns that into
 * a balloon naming the cause.
 *
 * Worth a test because the whole value of the change is in the detail reaching
 * the user. A version that threw an exception with an empty message would still
 * pass a "does it throw" check and tell the user nothing.
 *
 * Stub HttpServer rather than Ollama, same as CancellationTest, so it runs
 * offline and in CI.
 */
class OllamaErrorTest {

    private fun respondWith(status: Int, body: String): String {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/api/generate") { exchange ->
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.executor = Executors.newSingleThreadExecutor()
        server.start()
        return "http://127.0.0.1:${server.address.port}/api/generate"
    }

    @Test
    fun `a 404 carries the model name and Ollama's own reason`() = runBlocking {
        val url = respondWith(404, """{"error":"model 'nope:1b' not found, try pulling it first"}""")

        try {
            OllamaFim.stream("prompt", model = "nope:1b", url = url).toList()
            fail("expected OllamaHttpException, but the flow completed")
        } catch (e: OllamaHttpException) {
            assertEquals(404, e.status)
            assertEquals("nope:1b", e.model)
            // The detail is the point: this is the text the user is shown.
            assertTrue("detail was '${e.detail}'", e.detail.contains("not found"))
        }
        Unit
    }

    @Test
    fun `a non-JSON error body is still reported, not discarded`() = runBlocking {
        // A reverse proxy or the wrong port answering returns HTML, not JSON.
        val url = respondWith(502, "<html><body>Bad Gateway</body></html>")

        try {
            OllamaFim.stream("prompt", url = url).toList()
            fail("expected OllamaHttpException, but the flow completed")
        } catch (e: OllamaHttpException) {
            assertEquals(502, e.status)
            assertTrue(
                "a non-JSON body should not be thrown away, got '${e.detail}'",
                e.detail.contains("Bad Gateway"),
            )
        }
        Unit
    }
}
