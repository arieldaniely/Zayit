package io.github.kdroidfilter.seforimapp.features.sourceassistant

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

internal enum class ModelProvider(
    val endpoint: String,
) {
    GEMINI(GEMINI_BASE),
    OPENAI("https://api.openai.com/v1"),
    CLAUDE("https://api.anthropic.com/v1"),
    GROQ("https://api.groq.com/openai/v1"),
    MISTRAL("https://api.mistral.ai/v1"),
    DEEPSEEK("https://api.deepseek.com"),
    OPENROUTER("https://openrouter.ai/api/v1"),
    XAI("https://api.x.ai/v1"),
    LOCAL("http://127.0.0.1:1234/v1"),
    ;

    companion object {
        fun identify(endpoint: String): ModelProvider? {
            val uri = completionUri(endpoint) ?: return null
            return entries.firstOrNull { completionUri(it.endpoint) == uri }
        }
    }
}

internal fun modelsUri(endpoint: String): URI {
    val uri = completionUri(endpoint) ?: throw ApiFailure(SourceStatus.API_MODEL)
    return uri.resolve("../models")
}

internal fun parseModels(
    body: String,
    gemini: Boolean,
): List<String> {
    val root = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject
    val entries = root?.get("data") as? JsonArray ?: throw ApiFailure(SourceStatus.API_FORMAT)
    return entries
        .filterIsInstance<JsonObject>()
        .filter { it.string("active") != "false" && (it["capabilities"] as? JsonObject)?.string("completion_chat") != "false" }
        .mapNotNull { it.string("id")?.trim() }
        .map { if (gemini) it.removePrefix("models/") else it }
        .filter { it.length in 1..200 && !it.any(Char::isISOControl) }
        .distinct()
        .sortedWith(String.CASE_INSENSITIVE_ORDER)
}

internal suspend fun loadModels(
    endpoint: String,
    key: String,
): List<String> {
    val uri = modelsUri(endpoint)
    val provider = ModelProvider.identify(endpoint)
    if (provider != null && provider != ModelProvider.LOCAL && key.isBlank()) throw ApiFailure(SourceStatus.API_KEY)
    val response =
        try {
            val request =
                HttpRequest
                    .newBuilder(uri)
                    .timeout(Duration.ofSeconds(20))
                    .header("Accept", "application/json")
                    .apply {
                        if (key.isNotBlank()) header("Authorization", "Bearer ${key.trim()}")
                        if (provider == ModelProvider.CLAUDE) header("anthropic-version", "2023-06-01")
                    }.GET()
                    .build()
            apiClient.sendAsync(request, HttpResponse.BodyHandlers.ofString(Charsets.UTF_8)).awaitResult()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            throw ApiFailure(SourceStatus.API_NETWORK)
        }
    if (response.statusCode() != 200) throw ApiFailure(apiFailure(response.statusCode(), response.body()))
    return parseModels(response.body(), uri.isGemini())
}

internal val apiClient: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
