// Runs Hven's agent on a computer with the simulated phone, for scripts/laptop_test.py. Its only argument is a JSON object:
// {"model": "qwen", "models": "/home/me/models", "cache": "/tmp/hven", "seed": 42, "clock": "2026-12-02T10:00", "context": 8192}
// It writes a setup line, then reads one case per line and writes one record for each, as the debug app does on a phone.
package io.github.tostapane.hven

import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.PrintStream
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.system.exitProcess
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal val out = PrintStream(FileOutputStream(FileDescriptor.out), true, Charsets.UTF_8)

private fun JsonObject.text(name: String) = this[name]?.jsonPrimitive?.content
private fun JsonObject.number(name: String, default: Int) = this[name]?.jsonPrimitive?.int ?: default
private fun JsonObject.flag(name: String, default: Boolean = false) = this[name]?.jsonPrimitive?.boolean ?: default

suspend fun main(args: Array<String>) {
    val options = Json.parseToJsonElement(args.single()).jsonObject
    val config = ModelConfig.MODELS.getValue(options.getValue("model").jsonPrimitive.content)
    ModelConfig.seed = options.number("seed", ModelConfig.seed)
    ModelConfig.clock = options.text("clock")?.let(LocalDateTime::parse)
    ModelConfig.promptThreads = options.number("prompt_threads", ModelConfig.promptThreads)
    ModelConfig.generationThreads = options.number("generation_threads", ModelConfig.generationThreads)
    ModelConfig.prefixCache = options.flag("prefix_cache", default = true)
    val limits = config.limits.override(options::number)
    val catalog = Tool.load(resource("tools.json"))
    val file = File(options.getValue("models").jsonPrimitive.content, config.fileName)
    val cache = File(options.getValue("cache").jsonPrimitive.content).also { it.mkdirs() }

    val llama = LlamaModel(config, file, limits, catalog, cache)
    val loadError = llama.load()
    val error = loadError ?: llama.start()
    write {
        put("time_ms", System.currentTimeMillis())
        llama.settings().forEach { (name, value) -> put(name, value) }
        if (loadError == null) llama.loaded().forEach { (name, value) -> put(name, value) }
        put("environment", "laptop")
        put("backend", "cpu")
        put("os", "${System.getProperty("os.name")} ${System.getProperty("os.version")} ${System.getProperty("os.arch")}")
        put("time_zone", ZoneId.systemDefault().id)
        put("ready", error == null)
        put("error", error)
    }
    if (error != null) exitProcess(1)
    val cases = Cases(llama, Agent(config, catalog, limits))
    for (line in System.`in`.bufferedReader().lineSequence()) {
        val record = cases.run(Json.parseToJsonElement(line).jsonObject)
        write { record.forEach { (name, value) -> put(name, value) } }
    }
    llama.free()
}

private fun write(fields: JsonObjectBuilder.() -> Unit) = out.println(buildJsonObject(fields).toString())

// Runs cases one after the other, with the same fields as the phone's test messages (MainActivity.kt): message, shared,
// refuse, new_chat (default true) and, for a new chat, temporary and keep_test_data (go on with what earlier cases saved).
// As there, a case whose system prompt can't be restored fails with restore_failed, without reading the prompt again.
private class Cases(private val llama: LlamaModel, private val agent: Agent) {
    private var phone = simulatedPhone(ModelConfig::now)
    private var tools: Tools? = null // this chat's
    private var refuse = false

    suspend fun run(case: JsonObject): JsonObject {
        var restored = true
        if (case.flag("new_chat", default = true)) {
            agent.forget()
            tools = null
            if (!case.flag("keep_test_data")) phone = simulatedPhone(ModelConfig::now)
            restored = llama.restore()
        }
        refuse = case.flag("refuse")
        val tools = tools ?: Tools(phone, case.flag("temporary"), canPick = false) { !refuse }.also { tools = it }
        val message = case.getValue("message").jsonPrimitive.content
        val shared = sharedText(null, case.text("shared"))
        val now = ModelConfig.now()
        tools.beginTurn(message, sharedText = shared != null, now)
        val start = System.nanoTime()
        val run = llama.run(traced = true)
        val report = if (!restored) Report().apply { stop = "restore_failed" }
            else agent.run(run, shared?.attachedTo(message) ?: message, now, { false }, {}) { run.tool(it, tools) }
        return run.record(message, report, secondsSince(start))
    }
}
