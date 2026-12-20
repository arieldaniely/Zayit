package io.github.kdroidfilter.seforimapp.features.sourceassistant

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import java.net.InetSocketAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ModelDirectoryTest {
    @Test
    fun googleRootAndFullUrlsUseTheCompatibilityApi() {
        val root = "https://generativelanguage.googleapis.com"
        for (url in listOf(root, "$root/v1beta", "$GEMINI_BASE/", "$GEMINI_BASE/chat/completions")) {
            assertEquals("$GEMINI_BASE/chat/completions", completionUri(url).toString())
            assertEquals("$GEMINI_BASE/models", modelsUri(url).toString())
            assertEquals(ModelProvider.GEMINI, ModelProvider.identify(url))
        }
        for (provider in ModelProvider.entries) {
            assertEquals("${provider.endpoint}/models", modelsUri(provider.endpoint).toString())
        }
        assertEquals("https://custom.example/v1/models", modelsUri("https://custom.example/v1").toString())
    }

    @Test
    fun parseOnlyUsableModelIds() {
        val response =
            """{"data":[{"id":"models/b"},{"id":"a"},{"id":"b"},{"id":"c","active":false},
                {"id":"d","capabilities":{"completion_chat":false}},null,{}]}"""
        assertEquals(listOf("a", "b"), parseModels(response, true))
        assertEquals(listOf("a", "b", "models/b"), parseModels(response, false))
        assertFailsWith<ApiFailure> { parseModels("{}", false) }
    }

    @Test
    fun directoryUsesAuthenticatedGetAndReportsQuotaErrors() =
        runBlocking {
            val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
            server.createContext("/v1/models") { exchange ->
                val ok = exchange.requestMethod == "GET" && exchange.requestHeaders.getFirst("Authorization") == "Bearer test-key"
                val body = """{"data":[{"id":"small"}]}""".toByteArray()
                exchange.sendResponseHeaders(if (ok) 200 else 429, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            server.start()
            try {
                val endpoint = "http://127.0.0.1:${server.address.port}/v1"
                assertEquals(listOf("small"), loadModels(endpoint, "test-key"))
                val failure = assertFailsWith<ApiFailure> { loadModels(endpoint, "wrong-key") }
                assertEquals(SourceStatus.API_QUOTA, failure.status)
            } finally {
                server.stop(0)
            }
        }

    @Test
    fun noKeyOrInvalidKeyIsReportedSeparately() {
        assertEquals(SourceStatus.API_KEY, apiFailure(400, "API_KEY_INVALID"))
        assertEquals(SourceStatus.API_MODEL, apiFailure(404, ""))
        val failure = assertFailsWith<ApiFailure> { ApiModel(AssistantOptions(endpoint = GEMINI_BASE, model = GEMINI_MODEL), "") }
        assertEquals(SourceStatus.API_KEY, failure.status)
    }
}
