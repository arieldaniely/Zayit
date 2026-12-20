package io.github.kdroidfilter.seforimapp.features.sourceassistant

import com.russhwolf.settings.Settings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.URI
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

internal fun interface AssistantModel {
    suspend fun decide(
        instruction: String,
        data: JsonObject,
        schema: JsonObject,
    ): JsonObject
}

internal data class AssistantOptions(
    val api: Boolean = false,
    val endpoint: String = ModelProvider.LOCAL.endpoint,
    val model: String = "",
    val full: Boolean = false,
    val rounds: Int = 5,
    val limit: Int = 5,
    val baseOnly: Boolean = false,
) {
    fun save(settings: Settings) {
        settings.putBoolean("sa.api", api && completionUri(endpoint) != null)
        if (completionUri(endpoint) != null) settings.putString("sa.endpoint", endpoint)
        settings.putString("sa.model", model)
        settings.putBoolean("sa.full", full)
        settings.putInt("sa.rounds", rounds)
        settings.putInt("sa.limit", limit)
        settings.putBoolean("sa.baseOnly", baseOnly)
    }

    companion object {
        fun load(settings: Settings) =
            AssistantOptions(
                settings.getBoolean("sa.api", false),
                settings.getString("sa.endpoint", ModelProvider.LOCAL.endpoint).let {
                    if (ModelProvider.identify(it) == ModelProvider.GEMINI) GEMINI_BASE else it
                },
                settings.getString("sa.model", ""),
                settings.getBoolean("sa.full", false),
                settings.getInt("sa.rounds", 5).coerceIn(2, 8),
                settings.getInt("sa.limit", 5).coerceIn(1, 8),
                settings.getBoolean("sa.baseOnly", false),
            )
    }
}

internal const val GEMINI_BASE = "https://generativelanguage.googleapis.com/v1beta/openai"
internal const val GEMINI_MODEL = "gemini-3.5-flash-lite"

internal fun URI.isGemini() = host.equals("generativelanguage.googleapis.com", ignoreCase = true)

internal fun completionUri(endpoint: String): URI? {
    val base = endpoint.trim().trimEnd('/').removeSuffix("/chat/completions")
    val uri = runCatching { URI("$base/chat/completions") }.getOrNull() ?: return null
    if (uri.host == null || uri.userInfo != null || uri.query != null || uri.fragment != null) return null
    if (uri.isGemini() && uri.scheme == "https" && uri.path in listOf("/chat/completions", "/v1beta/chat/completions")) {
        return uri.resolve("/v1beta/openai/chat/completions")
    }
    val loopback = uri.host in setOf("localhost", "127.0.0.1", "[::1]")
    return uri.takeIf { uri.scheme == "https" || uri.scheme == "http" && loopback }
}

internal class ApiFailure(
    val status: SourceStatus,
) : Exception(status.name)

internal fun apiFailure(
    code: Int,
    body: String,
): SourceStatus =
    when {
        code == 401 || code == 403 || code == 400 && body.contains("API_KEY_INVALID", ignoreCase = true) -> SourceStatus.API_KEY
        code == 404 || body.contains("model_not_found") -> SourceStatus.API_MODEL
        code == 429 -> SourceStatus.API_QUOTA
        code >= 500 -> SourceStatus.API_SERVER
        else -> SourceStatus.API_FORMAT
    }

internal class ApiModel(
    options: AssistantOptions,
    private val key: String,
) : AssistantModel {
    private val uri = requireNotNull(completionUri(options.endpoint))
    private val name = options.model.trim().let { if (uri.isGemini()) it.removePrefix("models/") else it }

    init {
        if (uri.isGemini() && key.isBlank()) throw ApiFailure(SourceStatus.API_KEY)
        if (name.isBlank()) throw ApiFailure(SourceStatus.API_MODEL)
    }

    private var structured = uri.host != "api.anthropic.com"

    suspend fun checkConnection(): Boolean =
        decide(
            "Return a JSON object with status equal to ok.",
            buildJsonObject {},
            textSchema("status"),
        ).string("status") == "ok"

    override suspend fun decide(
        instruction: String,
        data: JsonObject,
        schema: JsonObject,
    ): JsonObject {
        val response =
            try {
                request(instruction, data, schema)
            } catch (cancel: kotlinx.coroutines.CancellationException) {
                throw cancel
            } catch (_: Exception) {
                throw ApiFailure(SourceStatus.API_NETWORK)
            }
        val code = response.statusCode()
        if (code != 200) {
            val error = apiFailure(code, response.body())
            if (!structured || code !in listOf(400, 422) || error != SourceStatus.API_FORMAT) throw ApiFailure(error)
            structured = false
            return decide(instruction, data, schema)
        }
        val content =
            try {
                val choice = Json.parseToJsonElement(response.body()).jsonObject.getValue("choices").jsonArray.first().jsonObject
                if (choice.string("finish_reason") == "length") throw ModelContextFull()
                choice.getValue("message").jsonObject.getValue("content").jsonPrimitive.content
            } catch (full: ModelContextFull) {
                throw full
            } catch (_: Exception) {
                throw ApiFailure(SourceStatus.API_FORMAT)
            }
        return parseDecision(content)
    }

    private suspend fun request(
        instruction: String,
        data: JsonObject,
        schema: JsonObject,
    ): HttpResponse<String> {
        val body =
            buildJsonObject {
                put("model", name)
                if (uri.host == "api.anthropic.com") put("max_tokens", 4096)
                putJsonArray("messages") {
                    addJsonObject {
                        put("role", "system")
                        put("content", if (structured) instruction else "$instruction\nReturn only JSON matching this schema: $schema")
                    }
                    addJsonObject {
                        put("role", "user")
                        put("content", data.toString())
                    }
                }
                if (structured) {
                    putJsonObject("response_format") {
                        put("type", "json_schema")
                        putJsonObject("json_schema") {
                            put("name", "source_assistant")
                            put("strict", true)
                            put("schema", schema)
                        }
                    }
                }
            }
        val request =
            HttpRequest
                .newBuilder(uri)
                .timeout(Duration.ofSeconds(90))
                .header("Content-Type", "application/json")
                .apply { if (key.isNotBlank()) header("Authorization", "Bearer ${key.trim()}") }
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build()
        return apiClient.sendAsync(request, HttpResponse.BodyHandlers.ofString(Charsets.UTF_8)).awaitResult()
    }

}

internal fun parseDecision(content: String): JsonObject {
    val json = content.substringAfterLast("</think>").trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
    return runCatching { Json.parseToJsonElement(json).jsonObject }.getOrElse { buildJsonObject {} }
}
