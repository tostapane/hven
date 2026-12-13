// The chat screen, its model-thread conversation, and the existing debug test log.
package io.github.tostapane.hven

import android.app.Application
import android.content.pm.ApplicationInfo
import android.database.SQLException
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.time.LocalDateTime
import java.time.ZoneId
import java.util.Locale
import java.util.concurrent.Executors

data class Message(val fromUser: Boolean, val text: String)

// Holds the chat and the loaded model. A ViewModel survives screen rotation,
// so the model isn't reloaded every time the Activity is recreated.
class ChatViewModel(app: Application) : AndroidViewModel(app) {
    // One dedicated thread runs every model call, so they never overlap.
    private val modelThread = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    // Written on the model thread, read every second by the UI thread: @Volatile makes the
    // writes visible to the other thread.
    @Volatile private var handle = 0L
    @Volatile private var loadSeconds = 0.0
    @Volatile private var warmUpSeconds = 0.0
    // The model's memory right after the system turn, and the text it was made from: New chat restores it.
    private var prefix: ByteBuffer? = null
    private val prefixRecord = JSONObject() // for the benchmark: where the copy came from, its size and the times
    private var systemTokens = 0
    @Volatile private var current: ModelRun? = null // the current or last message
    @Volatile private var stopped = false
    private var testChat = false
    private var scriptedYes: Boolean? = null // what a test answers to every dialog. Null: the user answers
    private val files = Files(app)
    private val tools = Tools(app, files)
    private val catalog = app.assets.open("tools.json").bufferedReader().use { Tool.load(it.readText()) }
    private val systemTurn by lazy { model.systemTurn(catalog) }
    var prompt by mutableStateOf<ToolPrompt?>(null)
        private set
    // Picked before this is created (MainActivity); a model switch means a new app start.
    private val model = ModelConfig.current
    private val repackNonExperts = ModelConfig.repackNonExperts && model.fileName == Lfm25.Q4_FILE_NAME
    private val limits = model.limits.let { deviceLimits[Build.MODEL]?.invoke(it) ?: it }.let(ModelConfig.overrideLimits)
    private val agent = Agent(model, catalog, limits)
    private val modelFile = File(app.getExternalFilesDir(null), model.fileName)
    // Debug builds only: every finished test message goes to test-answers.jsonl, the setup to test-setup.json,
    // for scripts/phone.py and scripts/speed_test.py.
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
    // The answer being written. StringBuffer: the model's thread adds to it while the screen's thread may read it.
    @Volatile private var answer = StringBuffer()
    // Only for benchmarks: the chat is open over the dashboard, so it shows every piece at once.
    var chatOpen by mutableStateOf(false)
        private set
    var status by mutableStateOf("Loading model…")
        private set
    var ready by mutableStateOf(false)
        private set
    var generating by mutableStateOf(false)
        private set
    // Speed and memory numbers, refreshed every second (also while generating).
    var stats by mutableStateOf("")
        private set
    var folders by mutableStateOf(files.folders())
        private set
    // Text another app shared, waiting for the user's next message. Only in memory.
    var attachment by mutableStateOf<SharedText?>(null)
        private set
    // This chat contains shared text: every action asks first, until New chat (see Guard).
    var asksFirst by mutableStateOf(false)
        private set

    // Older messages no longer fit in the model's context. They stay on screen.
    var forgotOlder by mutableStateOf(false)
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
        viewModelScope.launch(modelThread) {
            if (!Cpu.supported()) {
                status = "This phone's processor isn't supported: Hven needs ARM dot product and FP16."
                return@launch
            }
            val overnight = Overnight.enabled
            fun failed(reason: String, load: JSONObject? = null) {
                status = reason
                loadFailed = true
                writeSetup((load ?: setup()).put("overnight", overnight).put("error", reason))
            }
            limits.invalid()?.let { return@launch failed(it) }
            val beforeLoad = if (overnight) Overnight.snapshot(modelFile) else null
            val start = System.nanoTime()
            handle = LlamaEngine.load(
                modelFile.path,
                limits.context,
                Cpu.threads(ModelConfig.promptThreads),
                Cpu.threads(ModelConfig.generationThreads),
                if (ModelConfig.pin) Cpu.cores else IntArray(0),
                model.temperature,
                model.topK,
                model.topP,
                model.presencePenalty,
                model.repeatPenalty,
                model.repack,
                repackNonExperts,
                ModelConfig.prefetchThreads,
                ModelConfig.warmMb,
                ModelConfig.promptChunk,
                ModelConfig.randomAccess,
                app.assets.open(model.grammarFile).bufferedReader().use { it.readText() },
                model.toolCallStart,
                model.bannedTokens.toTypedArray(),
                ModelConfig.seed,
            )
            loadSeconds = secondsSince(start)
            val afterLoadReads = if (overnight && Overnight.counters) Overnight.storageBytes() else null
            if (!overnight) files.refresh()
            if (handle == 0L) {
                return@launch failed("Can't load the model from ${modelFile.path} with ${limits.context} tokens of context",
                    setup().nullable("before_load", beforeLoad).nullable("load_read_bytes", counterDelta(beforeLoad?.storageBytes(), afterLoadReads)))
            }
            status = "Getting ready…"
            if (!warmUp()) return@launch failed("Couldn't read the system prompt: it may not fit in ${limits.context} tokens.")
            val loaded = LlamaEngine.configuration(handle)
            limits.unfit(loaded[0], loaded[8], systemTokens)?.let { return@launch failed(it) }
            ready = true
            status = ""
            val afterWarmup = if (overnight) Overnight.snapshot(modelFile, handle, scan = true).also(::keepRss) else null
            testDir?.let { dir ->
                val record = setup()
                if (overnight) {
                    benchmarkPassage = runCatching { File(dir, BENCH_PASSAGE_FILE).readText() }.getOrNull()
                        ?.takeIf { it.isNotBlank() }
                    addOvernightSetup(record, beforeLoad, afterLoadReads, afterWarmup)
                }
                writeSetup(record)
            }
        }
        viewModelScope.launch {
            while (true) {
                if (!Overnight.enabled) stats = statsLine()
                else if (!chatOpen) publish()
                delay(1000)
            }
        }
    }

    // Puts the answer so far in its bubble. One thread at a time, so an older text never replaces a newer one.
    @Synchronized private fun publish() {
        if (generating) messages[messages.lastIndex] = Message(fromUser = false, text = answer.toString())
    }

    internal fun openChat(open: Boolean) {
        chatOpen = open
        publish()
    }

    // Runs one user message: the model may call tools, each result going straight back to it, until it answers in
    // plain text (Agent.kt). The bubble shows the calls, their results and the answer.
    fun send(text: String) = send(text, request = null, restorePrefix = false)

    // Runs a regular message or one instrumented debug request on the same loaded engine.
    // The user's messages and test messages never share a chat: test replies are logged and could repeat personal data.
    // testText is made-up shared text for a test. A real attachment never goes into a test message.
    // refuse: the test says no to every dialog of this message.
    private fun send(
        text: String, request: BenchRequest?, restorePrefix: Boolean, debugMessage: Boolean = false, testText: SharedText? = null,
        keepTestData: Boolean = false, refuse: Boolean = false,
    ) {
        if (!ready || generating || text.isBlank()) return
        val test = request != null || debugMessage
        if (test != testChat && messages.isNotEmpty()) resetChat()
        testChat = test
        val shared = if (test) testText else attachment.also { attachment = null }
        if (shared != null) asksFirst = true
        messages += Message(fromUser = true, text = if (shared == null) text else "$text\n\nShared text: ${shared.start()}")
        messages += Message(fromUser = false, text = "")
        answer = StringBuffer()
        generating = true
        stopped = false
        val temporaryChat = temporary
        val now = ModelConfig.now()
        viewModelScope.launch(modelThread) {
            scriptedYes = if (test || Overnight.enabled) !refuse else null
            val overnight = Overnight.enabled || request != null
            val restoreStart = System.nanoTime()
            val restored = !restorePrefix || restoreBenchmarkPrefix(keepTestData)
            val restoreMs = if (restorePrefix) secondsSince(restoreStart) * 1000 else null
            fun show(piece: String) {
                answer.append(piece)
                if (!Overnight.enabled || chatOpen) publish() // a hidden chat is updated once a second
            }
            tools.beginTurn(text, sharedText = shared != null, temporary = temporaryChat, now)
            val readAtStart = if ((!overnight || Overnight.counters) && request?.fixed != true) Overnight.storageBytes() else null
            val start = System.nanoTime()
            val run = ModelRun(handle, systemTokens, prefix, traced = overnight, stepDone = ::keepSpeeds)
            current = run
            val report: Report
            val traces = mutableListOf<JSONObject>() // one per call that ran
            if (!restored) {
                report = Report().apply { stop = "restore_failed" }
            } else if (request?.fixed == true) {
                report = probe(run, request, now.toLocalDateTime(), ::show)
            } else {
                val message = if (request?.overflow == true) " apple".repeat(limits.context + 1) else shared?.attachedTo(text) ?: text
                report = agent.run(run, message, now, { stopped }, ::show) { call ->
                    val trace = if (overnight) JSONObject().put("dispatch", "skipped").also(traces::add) else null
                    val toolStart = System.nanoTime()
                    runTool(call, trace, debugMessage).also {
                        run.steps.put(JSONObject().put("tool", call.name).put("tool_s", secondsSince(toolStart)))
                    }
                }
                if ((report.rebuild?.droppedExchanges ?: 0) > 0 || report.stop == "error") forgotOlder = true
            }
            val seconds = secondsSince(start)
            val unfinished = when (report.stop) {
                "context_full" -> "This doesn't fit in what the model can read at once."
                "step_tokens", "message_tokens" -> "The reply was too long, so Hven stopped it."
                "tool_limit" -> "Too many steps for one message."
                "error", "restore_failed" -> "Something went wrong while generating."
                "stopped" -> ""
                else -> null
            }
            status = unfinished.orEmpty()
            if (unfinished != null && report.done.isNotEmpty()) show("\n\nDone before stopping:\n" + report.done.joinToString("\n") { "- $it" })
            if (!overnight) Log.i("hven", statsLine())
            // Chats the user types are never saved: they can contain personal data.
            testLog?.takeIf { test }?.let { log ->
                val readBytes = counterDelta(readAtStart, if (readAtStart != null) Overnight.storageBytes() else null)
                val record = answerRecord(text, run, report, traces, seconds)
                if (overnight) addOvernightAnswer(record, run, request, restoreMs, readBytes)
                else record.put("rss_mb", memoryMb("VmRSS")).put("swap_mb", memoryMb("VmSwap"))
                    .nullable("storage_read_mb", readBytes?.div(1_048_576.0))
                log.appendText(record.toString() + "\n")
            }
            Overnight.progress?.finished = true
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
                if (run.write(turn, 0, request, show).result == LlamaEngine.DONE) "answered" else "error"
            }
        }
    }

    // What every test message logs: the answer, the tools and how the agent loop went.
    private fun answerRecord(message: String, run: ModelRun, report: Report, traces: List<JSONObject>, seconds: Double): JSONObject {
        val ran = traces.iterator()
        val calls = report.attempts.map {
            val result = it.result
            (if (it.ran && ran.hasNext()) ran.next() else JSONObject().put("dispatch", "skipped"))
                .put("name", it.call.name).put("args", JSONObject(it.call.args.toString())).put("result", result.line)
                .put("action", it.call.tool.action)
                .put("outcome", when (result) {
                    is ToolResult.Success -> "success"
                    is ToolResult.Error -> if (it.ran) "error" else "repeated"
                    is ToolResult.Final -> result.stop
                })
        }
        return JSONObject()
            .put("message", message)
            .put("outputs", run.outputs)
            .put("results", JSONArray(report.attempts.map { it.result.line }))
            .put("tool_calls", JSONArray(calls))
            .put("seconds", seconds)
            .put("first_word", run.firstWordSeconds)
            .put("result", when (report.stop) {
                "answered", "refused", "opened_app" -> "done"
                "step_tokens", "message_tokens" -> "token_limit"
                else -> report.stop
            })
            .put("stop_reason", report.stop)
            .nullable("tools_closed_by", report.closedBy)
            .put("steps", run.steps)
            .put("prompt_tokens", run.counts[0])
            .put("prompt_ms", run.counts[1])
            .put("answer_tokens", if (Overnight.enabled) run.outputTokens else run.counts[2])
            .put("answer_ms", run.counts[3])
            .put("context_used", run.used())
            .put("context_peak", maxOf(report.contextPeak, run.used()))
            .put("rebuilds", if (report.rebuild == null) 0 else 1)
            .nullable("rebuild", report.rebuild?.let {
                JSONObject().put("kept_tokens", it.keptTokens).put("kept_exchanges", it.keptExchanges)
                    .put("dropped_exchanges", it.droppedExchanges).put("task_tokens", it.taskTokens).put("ms", it.ms)
            })
            .nullable("final_answer", report.answer)
    }

    private fun addOvernightAnswer(record: JSONObject, run: ModelRun, request: BenchRequest?, restoreMs: Double?, readBytes: Long?) {
        val fixed = request?.takeIf { it.fixed }
        val probe = fixed?.metrics(handle, record.getString("stop_reason") == "answered")
        val read = if (probe == null) readBytes else probeReads(probe)
        val snapshot = Overnight.snapshot(modelFile, handle, scan = fixed?.outputTokens == 256).also(::keepRss)
        record.put("kind", "answer").nullable("bench_id", request?.id)
            .put("prefix_tokens", systemTokens).nullable("restore_ms", restoreMs)
            .put("processed_prompt_tokens", run.processedPrompt).put("end_tokens", run.endTokens)
            .put("snapshot", snapshot)
            .nullable("storage_read_bytes", read)
            .nullable("storage_read_mb", read?.div(1_048_576.0))
            .nullable("rss_mb", snapshot.optLong("rss_bytes", -1).takeIf { it >= 0 }?.div(1_048_576.0))
            .nullable("swap_mb", snapshot.optLong("swap_bytes", -1).takeIf { it >= 0 }?.div(1_048_576.0))
        if (probe != null) record.put("probe", probe)
    }

    // Test messages from adb (see MainActivity): wait for the model to be free, then send. Both flags need newChat:
    // keepTestData goes on with what the test saved, temporaryChat starts a temporary chat. refuse answers no to every dialog.
    internal fun sendWhenFree(
        text: String, newChat: Boolean, request: BenchRequest?, testText: SharedText?, keepTestData: Boolean, temporaryChat: Boolean,
        refuse: Boolean,
    ) {
        viewModelScope.launch {
            while (!ready || generating) delay(200)
            if (request == null) {
                if (newChat) resetChat(keepTestData, temporaryChat)
                send(text, null, restorePrefix = false, debugMessage = true, testText = testText, refuse = refuse)
            } else {
                val reset = newChat || request.fixed
                if (reset) {
                    messages.clear()
                    asksFirst = false
                    forgotOlder = false
                    temporary = temporaryChat
                }
                send(text, request, restorePrefix = reset, testText = testText, keepTestData = keepTestData, refuse = refuse)
            }
        }
    }

    // Writes a correlated snapshot once the current inference ends.
    internal fun snapshotWhenFree(id: String) {
        viewModelScope.launch {
            while (!ready || generating) delay(200)
            withContext(modelThread) {
                val record = JSONObject().put("kind", "snapshot").put("bench_id", id)
                    .put("snapshot", Overnight.snapshot(modelFile, handle, scan = true))
                testLog?.appendText(record.toString() + "\n")
            }
        }
    }

    // A benchmark case reports a failed cache restore and leaves rebuilding the prefix to normal chat.
    private fun restoreBenchmarkPrefix(keepTestData: Boolean): Boolean {
        agent.forget()
        tools.forget(keepTestData)
        return restorePrefix()
    }

    // Suspend the model loop until Android or the user answers. Stop also releases the wait. A test answers from its script.
    private suspend fun ask(request: ToolResult.Pending): Boolean =
        scriptedYes ?: withContext(Dispatchers.Main) { if (stopped) false else show(request) }

    private suspend fun show(request: ToolResult.Pending): Boolean {
        val pending = ToolPrompt(request)
        prompt = pending
        return try {
            pending.answer.await()
        } finally {
            prompt = null
        }
    }

    // Runs one call with the dialogs it needs, all part of the same attempt. Any no ends the message.
    private suspend fun runTool(call: ToolCall, trace: JSONObject?, debugMessage: Boolean): ToolResult.Finished {
        fun no(line: String) = ToolResult.Final(line, "refused").also { trace?.put("dispatch", "refused") }
        var approved = false
        fun dispatch() = tools.run(call, trace, debugMessage, approved)
        var result = dispatch()
        if (result is ToolResult.NeedsPermission) {
            if (ask(result) && !stopped) result = dispatch()
            if (result is ToolResult.NeedsPermission) return no("Permission denied.")
        }
        if (result is ToolResult.NeedsApproval) {
            if (!ask(result) || stopped) return no("Cancelled.")
            approved = true // also for the retry after choosing a calendar
            result = result.execute()
        }
        if (result is ToolResult.ChooseCalendar) {
            if (!ask(result) || stopped) return no("Calendar selection cancelled.")
            result = dispatch()
        }
        if (result is ToolResult.NeedsConfirmation) {
            if (!ask(result) || stopped) return no("Cancelled.")
            result = result.execute()
        }
        if (result is ToolResult.Sent) {
            val kept = scriptedYes != null || keptScreen()
            result = if (kept) ToolResult.Success(result.line) else ToolResult.Final(result.line, "opened_app")
        }
        if (result is ToolResult.Success && trace?.has("resolved") == false) trace.put("resolved", result.line)
        return result as? ToolResult.Finished ?: ToolResult.Error("Access changed. Please retry.")
    }

    // After a silent request: whether the other app left Hven on screen, or showed something of its own.
    private suspend fun keptScreen(): Boolean {
        delay(SETTLE_MS)
        repeat(10) { if (!MainActivity.onScreen) delay(SETTLE_MS) }
        return MainActivity.onScreen
    }

    // A new share replaces one that is still waiting. Null: the other app sent no text.
    fun receive(text: SharedText?) {
        if (Overnight.enabled) return
        if (text == null) status = "Hven can only receive text and links." else attachment = text
    }

    fun removeAttachment() { attachment = null }

    fun readMemories() = changeMemories(null)

    fun editMemory(old: Memory, key: String, value: String) = changeMemories { tools.editMemory(old, key, value) }

    fun forgetMemories(items: List<Memory>) = changeMemories { tools.forgetMemories(items) }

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
                memories = io(tools::savedMemories)
            } catch (e: SQLException) {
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
        .put("model", modelFile.name)
        .put("model_mb", modelFile.length() / 1_048_576)
        .also { limits.byName().forEach { (name, value) -> it.put(name, value) } }
        .put("prompt_threads", ModelConfig.promptThreads)
        .put("generation_threads", ModelConfig.generationThreads)
        .put("prefetch_threads", ModelConfig.prefetchThreads)
        .put("warm_mb", ModelConfig.warmMb)
        .put("prompt_chunk", ModelConfig.promptChunk)
        .put("random_access", ModelConfig.randomAccess)
        .put("pin", ModelConfig.pin)
        .put("banned_tokens", JSONArray(model.bannedTokens))
        .put("temperature", model.temperature.toDouble())
        .put("top_k", model.topK)
        .put("top_p", model.topP.toDouble())
        .put("presence_penalty", model.presencePenalty.toDouble())
        .put("repeat_penalty", model.repeatPenalty.toDouble())
        .put("repack", model.repack)
        .put("repack_non_experts", repackNonExperts)
        .put("seed", ModelConfig.seed)
        .put("clock", ModelConfig.clock?.toString() ?: "real")
        .put("tools", JSONArray(catalog.map { it.name }))
        .put("system_tokens", systemTokens)
        .put("folders", JSONArray(files.folders().map(::folderName)))
        .put("load_s", loadSeconds)
        .put("warm_up_s", warmUpSeconds)
        .put("prefix_cache", ModelConfig.prefixCache)
        .put("prefix", prefixRecord)
        .put("ready", ready)

    // Records the settings reported by the loaded engine and the exact fixture the run can see.
    private fun addOvernightSetup(record: JSONObject, before: JSONObject?, afterLoadReads: Long?, after: JSONObject?) {
        val loaded = LlamaEngine.configuration(handle)
        val packing = LlamaEngine.repackStats(handle)
        record.put("overnight", true)
            .put("bench_counters", Overnight.counters)
            .put("dashboard", Overnight.dashboard)
            .put("dashboard_night", Overnight.night(getApplication()))
            .put("model_key", ModelConfig.MODELS.entries.first { it.value === model }.key)
            .put("model_description", LlamaEngine.modelDescription(handle))
            .put("time_zone", ZoneId.systemDefault().id)
            .put("backend", "cpu")
            .put("android_fingerprint", Build.FINGERPRINT)
            .nullable("android_soc", if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else null)
            .put("loaded", JSONObject().put("context", loaded[0])
                .put("prompt_threads", loaded[1]).put("generation_threads", loaded[2])
                .put("batch", loaded[3]).put("prompt_chunk", loaded[4])
                .put("prefetch_threads", loaded[5]).put("warm_mb", loaded[6])
                .put("random_access_ranges", loaded[7]).put("trained_context", loaded[8]))
            .put("repacked_weight_bytes", packing[0])
            .put("expert_weight_bytes", packing[1])
            .put("mapped_expert_bytes", packing[2])
            .put("passage_ready", benchmarkPassage != null)
            .put("fixture", files.benchmarkFixture(Overnight.missingFile))
            .nullable("before_load", before)
            .nullable("after_warmup", after)
            .nullable("load_read_bytes", counterDelta(before?.storageBytes(), afterLoadReads))
            .nullable("warmup_read_bytes", counterDelta(afterLoadReads, after?.storageBytes()))
    }

    // Publish the complete setup record for adb polling.
    private fun writeSetup(record: JSONObject) {
        val dir = testDir ?: return
        val staging = File(dir, "test-setup.json.tmp")
        staging.writeText(record.toString())
        check(staging.renameTo(File(dir, "test-setup.json")))
    }

    // Puts the system turn (prompt + tools) in the model's memory at app start, on the model thread: from the saved copy,
    // or by reading it. Then it's restored too, so every chat starts from exactly the same numbers.
    private fun warmUp(): Boolean {
        val start = System.nanoTime()
        fun ms(since: Long) = secondsSince(since) * 1000
        LlamaEngine.reset(handle)
        systemTokens = LlamaEngine.count(handle, systemTurn.toByteArray(), ByteArray(0), ByteArray(0))
        val packing = if (model.repack) "repacked" else if (repackNonExperts) "partly-repacked" else "plain"
        val cache = if (!ModelConfig.prefixCache) null else PrefixCache(getApplication<Application>().cacheDir, "${model.fileName}.$packing", mapOf(
            "model" to "${modelFile.length()} bytes, ${modelFile.lastModified()}",
            "prompt" to sha256(systemTurn),
            "engine" to LlamaEngine.stateFormat(),
        ))
        prefix = cache?.load()
        prefixRecord.put("check_ms", ms(start))
        var restoring = System.nanoTime()
        val hit = prefix != null && restorePrefix()
        if (!hit) {
            if (prefix != null) cache?.delete()
            prefixRecord.nullable("reason", if (prefix != null) "refused by the engine" else cache?.miss)
            LlamaEngine.reset(handle)
            val reading = System.nanoTime()
            systemTokens = LlamaEngine.prefill(handle, systemTurn.toByteArray(), ByteArray(0), ByteArray(0))
            if (systemTokens < 0) return false
            prefixRecord.put("read_ms", ms(reading))
            val writing = System.nanoTime()
            val state = ByteBuffer.allocateDirect(LlamaEngine.stateSize(handle).toInt())
            if (!LlamaEngine.saveState(handle, state)) return false
            val saved = cache?.save(state)
            if (cache != null) prefixRecord.put("write_ms", ms(writing)).put("saved", saved != null)
            prefix = saved ?: state // can't be written: it stays in RAM
            restoring = System.nanoTime()
            if (!restorePrefix()) return false
        }
        prefixRecord.put("result", if (cache == null) "bypass" else if (hit) "hit" else "miss")
            .put("restore_ms", ms(restoring)).put("bytes", prefix?.capacity()).put("engine", LlamaEngine.stateFormat())
        warmUpSeconds = secondsSince(start)
        Log.i("hven", "system prompt ready in %.2f s: %s".format(warmUpSeconds, prefixRecord))
        return true
    }

    private fun restorePrefix() = restorePrefix(handle, prefix, systemTokens)

    // The numbers of the current (or last) answer. Safe to call from any thread.
    private fun statsLine(): String {
        val ram = "RAM ${memoryMb("VmRSS")} MB · swap ${memoryMb("VmSwap")} MB"
        if (!ready) return ram
        val (promptTokens, promptMs, generatedTokens, generateMs) = LlamaEngine.stats(handle)
        return "load %.1f s · warm-up %.1f s · first word %.1f s\nprompt %.0f tok, %.0f tok/s · answer %.0f tok, %.1f tok/s · %s".format(
            loadSeconds,
            warmUpSeconds,
            current?.firstWordSeconds ?: 0.0,
            promptTokens, perSecond(promptTokens, promptMs),
            generatedTokens, perSecond(generatedTokens, generateMs),
            ram,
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
        val (readTokens, readMs, writtenTokens, writeMs) = if (writing) LlamaEngine.stats(handle) else DoubleArray(4)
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
            contextUsed = run?.run { contextUsed + (readTokens + writtenTokens).toInt() } ?: systemTokens,
            systemTokens = systemTokens,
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
        if (ready) LlamaEngine.stop(handle)
    }

    // The user's New chat also discards shared text that was never sent.
    fun newChat() {
        if (!ready || generating) return
        attachment = null
        resetChat()
    }

    // A new chat without memories.
    fun temporaryChat() {
        if (!ready || generating) return
        attachment = null
        resetChat(temporaryChat = true)
    }

    private fun resetChat(keepTestData: Boolean = false, temporaryChat: Boolean = false) {
        if (!ready || generating) return
        messages.clear()
        asksFirst = false
        forgotOlder = false
        temporary = temporaryChat
        status = ""
        viewModelScope.launch(modelThread) {
            if (!restorePrefix() && !warmUp()) status = "Couldn't read the system prompt."
            agent.forget()
            tools.forget(keepTestData)
        }
    }

    // The screen is gone for good: stop generating, then free the model on its thread.
    override fun onCleared() {
        stop()
        files.close()
        CoroutineScope(modelThread).launch {
            if (handle != 0L) LlamaEngine.free(handle)
            modelThread.close()
        }
    }
}

private const val SETTLE_MS = 500L // Android hides Hven well within this when another app opens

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

// onDashboard: during a benchmark the chat can only be read, and this goes back to the dashboard.
@Composable
fun ChatScreen(chat: ChatViewModel, onDashboard: (() -> Unit)? = null) {
    var input by remember { mutableStateOf("") }
    var showFolders by remember { mutableStateOf(false) }
    var showMemory by remember { mutableStateOf(false) }
    var showMenu by remember { mutableStateOf(false) }
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) chat.addFolder(tree)
    }

    chat.prompt?.let { ToolDialog(it) }
    if (showFolders && !Overnight.enabled) {
        FoldersDialog(
            chat.folders,
            onAdd = { if (!Overnight.enabled) pickFolder.launch(null) },
            onRemove = chat::removeFolder,
            onClose = { showFolders = false },
        )
    }

    if (showMemory && !Overnight.enabled) {
        MemoryDialog(chat.memories, chat.memoryError, chat::editMemory, chat::forgetMemories) { showMemory = false }
    }

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        Column(
            Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding)
                .imePadding(), // move up when the keyboard opens
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(chat.status, Modifier.weight(1f), color = MaterialTheme.colorScheme.error)
                if (onDashboard != null) TextButton(onClick = onDashboard) { Text("Dashboard") } else Box {
                    TextButton(onClick = { showMenu = true }, enabled = !Overnight.enabled) { Text("Menu") }
                    DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                        val free = !chat.generating
                        DropdownMenuItem(text = { Text("Folders") }, onClick = { showMenu = false; showFolders = true })
                        DropdownMenuItem(text = { Text("Memory") }, enabled = free,
                            onClick = { showMenu = false; chat.readMemories(); showMemory = true })
                        DropdownMenuItem(text = { Text("Temporary chat") }, enabled = chat.ready && free,
                            onClick = { showMenu = false; chat.temporaryChat() })
                    }
                }
                if (onDashboard == null) TextButton(onClick = chat::newChat, enabled = chat.ready && !chat.generating) {
                    Text("New chat")
                }
            }
            if (chat.stats.isNotEmpty()) {
                Text(
                    chat.stats,
                    Modifier.padding(horizontal = 8.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // reverseLayout keeps the list pinned to the bottom, so the newest text stays visible.
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                reverseLayout = true,
                contentPadding = PaddingValues(8.dp),
            ) {
                items(chat.messages.asReversed()) { message -> MessageBubble(message) }
            }

            if (chat.temporary) ChatNotice("Temporary chat: Hven doesn't use or save memories here. New chat turns this off.")
            if (chat.asksFirst) ChatNotice("This chat contains shared text: Hven asks before every action. New chat turns this off.")
            if (chat.forgotOlder) ChatNotice("Hven no longer remembers the oldest messages of this chat.")
            chat.attachment?.let { AttachmentCard(it, chat::removeAttachment) }
            if (onDashboard == null) Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text(if (chat.attachment == null) "Message" else "What should Hven do with it?") },
                )
                if (chat.generating) {
                    Button(onClick = chat::stop, modifier = Modifier.padding(start = 8.dp)) { Text("Stop") }
                } else {
                    Button(
                        onClick = { chat.send(input); input = "" },
                        enabled = chat.ready && input.isNotBlank(),
                        modifier = Modifier.padding(start = 8.dp),
                    ) { Text("Send") }
                }
            }
        }
    }
}

// What is different about this chat.
@Composable
private fun ChatNotice(text: String) = Text(
    text,
    Modifier.fillMaxWidth().padding(horizontal = 8.dp),
    style = MaterialTheme.typography.bodySmall,
    color = MaterialTheme.colorScheme.primary,
)

// The folders Hven may search, each with Remove; "Add folder" opens Android's folder picker.
@Composable
private fun FoldersDialog(folders: List<Uri>, onAdd: () -> Unit, onRemove: (Uri) -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Folders Hven can search") },
        text = {
            Column {
                if (folders.isEmpty()) Text("None yet.")
                for (folder in folders) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(folderName(folder), Modifier.weight(1f))
                        TextButton(onClick = { onRemove(folder) }) { Text("Remove") }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onAdd) { Text("Add folder") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
}

// The start of the shared text on one line, to recognize it.
private fun SharedText.start() = text.replace(Regex("\\s+"), " ").let { if (it.length > 120) it.take(120) + "…" else it }

// Shared text that will go with the next message.
@Composable
private fun AttachmentCard(shared: SharedText, onRemove: () -> Unit) {
    Surface(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer,
    ) {
        Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                Text(
                    if (shared.cut) "Shared text, only the first $READ_LIMIT characters" else "Shared text",
                    style = MaterialTheme.typography.labelMedium,
                )
                Text(shared.start())
            }
            TextButton(onClick = onRemove) { Text("Remove") }
        }
    }
}

@Composable
private fun MessageBubble(message: Message) {
    Box(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        contentAlignment = if (message.fromUser) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = if (message.fromUser) MaterialTheme.colorScheme.primaryContainer
                    else MaterialTheme.colorScheme.surfaceVariant,
        ) {
            Text(message.text.ifEmpty { "…" }, Modifier.padding(12.dp))
        }
    }
}
