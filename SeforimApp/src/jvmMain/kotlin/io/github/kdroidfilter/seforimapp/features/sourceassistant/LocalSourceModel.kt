package io.github.kdroidfilter.seforimapp.features.sourceassistant

import com.russhwolf.settings.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.net.InetAddress
import java.net.ServerSocket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.UUID
import java.util.zip.ZipFile
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.streams.toList

internal class LocalSourceModel(
    private val settings: Settings,
) : AutoCloseable {
    private val home = Path.of(System.getProperty("user.home"))
    private val studio = home.resolve(".lmstudio")
    private val downloads =
        Path.of(System.getenv("LOCALAPPDATA") ?: home.resolve(".local/share").toString())
            .resolve("Zayit/source-assistant")
    private val mutex = Mutex()
    private val local = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build()
    private var server: Server? = null
    private val shutdown = Thread { close() }

    init {
        Runtime.getRuntime().addShutdownHook(shutdown)
    }

    fun discoverModel(): Path? =
        settings.getStringOrNull(MODEL_SETTING)?.let(Path::of)?.takeIf(::isGguf)
            ?: knownModels().firstOrNull { path -> path.name == LOCAL_DICTA }

    fun knownModels(): List<Path> =
        (filesBelow(studio.resolve("models"), 4) + filesBelow(downloads, 1))
            .filter { it.name.endsWith(".gguf", ignoreCase = true) }
            .sortedBy { it.name }

    fun choose(path: Path): Boolean {
        if (!isGguf(path)) return false
        settings.putString(MODEL_SETTING, path.toAbsolutePath().toString())
        return true
    }

    fun chooseRuntime(path: Path) {
        settings.putString(RUNTIME_SETTING, path.toAbsolutePath().toString())
    }

    fun hasRuntime(): Boolean = runtimes().isNotEmpty()

    val canDownloadRuntime: Boolean
        get() = System.getProperty("os.name").startsWith("Windows")

    suspend fun downloadRuntime() = mutex.withLock {
        withContext(Dispatchers.IO) {
            check(canDownloadRuntime)
            val arm = System.getProperty("os.arch") == "aarch64"
            val platform = if (arm) "arm64" else "x64"
            val checksum = if (arm) {
                "f9c89d9bfb997b700124b5e0110764d4229e7344c0558517d5f00c02d759e336"
            } else {
                "133c17df7c92dca90e69a66f986448286f0fe83f79df602e4fef8f91f4bbb5e8"
            }
            val target = downloads.resolve("llama-$ENGINE_VERSION-$platform")
            if (target.resolve("llama-server.exe").isRegularFile()) return@withContext
            Files.createDirectories(downloads)
            val zip = Files.createTempFile(downloads, "engine-", ".zip")
            val stage = Files.createTempDirectory(downloads, "runtime-")
            try {
                val file = "llama-$ENGINE_VERSION-bin-win-cpu-$platform.zip"
                val uri = URI("https://github.com/ggml-org/llama.cpp/releases/download/$ENGINE_VERSION/$file")
                val request = HttpRequest.newBuilder(uri).timeout(Duration.ofMinutes(5)).build()
                val response = downloadClient().sendAsync(request, HttpResponse.BodyHandlers.ofFile(zip)).awaitResult()
                check(response.statusCode() == 200)
                val actual = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(zip)))
                check(actual == checksum)
                ZipFile(zip.toFile()).use { archive ->
                    archive.entries().asSequence()
                        .filter { !it.isDirectory && (it.name.endsWith(".dll") || it.name.endsWith("/llama-server.exe") ||
                            it.name == "llama-server.exe") }
                        .forEach { entry ->
                            ensureActive()
                            val name = entry.name.substringAfterLast('/')
                            check(name.matches(Regex("[a-zA-Z0-9_.-]+")))
                            archive.getInputStream(entry).use { Files.copy(it, stage.resolve(name)) }
                        }
                }
                check(stage.resolve("llama-server.exe").isRegularFile())
                Files.move(stage, target, StandardCopyOption.ATOMIC_MOVE)
            } finally {
                Files.deleteIfExists(zip)
                if (Files.isDirectory(stage)) {
                    Files.list(stage).use { files -> files.forEach(Files::deleteIfExists) }
                    Files.deleteIfExists(stage)
                }
            }
        }
    }

    suspend fun downloadModel(onProgress: (Float?) -> Unit): Path =
        withContext(Dispatchers.IO) {
            Files.createDirectories(downloads)
            val target = downloads.resolve(DOWNLOAD_DICTA)
            if (isGguf(target)) return@withContext target
            val part = Files.createTempFile(downloads, "model-", ".part")
            try {
                val url = "https://huggingface.co/dicta-il/DictaLM-3.0-1.7B-Thinking-GGUF/resolve/main/$DOWNLOAD_DICTA"
                val response = downloadClient().sendAsync(
                    HttpRequest.newBuilder(URI(url)).timeout(Duration.ofMinutes(2)).build(),
                    HttpResponse.BodyHandlers.ofInputStream(),
                ).awaitResult()
                response.body().use { input ->
                    check(response.statusCode() == 200)
                    val length = response.headers().firstValueAsLong("Content-Length").orElse(-1)
                    Files.newOutputStream(part).use { output ->
                        val buffer = ByteArray(128 * 1024)
                        var copied = 0L
                        var reported = -1
                        while (true) {
                            ensureActive()
                            val count = runInterruptible { input.read(buffer) }
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            copied += count
                            val percent = if (length > 0) (100 * copied / length).toInt() else -1
                            if (percent != reported) {
                                onProgress(percent / 100f)
                                reported = percent
                            }
                        }
                        check(length < 0 || copied == length)
                    }
                }
                check(isGguf(part))
                Files.move(part, target, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(part)
            }
            target
        }

    suspend fun decide(
        model: Path,
        instruction: String,
        data: JsonObject,
        schema: JsonObject,
        onThinking: suspend (String) -> Unit = {},
    ): ModelDecision =
        mutex.withLock {
            val active = readyServer(model)
            var payload = if (data.toString().length > 5000) compactContext(data) else data
            retryRepetition { retry ->
                try {
                    complete(active, instruction, payload, schema, onThinking, retry)
                } catch (full: ModelContextFull) {
                    val compressed = compactContext(payload)
                    if (compressed == payload) throw full
                    payload = compressed
                    complete(active, instruction, payload, schema, onThinking, retry)
                }
            }
        }

    private suspend fun complete(
        active: Server,
        instruction: String,
        data: JsonObject,
        schema: JsonObject,
        onThinking: suspend (String) -> Unit,
        retry: Boolean,
    ): ModelDecision = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            put("stream", true)
            // Reviewing passages requires copying exact quotes from the prompt.
            put("temperature", if (retry) 0.6 else if ("passages" in data) 0.0 else 0.2)
            if (retry) {
                put("dry_multiplier", 1.5)
                put("dry_allowed_length", 4)
                put("dry_penalty_last_n", 512)
            }
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "system")
                    put("content", if (retry) instruction + "\nענה מיד לפי המבנה הנדרש, ללא חזרה על הניתוח." else instruction)
                }
                addJsonObject {
                    put("role", "user")
                    put("content", data.toString())
                }
            }
            putJsonObject("response_format") {
                put("type", "json_schema")
                putJsonObject("json_schema") {
                    put("name", "source_assistant")
                    put("strict", true)
                    put("schema", schema)
                }
            }
        }
        val response = local.sendAsync(
            active.request("/v1/chat/completions")
                .timeout(Duration.ofSeconds(90))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                .build(),
            HttpResponse.BodyHandlers.ofInputStream(),
        ).awaitResult()
        response.body().use { bodyStream ->
            if (response.statusCode() == 400 && "context" in bodyStream.bufferedReader().readText().lowercase()) {
                throw ModelContextFull()
            }
            check(response.statusCode() == 200) { "Model HTTP ${response.statusCode()}" }
            withTimeout(150_000) {
                coroutineScope {
                    val read = async(Dispatchers.IO) {
                        try {
                            readCompletion(bodyStream.bufferedReader(Charsets.UTF_8), onThinking)
                        } catch (failure: Exception) {
                            ensureActive()
                            throw failure
                        }
                    }
                    try {
                        read.await()
                    } finally {
                        // Release a blocked SSE read on cancellation, before waiting for the IO child.
                        bodyStream.close()
                    }
                }
            }
        }
    }

    private suspend fun readyServer(model: Path): Server = withContext(Dispatchers.IO) {
        server?.takeIf { it.model == model && it.process.isAlive }?.let { return@withContext it }
        server?.process?.destroy()
        server = null
        for (runtime in runtimes()) {
            ensureActive()
            val address = InetAddress.getByName("127.0.0.1")
            val port = ServerSocket(0, 1, address).use { it.localPort }
            val key = UUID.randomUUID().toString()
            val gpu = runtime.parent.name.contains("vulkan", ignoreCase = true) ||
                runtime.parent.name.contains("cuda", ignoreCase = true)
            val args = listOf(
                runtime.toString(), "-m", model.toString(), "--host", address.hostAddress, "--port", port.toString(),
                "-c", "8192", "--no-context-shift", "-np", "1", "-t", (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 8).toString(),
                "-ngl", if (gpu) "99" else "0",
                "--reasoning-format", "deepseek",
                "--api-key", key, "--no-webui",
            )
            val process = runCatching {
                ProcessBuilder(args).directory(runtime.parent.toFile())
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .apply { environment().keys.removeIf { it.startsWith("LLAMA_ARG_") } }
                    .start()
            }.getOrNull() ?: continue
            val candidate = Server(model, process, port, key)
            try {
                for (attempt in 0 until 120) {
                    if (!process.isAlive) break
                    val health = runCatching {
                        local.send(
                            candidate.request("/health").timeout(Duration.ofMillis(500)).build(),
                            HttpResponse.BodyHandlers.discarding(),
                        ).statusCode()
                    }.getOrNull()
                    if (health == 200) {
                        server = candidate
                        return@withContext candidate
                    }
                    delay(250)
                }
            } finally {
                if (server !== candidate) process.destroyForcibly()
            }
        }
        error("Could not start llama-server")
    }

    private fun runtimes(): List<Path> {
        val executable = if (System.getProperty("os.name").startsWith("Windows")) "llama-server.exe" else "llama-server"
        val installed = filesBelow(studio.resolve("extensions/backends"), 2).filter { it.name == executable }
        val custom = settings.getStringOrNull(RUNTIME_SETTING)?.let(Path::of)?.takeIf(Path::isRegularFile)
        val downloaded = filesBelow(downloads, 2).filter { it.name == executable }
        val onPath = System.getenv("PATH").orEmpty().split(java.io.File.pathSeparator)
            .filter(String::isNotBlank).map { Path.of(it).resolve(executable) }.filter { it.isRegularFile() }
        val variants = installed.groupBy { it.parent.name.substringBeforeLast("-") }.values
            .map { binaries -> binaries.maxBy { it.parent.name } }
            .sortedBy { if ("nvidia-cuda" in it.parent.name) 0 else if ("vulkan" in it.parent.name) 1 else 2 }
        return (listOfNotNull(custom) + onPath + variants + downloaded).distinct()
    }

    override fun close() {
        server?.process?.destroyForcibly()
        server = null
    }

    fun dispose() {
        close()
        Runtime.getRuntime().removeShutdownHook(shutdown)
    }

    private class Server(val model: Path, val process: Process, val port: Int, val key: String) {
        fun request(path: String): HttpRequest.Builder =
            HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path")).header("Authorization", "Bearer $key")
    }

    companion object {
        private const val MODEL_SETTING = "source_assistant.model"
        private const val RUNTIME_SETTING = "source_assistant.runtime"
        private const val LOCAL_DICTA = "DictaLM-3.0-1.7B-Thinking-Q5_K_M.gguf"
        private const val DOWNLOAD_DICTA = "DictaLM-3.0-1.7B-Thinking-Q4_K_M.gguf"
        private const val ENGINE_VERSION = "b13145"

        private fun downloadClient(): HttpClient =
            HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(20))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build()

        private fun isGguf(path: Path): Boolean = runCatching {
            path.isRegularFile() && Files.newInputStream(path).use {
                it.readNBytes(4).contentEquals(byteArrayOf(71, 71, 85, 70))
            }
        }.getOrDefault(false)

        private fun filesBelow(root: Path, depth: Int): List<Path> =
            runCatching { Files.find(root, depth, { _, attrs -> attrs.isRegularFile }).use { it.toList() } }
                .getOrDefault(emptyList())
    }
}

private suspend fun <T> java.util.concurrent.CompletableFuture<T>.awaitResult(): T =
    suspendCancellableCoroutine { continuation ->
        whenComplete { result, failure ->
            if (failure == null) continuation.resume(result) else continuation.resumeWithException(failure)
        }
        continuation.invokeOnCancellation { cancel(true) }
    }


internal data class ModelDecision(val answer: JsonObject, val thinking: String?)

internal fun localThinking(message: JsonObject, content: String): String? {
    val text = message["reasoning_content"]?.jsonPrimitive?.content?.takeUnless { it == "null" || it.isBlank() }
        ?: content.substringBeforeLast("</think>", "").substringAfter("<think>")
    return text.trim().takeIf {
        it.isNotBlank() && !changesTask(it) && !outsideLibrary(it) && "://" !in it
    }
}


internal class ModelRepetition : Exception("Repeated local model output")

internal suspend fun <T> retryRepetition(request: suspend (Boolean) -> T): T =
    try {
        request(false)
    } catch (_: ModelRepetition) {
        request(true)
    }

// For each possible period, count consecutive matches against the preceding copy.
// Inspect every character so detection is independent of SSE chunk boundaries.
internal class RepetitionDetector {
    private val window = CharArray(512)
    private val matches = IntArray(window.size + 1)
    private var size = 0

    fun accept(chunk: String) {
        for (char in chunk) {
            val value = if (char.isWhitespace()) ' ' else char.lowercaseChar()
            for (period in 1..minOf(size, window.size)) {
                val previous = window[(size - period) % window.size]
                val run = if (previous == value) matches[period] + 1 else 0
                matches[period] = run
                if (run >= 2 * period && run + period >= 72) throw ModelRepetition()
            }
            window[size++ % window.size] = value
        }
    }
}

internal suspend fun readCompletion(
    reader: java.io.BufferedReader,
    onThinking: suspend (String) -> Unit,
): ModelDecision {
    val content = StringBuilder()
    val thoughts = StringBuilder()
    val contentDetector = RepetitionDetector()
    val thoughtDetector = RepetitionDetector()
    var last = ""
    var started = false
    while (true) {
        val line = reader.readLine() ?: break
        if (!line.startsWith("data:")) continue
        val payload = line.removePrefix("data:").trim()
        if (payload == "[DONE]") break
        val choice = Json.parseToJsonElement(payload).jsonObject["choices"]?.jsonArray?.firstOrNull() ?: continue
        if (choice.jsonObject["finish_reason"]?.jsonPrimitive?.contentOrNull == "length") throw ModelContextFull()
        val delta = choice.jsonObject["delta"]?.jsonObject ?: continue
        delta["content"]?.jsonPrimitive?.contentOrNull?.let {
            contentDetector.accept(it)
            content.append(it)
        }
        delta["reasoning_content"]?.jsonPrimitive?.contentOrNull?.let {
            thoughtDetector.accept(it)
            thoughts.append(it)
        }
        val inline = content.toString().trimStart()
        val raw = when {
            thoughts.isNotEmpty() -> thoughts.toString()
            inline.startsWith("<think>") -> inline.removePrefix("<think>").substringBefore("</think>")
            else -> continue
        }
        val visible = localThinking(buildJsonObject { put("reasoning_content", raw) }, "").orEmpty()
        if (visible != last) {
            if (!started) onThinking("")
            started = true
            onThinking(visible.ifEmpty { " " })
            last = visible
        }
    }
    val answer = Json.parseToJsonElement(content.toString().substringAfterLast("</think>").trim()).jsonObject
    return ModelDecision(answer, last.takeIf(String::isNotEmpty))
}


internal class ModelContextFull : Exception("Local model reached its context limit")

// Compact only the request copy. Keep all question, call and reference IDs and retain original passages for verification.
internal fun compactContext(data: JsonObject): JsonObject {
    val terms = data["question"]?.jsonPrimitive?.content.orEmpty().split(Regex("[^א-ת]+")).filter { it.length >= 3 }
    return JsonObject(data.mapValues { (key, value) ->
        if (key !in setOf("results", "passages", "sources", "verified")) return@mapValues value
        JsonArray(value.jsonArray.map { item ->
            if (item !is JsonObject) return@map item
            JsonObject(item.mapValues field@{ (name, field) ->
                if (name !in setOf("text", "finding", "evidence")) return@field field
                val sentences = field.jsonPrimitive.content.split(Regex("""(?<=[.!?;׃])\s+"""))
                val best = sentences.maxByOrNull { sentence -> terms.count { it in sentence } }
                JsonPrimitive(best ?: field.jsonPrimitive.content)
            })
        })
    })
}

