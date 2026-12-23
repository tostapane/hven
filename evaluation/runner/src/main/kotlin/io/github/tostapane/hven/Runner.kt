// Runs Hven's agent on a computer with the simulated phone, for evaluation/scripts/. Its only argument is a JSON object:
// {"model": "qwen", "models": "models", "cache": "/tmp/hven", "prompt": "A", "seed": 42, "clock": "2026-12-02T10:00", "context": 8192}.
// Only for experiments (Thinking.kt): "thinking": "cap:128" limits the reasoning. "after_action" limits the reply after an action that
// worked, by default like "thinking". "environment" names the computer (default "laptop"); "gpu": true refuses to start
// unless every layer runs on the GPU. "tool_routing": direct (default), grouped or gateway (Router.kt).
// "temperature" and "presence_penalty" replace the model's own. "examples": chats to read after the system turn (Examples.kt). "gate":
// block or wipe (Agent.kt), for messages with "may_act": false.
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

internal val out = PrintStream(FileOutputStream(FileDescriptor.out), true, Charsets.UTF_8)

private fun JsonObject.number(name: String, default: Int) = this[name]?.jsonPrimitive?.int ?: default
internal fun JsonObject.flag(name: String, default: Boolean = false) = this[name]?.jsonPrimitive?.boolean ?: default

suspend fun main(args: Array<String>) {
    val options = Json.parseToJsonElement(args.single()).jsonObject
    val config = ModelConfig.MODELS.getValue(options.getValue("model").jsonPrimitive.content)
    ModelConfig.seed = options.number("seed", ModelConfig.seed)
    ModelConfig.clock = options.find("clock")?.let(LocalDateTime::parse)
    ModelConfig.prompt = PromptVariant.valueOf(options.find("prompt") ?: "A")
    ModelConfig.routing = ToolRouting.valueOf((options.find("tool_routing") ?: "direct").uppercase())
    ModelConfig.promptThreads = options.number("prompt_threads", ModelConfig.promptThreads)
    ModelConfig.generationThreads = options.number("generation_threads", ModelConfig.generationThreads)
    ModelConfig.prefixCache = options.flag("prefix_cache", default = true)
    val limits = config.limits.override(options::number)
    val ordinary = options.find("thinking")?.let(Thinking::parse)
    val afterAction = options.find("after_action")?.let(Thinking::parse) ?: ordinary
    val thinking = if (afterAction == null) null else ThinkingPlan(ordinary, afterAction)
    val catalog = Tool.load(resource("tools.json"))
    ModelConfig.fixedTemperature = options.find("temperature")?.toFloat()
    ModelConfig.fixedPresencePenalty = options.find("presence_penalty")?.toFloat()
    ModelConfig.gate = options.find("gate")?.let { Gate.valueOf(it.uppercase()) }
    ModelConfig.examples = options["examples"]?.jsonArray.orEmpty().map { it.jsonObject }.map { example ->
        val call = example.find("tool")?.let { name -> ToolCall(catalog.single { it.name == name }, example.getValue("args").jsonObject) }
        Example(example.text("message"), example.text("answer"), call, example.find("result").orEmpty())
    }
    val file = File(options.getValue("models").jsonPrimitive.content, config.fileName)
    val cache = File(options.getValue("cache").jsonPrimitive.content).also { it.mkdirs() }

    val llama = LlamaModel(config, file, limits, catalog, cache)
    val loadError = llama.load()
    val gpu = if (loadError == null) llama.gpu() else null
    val offloaded = gpu?.get("offloaded")?.jsonPrimitive?.boolean == true
    val error = loadError ?: if (options.flag("gpu") && !offloaded) "Not every layer is on the GPU: ${gpu ?: "this is a CPU build"}" else llama.start()
    write {
        put("time_ms", System.currentTimeMillis())
        llama.settings().forEach { (name, value) -> put(name, value) }
        if (loadError == null) llama.loaded().forEach { (name, value) -> put(name, value) }
        put("texts", llama.texts())
        put("environment", options.find("environment") ?: "laptop")
        put("backend", "cpu")
        gpu?.forEach { (name, value) -> put(name, value) }
        put("os", "${System.getProperty("os.name")} ${System.getProperty("os.arch")}")
        put("kernel", System.getProperty("os.version"))
        put("time_zone", ZoneId.systemDefault().id)
        thinking?.let { put("thinking", "${it.ordinary ?: "unrestricted"}"); put("after_action", "${it.afterAction}") }
        put("ready", error == null)
        put("error", error)
    }
    if (error != null) exitProcess(1)
    val cases = Cases(llama, Agent(config, catalog, limits), thinking)
    for (line in System.`in`.bufferedReader().lineSequence()) {
        val record = cases.run(Json.parseToJsonElement(line).jsonObject)
        write { record.forEach { (name, value) -> put(name, value) } }
    }
    llama.free()
}

private fun write(fields: JsonObjectBuilder.() -> Unit) = out.println(buildJsonObject(fields).toString())

// Runs messages one after the other, with the same fields as the phone's test messages (MainActivity.kt): message, shared,
// refuse, new_chat (default true) and, for a new chat, temporary and keep_test_data (go on with what earlier messages saved).
// A scenario's have an id too, and what SimulatedPhone reads: phone, now, timezone, answers.
// As there, a message whose system prompt can't be restored fails with restore_failed, without reading the prompt again.
private class Cases(private val llama: LlamaModel, private val agent: Agent, private val thinking: ThinkingPlan?) {
    private var phone: SimulatedPhone? = null
    private var tools: Tools? = null // this chat's

    suspend fun run(turn: JsonObject): JsonObject {
        var restored = true
        if (turn.flag("new_chat", default = true)) {
            agent.forget()
            tools = null
            if (!turn.flag("keep_test_data")) phone = null
            restored = llama.restore()
        }
        val phone = phone ?: SimulatedPhone(turn, ModelConfig::now).also { phone = it }
        phone.begin(turn)
        val tools = tools ?: Tools(phone.phone, turn.flag("temporary"), phone.canPick, phone::answer).also { tools = it }
        val message = turn.getValue("message").jsonPrimitive.content
        val shared = sharedText(null, turn.find("shared"))
        val now = phone.now()
        tools.beginTurn(message, sharedText = shared != null, now)
        val start = System.nanoTime()
        val run = llama.run(traced = true, thinking)
        val log = InputLog(run)
        val report = if (!restored) Report().apply { stop = "restore_failed" }
            else agent.run(log, shared?.attachedTo(message) ?: message, now, { false }, {}, turn.flag("may_act", default = true)) { run.tool(it, tools) }
        val record = run.record(message, report, secondsSince(start))
        return JsonObject(if ("id" in turn) record + phone.record() + mapOf("id" to turn.getValue("id"), "inputs" to JsonArray(log.entries)) else record)
    }
}
