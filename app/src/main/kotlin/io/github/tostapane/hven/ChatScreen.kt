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
import java.time.LocalDateTime
import java.time.ZoneId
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
    private var warm: ByteArray? = null
    private var warmText = ""
    private var systemTokens = 0
    @Volatile private var firstWordSeconds = 0.0
    @Volatile private var stopped = false
    private var isFirstTurn = true
    private var testChat = false
    private val files = Files(app)
    private val tools = Tools(app, files)
    private val catalog = app.assets.open("tools.json").bufferedReader().use { Tool.load(it.readText()) }
    private val systemTurn by lazy { model.systemTurn(catalog) }
    private var receipt = ""
    var prompt by mutableStateOf<ToolPrompt?>(null)
        private set
    // Picked before this is created (MainActivity); a model switch means a new app start.
    private val model = ModelConfig.current
    private val repackNonExperts = ModelConfig.repackNonExperts && model.fileName == Lfm25.Q4_FILE_NAME
    private val modelFile = File(app.getExternalFilesDir(null), model.fileName)
    // Debug builds only: every finished test message goes to test-answers.jsonl, the setup to test-setup.json,
    // for scripts/phone.py and scripts/speed_test.py.
    private val testDir = if (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        app.getExternalFilesDir(null) else null
    private val testLog = testDir?.let { File(it, "test-answers.jsonl") }
    private var benchmarkPassage: String? = null

    // Compose redraws whatever reads these when they change.
    val messages = mutableStateListOf<Message>()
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
            val beforeLoad = if (overnight) Overnight.snapshot(modelFile) else null
            val start = System.nanoTime()
            handle = LlamaEngine.load(
                modelFile.path,
                ModelConfig.CONTEXT_SIZE,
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
                status = "Can't load the model from ${modelFile.path}"
                if (overnight) writeSetup(setup().put("overnight", true).put("error", status)
                    .put("before_load", beforeLoad).nullable("load_read_bytes", counterDelta(beforeLoad?.storageBytes(), afterLoadReads)))
                return@launch
            }
            status = "Getting ready…"
            ready = warmUp()
            status = if (ready) "" else "Couldn't read the system prompt."
            val afterWarmup = if (overnight) Overnight.snapshot(modelFile, handle, scan = true) else null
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
                delay(1000)
            }
        }
    }

    // Runs one user message: the model may call up to MAX_TOOL_CALLS tools, each result going straight
    // back to it, until it answers in plain text. The bubble shows the calls, their results and the answer.
    fun send(text: String) = send(text, request = null, restorePrefix = false)

    // Runs a regular message or one instrumented debug request on the same loaded engine.
    // The user's messages and test messages never share a chat: test replies are logged and could repeat personal data.
    // testText is made-up shared text for a test. A real attachment never goes into a test message.
    private fun send(
        text: String, request: BenchRequest?, restorePrefix: Boolean, debugMessage: Boolean = false, testText: SharedText? = null,
        keepTestData: Boolean = false,
    ) {
        if (!ready || generating || text.isBlank()) return
        val test = request != null || debugMessage
        if (test != testChat && messages.isNotEmpty()) resetChat()
        testChat = test
        val shared = if (test) testText else attachment.also { attachment = null }
        if (shared != null) asksFirst = true
        messages += Message(fromUser = true, text = if (shared == null) text else "$text\n\nShared text: ${shared.start()}")
        messages += Message(fromUser = false, text = "")
        generating = true
        stopped = false
        val temporaryChat = temporary
        val now = ModelConfig.now()
        viewModelScope.launch(modelThread) {
            val overnight = Overnight.enabled || request != null
            val fixed = request?.takeIf { it.fixed }
            val shown = StringBuilder()
            fun show(piece: String) {
                shown.append(piece)
                messages[messages.lastIndex] = Message(fromUser = false, text = shown.toString())
            }
            val restoreStart = System.nanoTime()
            val restored = !restorePrefix || restoreBenchmarkPrefix(keepTestData)
            tools.beginTurn(text, sharedText = shared != null, temporary = temporaryChat, now)
            val restoreMs = if (restorePrefix) secondsSince(restoreStart) * 1000 else null
            val preparationError = when {
                !restored -> "restore_failed"
                fixed != null && (fixed.promptTokens <= 0 || fixed.outputTokens <= 0 || fixed.overflow) -> "invalid_probe"
                fixed != null && benchmarkPassage == null -> "missing_passage"
                else -> null
            }
            val readAtStart = if ((!overnight || Overnight.counters) && fixed == null) Overnight.storageBytes() else null
            val start = System.nanoTime()
            firstWordSeconds = 0.0
            var calls = 0
            val denied = mutableSetOf<String>()
            var result = LlamaEngine.ERROR
            var finalAnswer: String? = null
            val outputs = JSONArray()
            val results = JSONArray()
            val toolCalls = JSONArray()
            var processedPrompt = 0L
            var outputTokens = 0L
            var endTokens = 0L
            val counts = DoubleArray(4) // prompt tokens, prompt ms, answer tokens, answer ms, over every step
            val steps = JSONArray() // per step: model seconds and [tokens, ms] every 50 tokens; tool seconds
            var turn = if (preparationError == null) benchmarkTurn(shared?.attachedTo(text) ?: text, request, now.toLocalDateTime()) else null
            while (turn != null) {
                val answer = StringBuilder()
                val stepStart = System.nanoTime()
                val curve = JSONArray()
                isFirstTurn = false
                result = LlamaEngine.generate(
                    handle,
                    turn.before.toByteArray(),
                    turn.userText.toByteArray(),
                    turn.after.toByteArray(),
                    fixed?.promptTokens ?: 0,
                    fixed?.outputTokens ?: 0,
                    ModelConfig.maxReplyTokens,
                    fixed != null && Overnight.counters,
                ) { bytes ->
                    // What the user waits for: from tapping Send to the first piece of the answer.
                    if (firstWordSeconds == 0.0) firstWordSeconds = secondsSince(start)
                    val piece = bytes.decodeToString()
                    answer.append(piece)
                    show(piece)
                    if (testLog != null && !overnight) {
                        val (_, _, tokens, ms) = LlamaEngine.stats(handle)
                        if (tokens >= 50.0 * (curve.length() + 1)) curve.put(JSONArray().put(tokens.toInt()).put(ms.toInt()))
                    }
                }
                val step = JSONObject().put("model_s", secondsSince(stepStart)).put("curve", curve)
                if (overnight) {
                    val trace = LlamaEngine.tokenTrace(handle)
                    processedPrompt += trace[0]
                    outputTokens += trace[1]
                    endTokens += trace[2]
                    step.put("processed_prompt_tokens", trace[0]).put("output_tokens", trace[1]).put("end_tokens", trace[2])
                }
                steps.put(step)
                LlamaEngine.stats(handle).forEachIndexed { i, value -> counts[i] += value }
                val reply = answer.toString()
                outputs.put(reply)
                if (fixed != null) break
                val call = model.format.parse(reply, catalog)
                if (call == null) {
                    if (result == LlamaEngine.DONE && !stopped) finalAnswer = reply.substringAfterLast("</think>").trim()
                    break
                }
                val tool = if (overnight) JSONObject().put("name", call.name).put("args", JSONObject(call.args.toString()))
                    .put("dispatch", "skipped").also { toolCalls.put(it) } else null
                // Only a finished reply can call a tool: a cut one may lack part of what the user asked.
                if (result != LlamaEngine.DONE || stopped) break
                if (calls == MAX_TOOL_CALLS) {
                    show("\n\nNot run: more than $MAX_TOOL_CALLS tool calls for one message.")
                    break
                }
                calls++
                val toolStart = System.nanoTime()
                val line = runTool(call, tool, denied, debugMessage).line
                steps.put(JSONObject().put("tool", call.name).put("tool_s", secondsSince(toolStart)))
                results.put(line)
                tool?.put("result", line)
                show("\n\n$line\n\n")
                if (stopped || receipt.isNotEmpty()) break
                turn = model.toolResponse(call.name, line, isLast = calls == MAX_TOOL_CALLS)
            }
            val seconds = secondsSince(start)
            val readAtEnd = if (readAtStart != null) Overnight.storageBytes() else null
            val resultName = preparationError ?: when {
                stopped -> "stopped"
                result == LlamaEngine.DONE -> "done"
                result == LlamaEngine.CONTEXT_FULL -> "context_full"
                result == LlamaEngine.TOKEN_LIMIT -> "token_limit"
                else -> "error"
            }
            status = when (resultName) {
                "context_full" -> "The chat is full: start a new one."
                "token_limit" -> "The reply was too long, so Hven stopped it."
                "done", "stopped" -> ""
                else -> "Something went wrong while generating."
            }
            if (!overnight) Log.i("hven", statsLine())
            // Chats the user types are never saved: they can contain personal data.
            testLog?.takeIf { test }?.let { log ->
                val record = JSONObject()
                    .put("message", text)
                    .put("outputs", outputs)
                    .put("results", results)
                    .put("seconds", seconds)
                    .put("first_word", firstWordSeconds)
                    .put("result", resultName)
                    .put("steps", steps)
                    .put("prompt_tokens", counts[0])
                    .put("prompt_ms", counts[1])
                    .put("answer_tokens", if (overnight) outputTokens else counts[2])
                    .put("answer_ms", counts[3])
                val readBytes = counterDelta(readAtStart, readAtEnd)
                if (overnight) {
                    val probe = fixed?.metrics(handle, preparationError == null)
                    val nativeReadBytes = probe?.let { probeReads(it) }
                    val snapshot = Overnight.snapshot(modelFile, handle, scan = fixed?.outputTokens == 256)
                    record.put("kind", "answer").nullable("bench_id", request?.id)
                        .nullable("final_answer", finalAnswer).put("tool_calls", toolCalls)
                        .put("prefix_tokens", systemTokens).nullable("restore_ms", restoreMs)
                        .put("processed_prompt_tokens", processedPrompt).put("end_tokens", endTokens)
                        .put("snapshot", snapshot)
                        .nullable("storage_read_bytes", if (fixed == null) readBytes else nativeReadBytes)
                        .nullable("storage_read_mb", (if (fixed == null) readBytes else nativeReadBytes)?.div(1_048_576.0))
                        .nullable("rss_mb", snapshot.optLong("rss_bytes", -1).takeIf { it >= 0 }?.div(1_048_576.0))
                        .nullable("swap_mb", snapshot.optLong("swap_bytes", -1).takeIf { it >= 0 }?.div(1_048_576.0))
                    if (probe != null) record.put("probe", probe)
                } else {
                    record.put("rss_mb", memoryMb("VmRSS")).put("swap_mb", memoryMb("VmSwap"))
                        .nullable("storage_read_mb", readBytes?.div(1_048_576.0))
                }
                log.appendText(record.toString() + "\n")
            }
            generating = false
        }
    }

    // Test messages from adb (see MainActivity): wait for the model to be free, then send. Both flags need newChat:
    // keepTestData goes on with what the test saved, temporaryChat starts a temporary chat.
    internal fun sendWhenFree(
        text: String, newChat: Boolean, request: BenchRequest?, testText: SharedText?, keepTestData: Boolean, temporaryChat: Boolean,
    ) {
        viewModelScope.launch {
            while (!ready || generating) delay(200)
            if (request == null) {
                if (newChat) resetChat(keepTestData, temporaryChat)
                send(text, null, restorePrefix = false, debugMessage = true, testText = testText)
            } else {
                val reset = newChat || request.fixed
                if (reset) {
                    messages.clear()
                    asksFirst = false
                    temporary = temporaryChat
                }
                send(text, request, restorePrefix = reset, testText = testText, keepTestData = keepTestData)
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

    // Uses the model's normal formatting for chat probes and bypasses it for raw reading probes.
    private fun benchmarkTurn(text: String, request: BenchRequest?, now: LocalDateTime): ModelConfig.Turn = when {
        request?.raw == true -> ModelConfig.Turn("", checkNotNull(benchmarkPassage), "")
        request?.fixed == true -> model.turn("Continue this passage.\n\n${checkNotNull(benchmarkPassage)}", isFirstTurn, now)
        request?.overflow == true -> model.turn(" apple".repeat(ModelConfig.CONTEXT_SIZE + 1), isFirstTurn, now)
        else -> {
            val turn = model.turn(text, isFirstTurn, now)
            ModelConfig.Turn(receipt + turn.before, turn.userText, turn.after).also { receipt = "" }
        }
    }

    // A benchmark case reports a failed cache restore and leaves rebuilding the prefix to normal chat.
    private fun restoreBenchmarkPrefix(keepTestData: Boolean): Boolean {
        isFirstTurn = true
        receipt = ""
        tools.forget(keepTestData)
        val copy = warm ?: return false
        return LlamaEngine.restoreState(handle, copy)
    }

    // Suspend the model loop until Android or the user answers. Stop also releases the wait.
    private suspend fun ask(request: ToolResult.Pending): Boolean = withContext(Dispatchers.Main) {
        if (stopped) false else show(request)
    }

    private suspend fun show(request: ToolResult.Pending): Boolean {
        val pending = ToolPrompt(request)
        prompt = pending
        return try {
            pending.answer.await()
        } finally {
            prompt = null
        }
    }

    // Retry a permission once. A confirmation ends this turn and only its outcome enters the next one.
    private suspend fun runTool(
        call: ToolCall, trace: JSONObject?, denied: MutableSet<String>, debugMessage: Boolean,
    ): ToolResult.Finished {
        var approved = false
        fun dispatch() = tools.run(call, trace, debugMessage, approved)
        var result = dispatch()
        if (result is ToolResult.NeedsPermission) {
            val missing = result.permissions
            if (missing.none { it in denied } && ask(result) && !stopped) result = dispatch()
            if (result is ToolResult.NeedsPermission) {
                denied.addAll(missing)
                return ToolResult.Error("Permission denied.")
            }
        }
        // A refusal ends the turn, so the model can't ask again at once.
        if (result is ToolResult.NeedsApproval) {
            if (!ask(result) || stopped) {
                receipt = model.format.receipt(call.name, "Cancelled.")
                return ToolResult.Error("Cancelled.")
            }
            approved = true // also for the retry after choosing a calendar
            result = result.execute()
        }
        if (result is ToolResult.ChooseCalendar) {
            if (!ask(result) || stopped) return ToolResult.Error("Calendar selection cancelled.")
            result = dispatch()
        }
        if (result is ToolResult.NeedsConfirmation) {
            val approved = ask(result) && !stopped && !Overnight.enabled
            val outcome = if (approved) result.execute() else ToolResult.Error("Cancelled.")
            val status = when {
                !approved -> "Cancelled."
                outcome is ToolResult.Success -> "Done."
                else -> "Failed."
            }
            receipt = model.format.receipt(call.name, status)
            return outcome
        }
        return result as? ToolResult.Finished ?: ToolResult.Error("Access changed. Please retry.")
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
        .put("context", ModelConfig.CONTEXT_SIZE)
        .put("prompt_threads", ModelConfig.promptThreads)
        .put("generation_threads", ModelConfig.generationThreads)
        .put("prefetch_threads", ModelConfig.prefetchThreads)
        .put("warm_mb", ModelConfig.warmMb)
        .put("prompt_chunk", ModelConfig.promptChunk)
        .put("random_access", ModelConfig.randomAccess)
        .put("max_reply_tokens", ModelConfig.maxReplyTokens)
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
        .put("copy_kb", (warm?.size ?: 0) / 1024)
        .put("ready", ready)

    // Records the settings reported by the loaded engine and the exact fixture the run can see.
    private fun addOvernightSetup(record: JSONObject, before: JSONObject?, afterLoadReads: Long?, after: JSONObject?) {
        val loaded = LlamaEngine.configuration(handle)
        val packing = LlamaEngine.repackStats(handle)
        record.put("overnight", true)
            .put("bench_counters", Overnight.counters)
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
                .put("random_access_ranges", loaded[7]))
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

    // Puts the system turn (prompt + tools) in the model's memory, on the model thread: restores the saved
    // copy, or reads the text and saves a copy. A copy made from other text (the prompt changed) is made again.
    private fun warmUp(): Boolean {
        val start = System.nanoTime()
        val copy = warm
        val restored = copy != null && warmText == systemTurn && LlamaEngine.restoreState(handle, copy)
        if (!restored) {
            LlamaEngine.reset(handle)
            systemTokens = LlamaEngine.prefill(handle, systemTurn.toByteArray())
            if (systemTokens < 0) return false
            warm = LlamaEngine.saveState(handle)
            warmText = systemTurn
        }
        warmUpSeconds = secondsSince(start)
        Log.i("hven", "warm-up %.2f s, %s, copy %d KB".format(
            warmUpSeconds, if (restored) "restored" else "read", (warm?.size ?: 0) / 1024))
        return true
    }

    // The numbers of the current (or last) answer. Safe to call from any thread.
    private fun statsLine(): String {
        val ram = "RAM ${memoryMb("VmRSS")} MB · swap ${memoryMb("VmSwap")} MB"
        if (!ready) return ram
        val (promptTokens, promptMs, generatedTokens, generateMs) = LlamaEngine.stats(handle)
        return "load %.1f s · warm-up %.1f s · first word %.1f s\nprompt %.0f tok, %.0f tok/s · answer %.0f tok, %.1f tok/s · %s".format(
            loadSeconds,
            warmUpSeconds,
            firstWordSeconds,
            promptTokens, perSecond(promptTokens, promptMs),
            generatedTokens, perSecond(generatedTokens, generateMs),
            ram,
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
        temporary = temporaryChat
        status = ""
        viewModelScope.launch(modelThread) {
            if (!warmUp()) status = "Couldn't read the system prompt."
            isFirstTurn = true
            receipt = ""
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

private const val MAX_TOOL_CALLS = 3

private fun secondsSince(startNanos: Long) = (System.nanoTime() - startNanos) / 1e9

private fun perSecond(count: Double, ms: Double) = if (ms > 0) count / ms * 1000 else 0.0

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

@Composable
fun ChatScreen(chat: ChatViewModel) {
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
                Box {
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
                TextButton(onClick = chat::newChat, enabled = chat.ready && !chat.generating) {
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
            chat.attachment?.let { AttachmentCard(it, chat::removeAttachment) }
            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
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
