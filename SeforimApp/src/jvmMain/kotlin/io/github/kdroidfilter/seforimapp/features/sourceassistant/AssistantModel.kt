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
import java.net.http.HttpClient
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
    val endpoint: String = "http://127.0.0.1:1234/v1",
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
                settings.getString("sa.endpoint", AssistantOptions().endpoint),
                settings.getString("sa.model", ""),
                settings.getBoolean("sa.full", false),
                settings.getInt("sa.rounds", 5).coerceIn(2, 8),
                settings.getInt("sa.limit", 5).coerceIn(1, 8),
                settings.getBoolean("sa.baseOnly", false),
            )
    }
}

internal fun completionUri(endpoint: String): URI? {
    val base = endpoint.trim().trimEnd('/').removeSuffix("/chat/completions")
    val uri = runCatching { URI("$base/chat/completions") }.getOrNull() ?: return null
    if (uri.host == null || uri.userInfo != null || uri.query != null || uri.fragment != null) return null
    val loopback = uri.host in setOf("localhost", "127.0.0.1", "[::1]")
    return uri.takeIf { uri.scheme == "https" || uri.scheme == "http" && loopback }
}

internal class ApiModel(
    options: AssistantOptions,
    private val key: String,
) : AssistantModel {
    private val uri = requireNotNull(completionUri(options.endpoint))
    private val name = options.model.trim().also { require(it.isNotEmpty()) }
    private var structured = true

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
        val response = request(instruction, data, schema)
        if (structured && response.statusCode() in listOf(400, 422)) {
            structured = false
            return decide(instruction, data, schema)
        }
        check(response.statusCode() == 200) { "HTTP ${response.statusCode()}" }
        val choice = Json.parseToJsonElement(response.body()).jsonObject.getValue("choices").jsonArray.first().jsonObject
        if (choice.string("finish_reason") == "length") throw ModelContextFull()
        val content = choice.getValue("message").jsonObject.getValue("content").jsonPrimitive.content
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
        return client.sendAsync(request, HttpResponse.BodyHandlers.ofString(Charsets.UTF_8)).awaitResult()
    }

    private companion object {
        val client: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    }
}

internal fun parseDecision(content: String): JsonObject {
    val json = content.substringAfterLast("</think>").trim().removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
    return runCatching { Json.parseToJsonElement(json).jsonObject }.getOrElse { buildJsonObject {} }
}
