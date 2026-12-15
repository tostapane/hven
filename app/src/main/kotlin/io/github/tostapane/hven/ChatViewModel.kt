// The chat behind the screen: loads the model, runs each message on one thread of its own, and keeps what the screen
// shows. Also logs the debug test messages.
package io.github.tostapane.hven

import android.Manifest
import android.app.Application
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.Executors

private fun JsonObject?.flag(name: String) = this?.find(name).toBoolean()

// One loaded model and its conversation. Choosing another model replaces it.
private class Engine(app: Application, catalog: List<Tool>, val model: ModelConfig) {
    val limits = model.limits.let { deviceLimits[Build.MODEL]?.invoke(it) ?: it }.let(ModelConfig.overrideLimits)
    val agent = Agent(model, catalog, limits)
    val file = File(app.getExternalFilesDir(null), model.fileName)
    val llama = LlamaModel(model, file, limits, catalog, app.cacheDir)
}

// What the empty chat shows until a model is ready. CHOOSING: several files and none used before. MISSING: no file at all.
enum class Stage { CHOOSING, MISSING, LOADING, PREPARING, READY, FAILED }

// Holds the chat and the loaded model. A ViewModel survives screen rotation,
// so the model isn't reloaded every time the Activity is recreated.
class ChatViewModel(app: Application) : AndroidViewModel(app) {
    // One dedicated thread runs every model call, so they never overlap.
    private val modelThread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    // Written on the model thread, read every second by the UI thread: @Volatile makes the
    // writes visible to the other thread.
    @Volatile private var current: ModelRun? = null // the current or last message
    @Volatile private var stopped = false
    private var testChat = false
    private var simulatedChat = false
    private val files = PhoneFiles(app)
    private val phone = androidPhone(app, files) // the user's
    private val memoryScreen = MemoryTools(phone.memories, phone.contacts)
    // Both only on the model thread. The simulated phone outlives a chat only if the test goes on in a new one.
    private var simulated: TestPhone? = null
    private var scripted: TestPhone? = null // answers the dialogs of this message. Null: the user does
    private var tools: Tools? = null // this chat's. Null: the next message starts a chat
    private val catalog = Tool.load(resource("tools.json"))
    var prompt by mutableStateOf<ToolPrompt?>(null)
        private set
    private val choices = ModelChoices(app)
    @Volatile private var engine = Engine(app, catalog, ModelConfig.current)
    private val model get() = engine.model
    private val limits get() = engine.limits
    private val agent get() = engine.agent
    private val modelFile get() = engine.file
    private val llama get() = engine.llama
    // Debug builds only: every finished test message goes to test-answers.jsonl, the setup to test-setup.json,
    // for evaluation/scripts/phone.py and evaluation/scripts/speed_test.py.
    private val testDir = if (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        app.getExternalFilesDir(null) else null
    private val testLog = testDir?.let { File(it, "test-answers.jsonl") }
    private var benchmarkPassage: String? = null
    // For the dashboard: reading and generating tokens/s of the last model steps, and this process's last measured RAM.
    @Volatile private var readSpeeds = emptyList<Float>()
    @Volatile private var writeSpeeds = emptyList<Float>()
    @Volatile private var rssBytes: Long? = null
    @Volatile private var loadFailed = false

    // Compose redraws whatever reads these when they change.
    val messages = mutableStateListOf<Message>()
    @Volatile private var reply = LiveReply(model) // the answer being written
    @Volatile private var published = 0L
    // Only for benchmarks: the chat is open over the dashboard, so it shows every piece at once.
    var chatOpen by mutableStateOf(false)
        private set
    // What went wrong with loading or sharing, for the user.
    var status by mutableStateOf("")
        private set
    var stage by mutableStateOf(Stage.LOADING)
        private set
    val ready get() = stage == Stage.READY
    // The first reading of the prompt, from 0 to 1. Null when there is nothing to measure.
    var progress by mutableStateOf<Float?>(null)
        private set
    var models by mutableStateOf(choices.installed())
        private set
    val modelsFolder = app.getExternalFilesDir(null)?.path.orEmpty()
    // The file of the model that is loaded or loading. Null: none yet.
    var modelFileName by mutableStateOf<String?>(null)
        private set
    // Only what the screen shows: the model reasons or not whatever this says.
    var showReasoning by mutableStateOf(choices.showReasoning)
        private set
    var generating by mutableStateOf(false)
        private set
    // The short line of numbers, refreshed every second (also while generating): name and value.
    var stats by mutableStateOf(emptyList<Pair<String, String>>())
        private set
    var folders by mutableStateOf(files.folders())
        private set
    // Text another app shared, waiting for the user's next message. Only in memory.
    var attachment by mutableStateOf<SharedText?>(null)
        private set
    // This chat contains shared text: every action asks first, until New chat (see Guard).
    var asksFirst by mutableStateOf(false)
        private set

    // The model no longer has the messages before this one: they didn't fit in its context. They stay on screen.
    var firstKnown by mutableStateOf(0)
        private set
    // This chat doesn't read or write memories, until New chat.
    var temporary by mutableStateOf(false)
        private set
    // What the Memory screen shows: null until read, and what went wrong with the last change.
    var memories by mutableStateOf<List<Memory>?>(null)
        private set
    var memoryError by mutableStateOf("")
        private set

    init {
        val overnight = Overnight.enabled
        val first = if (overnight || ModelChoices.testStart) ModelConfig.current else choices.first(models)
        if (first != null) load(first) else stage = if (models.isEmpty()) Stage.MISSING else Stage.CHOOSING
        viewModelScope.launch {
            while (true) {
                if (!Overnight.enabled) refreshNumbers() else if (!chatOpen) publish()
                delay(1000)
            }
        }
    }

    // Frees the model in use, then loads another one: two never fit in memory together.
    private fun load(config: ModelConfig) {
        val old = engine
        val next = Engine(getApplication(), catalog, config)
        synchronized(this) {
            engine = next
            stage = Stage.LOADING
        }
        ModelConfig.current = config
        modelFileName = config.fileName
        status = ""
        loadFailed = false
        viewModelScope.launch(modelThread) {
            old.llama.free()
            forgetChat(keepTestData = false)
            start(next)
        }
    }

    // False if the user chose another model in the meantime: then this one has nothing more to say.
    @Synchronized private fun enter(next: Stage, of: Engine): Boolean {
        if (of === engine) stage = next
        return of === engine
    }

    // Loads the model and gets the system prompt ready.
    private fun start(starting: Engine) {
        val overnight = Overnight.enabled
        val llama = starting.llama
        val modelFile = starting.file
        fun failed(reason: String, load: JSONObject? = null) {
            if (!enter(Stage.FAILED, starting)) return
            status = reason
            loadFailed = true
            writeSetup((load ?: setup()).put("overnight", overnight).put("error", reason))
        }
        val beforeLoad = if (overnight) Overnight.snapshot(modelFile) else null
        val loadError = llama.load()
        val afterLoadReads = if (overnight && Overnight.counters) Overnight.storageBytes() else null
        if (!overnight) files.refresh()
        if (loadError != null) {
            return failed(loadError,
                setup().nullable("before_load", beforeLoad).nullable("load_read_bytes", counterDelta(beforeLoad?.storageBytes(), afterLoadReads)))
        }
        if (!enter(Stage.PREPARING, starting)) return
        llama.start()?.let { return failed(it) }
        Log.i("hven", "system prompt ready in %.2f s: %s".format(llama.warmUpSeconds, llama.settings()["prefix"]))
        if (!enter(Stage.READY, starting)) return
        if (!overnight && !ModelChoices.testStart) choices.last = modelFile.name
        val afterWarmup = if (overnight) Overnight.snapshot(modelFile, llama).also(::keepRss) else null
        testDir?.let { dir ->
            val record = setup()
            if (overnight) {
                benchmarkPassage = runCatching { File(dir, BENCH_PASSAGE_FILE).readText() }.getOrNull()
                    ?.takeIf { it.isNotBlank() }
                addOvernightSetup(record, beforeLoad, afterLoadReads, afterWarmup)
            }
            writeTestFile("test-texts.json", JSONObject().putAll(llama.texts()))
            writeSetup(record)
        }
    }

    // Another model, or the same one again after a failure. It starts a new chat. Temporary stays temporary.
    fun switchTo(config: ModelConfig) {
        if (Overnight.enabled) return
        if (ready || generating) stop()
        llama.close()
        stage = Stage.LOADING
        modelFileName = config.fileName
        viewModelScope.launch {
            while (generating) delay(50)
            clearMessages()
            load(config)
        }
    }

    fun retry() = switchTo(model)

    // Looks for model files again, after the user copied one.
    fun findModels() {
        models = choices.installed()
        if (stage == Stage.MISSING && models.isNotEmpty()) choices.first(models)?.let(::load) ?: run { stage = Stage.CHOOSING }
    }

    fun showReasoning(show: Boolean) {
        showReasoning = show
        choices.showReasoning = show
    }

    private fun refreshNumbers() {
        progress = if (stage == Stage.PREPARING) llama.progress else null
        stats = shortStats()
    }

    // Puts the answer so far on the screen. One thread at a time, so an older text never replaces a newer one.
    @Synchronized private fun publish() {
        published = System.nanoTime()
        if (generating) messages[messages.lastIndex] = reply.message(stopping = stopped)
    }

    internal fun openChat(open: Boolean) {
        chatOpen = open
        publish()
    }

    // Runs one user message: the model may call tools, each result going straight back to it, until it answers in
    // plain text (Agent.kt). The screen shows the steps and the answer (Reply.kt).
    fun send(text: String) = send(text, test = null)

    // Runs a regular message or one instrumented debug request on the same loaded engine.
    // The user's messages and test messages never share a chat: test replies are logged and could repeat personal data.
    // test: the whole test message (see sendWhenFree). Its shared text is made up: a real attachment never goes into a test.
    private fun send(text: String, test: JsonObject?, request: BenchRequest? = null, restorePrefix: Boolean = false) {
        if (!ready || generating || text.isBlank()) return
        val simulate = test != null || Overnight.enabled
        if ((testChat != (test != null) || simulate != simulatedChat) && messages.isNotEmpty()) resetChat()
        testChat = test != null
        simulatedChat = simulate
        val scenario = test != null && "id" in test
        val shared = if (test != null) sharedText(null, test.find("shared")) else attachment.also { attachment = null }
        if (shared != null) asksFirst = true
        status = ""
        stopped = false
        reply = LiveReply(model)
        messages += Message(fromUser = true, text = text, shared = shared?.start())
        messages += reply.message(stopping = false)
        generating = true
        val temporaryChat = temporary
        val sent = ModelConfig.now()
        viewModelScope.launch(modelThread) {
            val overnight = Overnight.enabled || request != null
            val restoreStart = System.nanoTime()
            val restored = !restorePrefix || restoreBenchmarkPrefix(test.flag("keep_test_data"))
            val restoreMs = if (restorePrefix) secondsSince(restoreStart) * 1000 else null
            // At most ten times a second. A chat hidden by the dashboard is updated once a second.
            fun update(now: Boolean) {
                if ((!Overnight.enabled || chatOpen) && (now || System.nanoTime() - published > 100_000_000)) publish()
            }
            fun show(piece: String) {
                reply.write(piece)
                update(now = false)
            }
            scripted = if (simulate) testPhone(test ?: JsonObject(emptyMap())) else null
            val now = scripted?.now() ?: sent
            val tools = tools ?: startChat(scripted, temporaryChat).also { tools = it }
            tools.beginTurn(text, sharedText = shared != null, now)
            val readAtStart = if ((!overnight || Overnight.counters) && request?.fixed != true) Overnight.storageBytes() else null
            val start = System.nanoTime()
            val run = llama.run(traced = overnight || scenario) { speeds ->
                keepSpeeds(speeds)
                reply.stepDone()
            }
            val log = InputLog(run)
            current = run
            val report: Report
            if (!restored) {
                report = Report().apply { stop = "restore_failed" }
            } else if (request?.fixed == true) {
                report = probe(run, request, now.toLocalDateTime(), ::show)
            } else {
                val words = if (request?.overflow == true) " apple".repeat(limits.context + 1) else shared?.attachedTo(text) ?: text
                report = agent.run(if (scenario) log else run, words, now, { stopped }, ::show) { call ->
                    reply.begin(call.name)
                    update(now = true)
                    run.tool(call, tools).also {
                        reply.end(it)
                        update(now = true)
                    }
                }
                report.rebuild?.takeIf { it.droppedExchanges > 0 }?.let { firstKnown = messages.size - 2 - 2 * it.keptExchanges }
                if (report.stop == "error") firstKnown = messages.size
            }
            val seconds = secondsSince(start)
            val unfinished = when (report.stop) {
                "context_full" -> "This doesn't fit in what the model can read at once."
                "step_tokens", "message_tokens" -> "The reply was too long, so Hven stopped it."
                "tool_limit" -> "Too many steps for one message."
                "error", "restore_failed" -> "Something went wrong while generating."
                "stopped" -> if (report.done.isEmpty()) "Stopped." else "Stopped. The steps above are already done."
                else -> null
            }
            if (!overnight) Log.i("hven", statsLine())
            // Chats the user types are never saved: they can contain personal data.
            testLog?.takeIf { test != null }?.let { file ->
                val readBytes = counterDelta(readAtStart, if (readAtStart != null) Overnight.storageBytes() else null)
                val record = JSONObject().putAll(run.record(text, report, seconds))
                if (overnight) addOvernightAnswer(record, request, restoreMs, readBytes)
                else record.put("rss_mb", memoryMb("VmRSS")).put("swap_mb", memoryMb("VmSwap"))
                    .nullable("storage_read_mb", readBytes?.div(1_048_576.0))
                if (scenario) {
                    record.put("id", test.text("id")).putAll(JsonObject(scripted!!.record() + ("inputs" to JsonArray(log.entries))))
                    writeTestFile("turn-answer.json", record)
                } else file.appendText(record.toString() + "\n")
            }
            Overnight.progress?.finished = true
            reply.finish(unfinished)
            publish()
            generating = false
        }
    }

    // A fixed-length speed test: one step outside the agent loop.
    private fun probe(run: ModelRun, request: BenchRequest, now: LocalDateTime, show: (String) -> Unit) = Report().apply {
        val passage = benchmarkPassage
        stop = when {
            request.promptTokens <= 0 || request.outputTokens <= 0 || request.overflow -> "invalid_probe"
            passage == null -> "missing_passage"
            else -> {
                val turn = if (request.raw) ModelConfig.Turn("", passage, "")
                    else model.turn("Continue this passage.\n\n$passage", isFirstTurn = true, now)
                if (run.write(turn, 0, request.probe, show = show).ending == Ending.DONE) "answered" else "error"
            }
        }
    }

    private fun addOvernightAnswer(record: JSONObject, request: BenchRequest?, restoreMs: Double?, readBytes: Long?) {
        val fixed = request?.takeIf { it.fixed }
        val probe = fixed?.metrics(llama, record.getString("stop_reason") == "answered")
        val read = if (probe == null) readBytes else probeReads(probe)
        val snapshot = Overnight.snapshot(modelFile, llama.takeIf { fixed?.outputTokens == 256 }).also(::keepRss)
        record.put("kind", "answer").nullable("bench_id", request?.id)
            .put("prefix_tokens", llama.systemTokens).nullable("restore_ms", restoreMs)
            .put("snapshot", snapshot)
            .nullable("storage_read_bytes", read)
            .nullable("storage_read_mb", read?.div(1_048_576.0))
            .nullable("rss_mb", snapshot.optLong("rss_bytes", -1).takeIf { it >= 0 }?.div(1_048_576.0))
            .nullable("swap_mb", snapshot.optLong("swap_bytes", -1).takeIf { it >= 0 }?.div(1_048_576.0))
        if (probe != null) record.put("probe", probe)
    }

    // Test messages from adb (see MainActivity): wait for the model to be free, then send. The fields are those of the
    // laptop's Runner.kt: message, shared, refuse, new_chat and, with it, temporary and keep_test_data. A scenario's have more.
    internal fun sendWhenFree(test: JsonObject, request: BenchRequest?) {
        val text = test.text("message")
        val newChat = test.flag("new_chat")
        val temporaryChat = test.flag("temporary")
        if (stage == Stage.CHOOSING) load(ModelConfig.current)
        viewModelScope.launch {
            while (!ready || generating) delay(200)
            if (request == null) {
                if (newChat) resetChat(test.flag("keep_test_data"), temporaryChat)
                send(text, test)
            } else {
                val reset = newChat || request.fixed
                if (reset) {
                    clearMessages()
                    temporary = temporaryChat
                }
                send(text, test, request, restorePrefix = reset)
            }
        }
    }

    // Writes a correlated snapshot once the current inference ends.
    internal fun snapshotWhenFree(id: String) {
        viewModelScope.launch {
            while (!ready || generating) delay(200)
            withContext(modelThread) {
                val record = JSONObject().put("kind", "snapshot").put("bench_id", id)
                    .put("snapshot", Overnight.snapshot(modelFile, llama))
                testLog?.appendText(record.toString() + "\n")
            }
        }
    }

    // A benchmark case reports a failed cache restore and leaves rebuilding the prefix to normal chat.
    private fun restoreBenchmarkPrefix(keepTestData: Boolean): Boolean {
        forgetChat(keepTestData)
        return llama.restore()
    }

    // The simulated phone, ready for this test message. It goes on with the one that earlier messages changed, if any.
    private fun testPhone(test: JsonObject) =
        (simulated ?: TestPhone(test, ModelConfig::now).also { simulated = it }).also { it.begin(test) }

    // The one place that chooses between the user's phone and the simulated one, for the whole chat.
    private fun startChat(test: TestPhone?, temporaryChat: Boolean) =
        Tools(test?.phone ?: phone, temporaryChat, canPick = test?.canPick ?: true, ::ask)

    private fun forgetChat(keepTestData: Boolean) {
        agent.forget()
        tools = null
        if (!keepTestData) simulated = null
    }

    // Suspend the model loop until Android or the user answers. Stop counts as a no. A test answers from its script.
    private suspend fun ask(request: ToolResult.Pending): Boolean =
        (scripted?.answer(request) ?: withContext(Dispatchers.Main) { if (stopped) false else show(request) }) && !stopped

    private suspend fun show(request: ToolResult.Pending): Boolean {
        val pending = ToolPrompt(request)
        prompt = pending
        return try {
            pending.answer.await()
        } finally {
            prompt = null
        }
    }

    // A new share replaces one that is still waiting. Null: the other app sent no text.
    fun receive(text: SharedText?) {
        if (Overnight.enabled) return
        if (text == null) status = "Hven can only receive text and links." else attachment = text
    }

    fun removeAttachment() { attachment = null }

    fun readMemories() = changeMemories(null)

    fun editMemory(old: Memory, key: String, value: String) = changeMemories {
        val permission = Manifest.permission.READ_CONTACTS
        if (old.kind == "person" && !phone.permissions.granted(permission)) ToolResult.NeedsPermission(listOf(permission))
        else memoryScreen.edit(old, key, value)
    }

    fun forgetMemories(items: List<Memory>) = changeMemories { memoryScreen.forget(items) }

    // A change from the Memory screen, with the dialogs the tools use. The model never hears of it.
    private fun changeMemories(change: (() -> ToolResult)?) {
        viewModelScope.launch {
            suspend fun <T> io(block: () -> T) = withContext(Dispatchers.IO) { block() }
            var result = change?.let { io(it) }
            if (change != null && result is ToolResult.NeedsPermission && show(result)) result = io(change)
            if (result is ToolResult.NeedsPermission) result = ToolResult.Error("Permission denied.")
            if (result is ToolResult.NeedsConfirmation) result = if (show(result)) io(result.execute) else null
            memoryError = (result as? ToolResult.Error)?.line.orEmpty()
            try {
                memories = io(phone.memories::memories)
            } catch (e: StorageException) {
                memoryError = "Couldn't use Hven's storage."
            }
        }
    }

    fun addFolder(tree: Uri) {
        files.addFolder(tree)
        folders = files.folders()
    }

    fun removeFolder(tree: Uri) {
        files.removeFolder(tree)
        folders = files.folders()
    }

    // What this run is made of, for the benchmark: model, settings, tools, and how long loading took.
    private fun setup() = JSONObject()
        .put("time_ms", System.currentTimeMillis())
        .putAll(llama.settings())
        .put("ready", ready)

    // Records the settings reported by the loaded engine and the exact fixture the run can see.
    private fun addOvernightSetup(record: JSONObject, before: JSONObject?, afterLoadReads: Long?, after: JSONObject?) {
        record.putAll(llama.loaded()).put("overnight", true)
            .put("bench_counters", Overnight.counters)
            .put("dashboard", Overnight.dashboard)
            .put("dashboard_night", Overnight.night(getApplication()))
            .put("time_zone", ZoneId.systemDefault().id)
            .put("backend", "cpu")
            .put("android_fingerprint", Build.FINGERPRINT)
            .nullable("android_soc", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null)
            .put("passage_ready", benchmarkPassage != null)
            .put("fixture", fixture(Overnight.missingFile))
            .nullable("before_load", before)
            .nullable("after_warmup", after)
            .nullable("load_read_bytes", counterDelta(before?.storageBytes(), afterLoadReads))
            .nullable("warmup_read_bytes", counterDelta(afterLoadReads, after?.storageBytes()))
    }

    // Whether the simulated files suit the benchmark: its missing-file query must really find nothing.
    private fun fixture(missing: String): JSONObject {
        val ready = missing.isNotBlank() && rank(missing, TestPhone(JsonObject(emptyMap()), ModelConfig::now).phone.files.files()) { it.name }.isEmpty()
        val errors = if (ready) emptyList() else listOf("The missing-file query must return zero matches: $missing")
        return JSONObject().put("ready", ready).put("missing_filename", missing).put("errors", JSONArray(errors))
    }

    // Publish the complete setup record for adb polling.
    private fun writeSetup(record: JSONObject) = writeTestFile("test-setup.json", record)

    // Debug builds only. The file appears complete, because a script may be waiting for it.
    private fun writeTestFile(name: String, record: JSONObject) {
        val dir = testDir ?: return
        val staging = File(dir, "$name.tmp")
        staging.writeText(record.toString())
        check(staging.renameTo(File(dir, name)))
    }

    // The numbers of the current (or last) answer. Safe to call from any thread.
    private fun statsLine(): String {
        val ram = "RAM ${memoryMb("VmRSS")} MB · swap ${memoryMb("VmSwap")} MB"
        if (!ready) return ram
        val (promptTokens, promptMs, generatedTokens, generateMs) = llama.stats()
        return "load %.1f s · warm-up %.1f s · first word %.1f s\nprompt %.0f tok, %.0f tok/s · answer %.0f tok, %.1f tok/s · %s".format(
            llama.loadSeconds,
            llama.warmUpSeconds,
            current?.firstWordSeconds ?: 0.0,
            promptTokens, perSecond(promptTokens, promptMs),
            generatedTokens, perSecond(generatedTokens, generateMs),
            ram,
        )
    }

    // The two or three numbers worth seeing all the time.
    private fun shortStats(): List<Pair<String, String>> {
        val ram = "RAM" to gigabytes(memoryMb("VmRSS"))
        if (!ready) return listOf(ram)
        val (_, _, written, ms) = llama.stats()
        val first = current?.firstWordSeconds ?: 0.0
        if (first == 0.0) return listOf("Ready in" to seconds(llama.loadSeconds + llama.warmUpSeconds), ram)
        return listOf("First word" to seconds(first), "Writing" to perSecondText(written, ms), ram)
    }

    // Every number of the last answer and of the loaded model, for the numbers sheet.
    internal fun details(): List<SettingsGroup> {
        val ready = ready
        val (read, readMs, written, writeMs) = if (ready) llama.stats() else DoubleArray(4)
        val run = current
        val used = if (ready) (run?.contextUsed?.takeIf { messages.isNotEmpty() }?.plus(read.toInt() + written.toInt()) ?: llama.systemTokens) else 0
        fun tokens(count: Int) = "%,d tokens".format(Locale.US, count)
        val (name, quantization) = modelName(model.fileName)
        return listOf(
            SettingsGroup("Last answer", listOf(
                "First word" to seconds(run?.firstWordSeconds ?: 0.0),
                "First word of the answer" to seconds(run?.firstShownSeconds ?: 0.0),
                "Read" to tokens(read.toInt()),
                "Reading speed" to perSecondText(read, readMs),
                "Written" to tokens(written.toInt()),
                "Writing speed" to perSecondText(written, writeMs),
            )),
            SettingsGroup("Memory", listOf(
                "RAM" to "${memoryMb("VmRSS")} MB",
                "Swap" to "${memoryMb("VmSwap")} MB",
                "Context used" to tokens(used),
                "Context free" to tokens(if (ready) limits.context - used else 0),
            )),
            SettingsGroup("Start", listOf(
                "Loading" to seconds(llama.loadSeconds),
                "Getting ready" to seconds(llama.warmUpSeconds),
                "Instructions" to if (!ready) NONE else if (llama.fromCopy) "Saved copy" else "Read again",
                "Instructions and tools" to tokens(llama.systemTokens),
            )),
            SettingsGroup("Model", listOf(
                "Name" to name,
                "Quantization" to quantization,
                "File" to gigabytes(modelFile.length() / 1_048_576),
                "Reasoning" to if (thinks()) "On" else "Off",
                "Temperature, Top P, Top K" to "${model.temperature}, ${model.topP}, ${model.topK}",
                "Repeat, presence" to "${model.repeatPenalty}, ${model.presencePenalty}",
                "Reading, writing threads" to "${Cpu.threads(ModelConfig.promptThreads)}, ${Cpu.threads(ModelConfig.generationThreads)}",
                "Longest step, longest reply" to "%,d, %,d".format(Locale.US, limits.stepTokens, limits.messageTokens),
            )),
        )
    }

    private fun keepRss(snapshot: JSONObject) {
        rssBytes = snapshot.optLong("rss_bytes", -1).takeIf { it >= 0 }
    }

    private fun keepSpeeds(stats: DoubleArray) {
        readSpeeds = readSpeeds.adding(stats[0], stats[1])
        writeSpeeds = writeSpeeds.adding(stats[2], stats[3])
    }

    // What the benchmark dashboard shows now. Only reads counters that are safe while the model works.
    internal fun dashboard(): DashboardState {
        val run = current
        val progress = Overnight.progress
        val writing = run?.phase == ModelRun.Phase.WRITING
        val (readTokens, readMs, writtenTokens, writeMs) = if (writing) llama.stats() else DoubleArray(4)
        val (name, quantization) = modelName(model.fileName)
        val firstToken = run?.firstWordSeconds?.takeIf { it > 0 }
        return DashboardState(
            activity = when {
                loadFailed -> "Failed"
                !ready -> "Loading"
                !generating -> "Waiting"
                run?.phase == ModelRun.Phase.READING || writing && writtenTokens == 0.0 -> "Reading"
                writing -> "Generating"
                else -> "Running tool"
            },
            model = name,
            details = "$quantization  ·  Thinking ${if (thinks()) "on" else "off"}  ·  ${contextText(limits.context)} context",
            done = progress?.done ?: 0,
            cases = progress?.cases ?: 0,
            running = generating,
            elapsed = progress?.elapsed(benchClock()).orEmpty(),
            place = progress?.run { "$suiteText  ·  Profile $profile/$profiles" }.orEmpty(),
            round = progress?.run { "Round $round/$rounds" }.orEmpty(),
            reading = readSpeeds.adding(readTokens, readMs),
            generating = writeSpeeds.adding(writtenTokens, writeMs),
            caseLabel = progress?.takeIf { it.case > 0 }?.run { "Case $case  /  $name" } ?: "No case yet",
            caseTitle = messages.lastOrNull { it.fromUser }?.text?.lineSequence()?.first() ?: "Getting the model ready",
            contextUsed = run?.run { contextUsed + (readTokens + writtenTokens).toInt() } ?: llama.systemTokens,
            systemTokens = llama.systemTokens,
            contextSize = limits.context,
            sampling = "Temp ${model.temperature}  ·  Top P ${model.topP}  ·  Top K ${model.topK}",
            seed = "Seed ${ModelConfig.seed}",
            timing = "First token ${firstToken?.let { "%.1f s".format(Locale.US, it) } ?: "–"}  ·  " +
                "RSS ${rssBytes?.let { "%.1f GiB".format(Locale.US, it / 1_073_741_824.0) } ?: "–"}",
            battery = "Battery ${progress?.batteryC?.let { "%.0f°C".format(Locale.US, it) } ?: "–"}",
        )
    }

    private fun thinks() = (model as? Lfm25)?.thinking == true

    // The settings sheet of the dashboard.
    internal fun runSettings(): List<SettingsGroup> {
        val progress = Overnight.progress
        val (name, quantization) = modelName(model.fileName)
        fun threads(count: Int) = Cpu.threads(count).toString()
        return listOf(
            SettingsGroup(progress?.run { "Profile $profile of $profiles · Round $round of $rounds" } ?: "Model", listOf(
                "Model" to name,
                "Quantization" to quantization,
                "Thinking" to if (thinks()) "Allowed" else "Off",
                "Seed" to "${ModelConfig.seed}",
                "Temperature / Top P / Top K" to "${model.temperature} / ${model.topP} / ${model.topK}",
                "Repeat / Presence" to "${model.repeatPenalty} / ${model.presencePenalty}",
                "Read / Write threads" to "${threads(ModelConfig.promptThreads)} / ${threads(ModelConfig.generationThreads)}",
            )),
            SettingsGroup("Effective limits", listOf(
                "Context" to "%,d".format(Locale.US, limits.context),
                "History / Final reserve" to "%,d / %,d".format(Locale.US, limits.historyTokens, limits.answerTokens),
                "Per step / Message" to "%,d / %,d".format(Locale.US, limits.stepTokens, limits.messageTokens),
                "Calls / Failed attempts in a row" to "${limits.attempts} / ${limits.failures}",
            )),
            SettingsGroup("Run", listOf("Suite" to (progress?.suiteText ?: "–"), "Phone" to Build.MODEL)),
        )
    }

    // Stops the answer and any tool calls still to come.
    fun stop() {
        stopped = true
        prompt?.answer?.complete(false)
        llama.stop()
        publish()
    }

    // The user's New chat also discards shared text that was never sent. It waits for an answer being written to stop.
    fun newChat(temporaryChat: Boolean = false) {
        if (!ready || Overnight.enabled) return
        if (generating) stop()
        attachment = null
        viewModelScope.launch {
            while (generating) delay(50)
            resetChat(temporaryChat = temporaryChat)
        }
    }

    private fun clearMessages() {
        messages.clear()
        asksFirst = false
        firstKnown = 0
        status = ""
    }

    private fun resetChat(keepTestData: Boolean = false, temporaryChat: Boolean = false) {
        if (!ready || generating) return
        clearMessages()
        temporary = temporaryChat
        viewModelScope.launch(modelThread) {
            if (!llama.newChat()) status = "Couldn't read the system prompt."
            forgetChat(keepTestData)
        }
    }

    // The screen is gone for good: stop generating, then free the model on its thread.
    override fun onCleared() {
        stop()
        llama.close()
        files.close()
        CoroutineScope(modelThread).launch {
            llama.free()
            modelThread.close()
        }
    }
}

private const val NONE = "–" // a number that wasn't measured

private fun seconds(value: Double) = if (value > 0) "%.1f s".format(Locale.US, value) else NONE

private fun perSecondText(count: Double, ms: Double) = if (count > 0 && ms > 0) "%.1f tok/s".format(Locale.US, perSecond(count, ms)) else NONE

private fun gigabytes(mb: Long) = "%.1f GB".format(Locale.US, mb * 1_048_576 / 1e9)

private fun perSecond(count: Double, ms: Double) = if (ms > 0) count / ms * 1000 else 0.0

// The last speeds with one more, if it was measured.
private fun List<Float>.adding(tokens: Double, ms: Double) =
    if (tokens > 0 && ms > 0) (this + perSecond(tokens, ms).toFloat()).takeLast(SPARK_STEPS) else this

// Totals the two native phases only when both were measured.
private fun probeReads(probe: JSONObject): Long? {
    val prefill = probe.optLong("prefill_read_bytes", -1)
    val decode = probe.optLong("decode_read_bytes", -1)
    return if (prefill >= 0 && decode >= 0) prefill + decode else null
}

// A memory figure of this process in MB, from a /proc/self/status line like "VmSwap:   1922028 kB".
// VmRSS is what's in RAM now; VmSwap is what Android moved out to swap.
private fun memoryMb(field: String): Long =
    File("/proc/self/status").readLines()
        .first { it.startsWith("$field:") }
        .split(Regex("\\s+"))[1].toLong() / 1024

// The start of the shared text on one line, to recognize it.
internal fun SharedText.start() = text.replace(Regex("\\s+"), " ").let { if (it.length > 120) it.take(120) + "…" else it }
