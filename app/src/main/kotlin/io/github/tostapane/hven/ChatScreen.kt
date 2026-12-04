package io.github.tostapane.hven

import android.app.Application
import android.content.pm.ApplicationInfo
import android.net.Uri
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
    private val files = Files(app)
    // Debug builds only: every finished message goes to test-answers.jsonl, the setup to test-setup.json,
    // for scripts/phone_test.py and scripts/bench.py.
    private val testDir = if (app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        app.getExternalFilesDir(null) else null
    private val testLog = testDir?.let { File(it, "test-answers.jsonl") }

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

    init {
        viewModelScope.launch(modelThread) {
            val file = File(app.getExternalFilesDir(null), ModelConfig.FILE_NAME)
            val start = System.nanoTime()
            handle = LlamaEngine.load(
                file.path,
                ModelConfig.CONTEXT_SIZE,
                ModelConfig.PROMPT_THREADS,
                ModelConfig.GENERATION_THREADS,
                ModelConfig.TEMPERATURE,
                ModelConfig.TOP_K,
                ModelConfig.PRESENCE_PENALTY,
                app.assets.open("grammar.gbnf").bufferedReader().use { it.readText() },
                ModelConfig.TOOL_CALL_TOKEN,
                ModelConfig.seed,
            )
            loadSeconds = secondsSince(start)
            files.refresh()
            if (handle == 0L) {
                status = "Can't load the model from ${file.path}"
                return@launch
            }
            status = "Getting ready…"
            ready = warmUp()
            status = if (ready) "" else "Couldn't read the system prompt."
            testDir?.let { File(it, "test-setup.json").writeText(setup(file).toString()) }
        }
        viewModelScope.launch {
            while (true) {
                stats = statsLine()
                delay(1000)
            }
        }
    }

    // Runs one user message: the model may call up to MAX_TOOL_CALLS tools, each result going straight
    // back to it, until it answers in plain text. The bubble shows the calls, their results and the answer.
    fun send(text: String) {
        if (!ready || generating || text.isBlank()) return
        messages += Message(fromUser = true, text = text)
        messages += Message(fromUser = false, text = "")
        generating = true
        stopped = false
        viewModelScope.launch(modelThread) {
            val shown = StringBuilder()
            fun show(piece: String) {
                shown.append(piece)
                messages[messages.lastIndex] = Message(fromUser = false, text = shown.toString())
            }
            var turn = ModelConfig.turn(text, isFirstTurn)
            isFirstTurn = false
            val start = System.nanoTime()
            firstWordSeconds = 0.0
            var calls = 0
            var result: Int
            val outputs = JSONArray()
            val results = JSONArray()
            val counts = DoubleArray(4) // prompt tokens, prompt ms, answer tokens, answer ms, over every step
            val steps = JSONArray() // per step: model seconds and [tokens, ms] every 50 tokens; tool seconds
            while (true) {
                val answer = StringBuilder()
                val stepStart = System.nanoTime()
                val curve = JSONArray()
                result = LlamaEngine.generate(
                    handle,
                    turn.before.toByteArray(),
                    turn.userText.toByteArray(),
                    turn.after.toByteArray(),
                ) { bytes ->
                    // What the user waits for: from tapping Send to the first piece of the answer.
                    if (firstWordSeconds == 0.0) firstWordSeconds = secondsSince(start)
                    val piece = bytes.decodeToString()
                    answer.append(piece)
                    show(piece)
                    if (testLog != null) {
                        val (_, _, tokens, ms) = LlamaEngine.stats(handle)
                        if (tokens >= 50.0 * (curve.length() + 1)) curve.put(JSONArray().put(tokens.toInt()).put(ms.toInt()))
                    }
                }
                steps.put(JSONObject().put("model_s", secondsSince(stepStart)).put("curve", curve))
                LlamaEngine.stats(handle).forEachIndexed { i, value -> counts[i] += value }
                outputs.put(answer.toString())
                val call = ModelConfig.parseToolCall(answer.toString())
                if (call == null || result != LlamaEngine.DONE || stopped) break
                if (calls == MAX_TOOL_CALLS) {
                    show("\n\nNot run: more than $MAX_TOOL_CALLS tool calls for one message.")
                    break
                }
                calls++
                val toolStart = System.nanoTime()
                val line = runTool(call)
                steps.put(JSONObject().put("tool", call.name).put("tool_s", secondsSince(toolStart)))
                results.put(line)
                show("\n\n$line\n\n")
                if (stopped) break
                turn = ModelConfig.toolResponse(line, isLast = calls == MAX_TOOL_CALLS)
            }
            status = when (result) {
                LlamaEngine.CONTEXT_FULL -> "The chat is full: start a new one."
                LlamaEngine.ERROR -> "Something went wrong while generating."
                else -> ""
            }
            Log.i("hven", statsLine())
            testLog?.appendText(
                JSONObject()
                    .put("message", text)
                    .put("outputs", outputs)
                    .put("results", results)
                    .put("seconds", secondsSince(start))
                    .put("first_word", firstWordSeconds)
                    .put("result", when {
                        stopped -> "stopped"
                        result == LlamaEngine.DONE -> "done"
                        result == LlamaEngine.CONTEXT_FULL -> "context_full"
                        else -> "error"
                    })
                    .put("steps", steps)
                    .put("prompt_tokens", counts[0])
                    .put("prompt_ms", counts[1])
                    .put("answer_tokens", counts[2])
                    .put("answer_ms", counts[3])
                    .put("rss_mb", memoryMb("VmRSS"))
                    .put("swap_mb", memoryMb("VmSwap"))
                    .toString() + "\n"
            )
            generating = false
        }
    }

    // Test messages from adb (see MainActivity): wait for the model to be free, then send.
    fun sendWhenFree(text: String, newChat: Boolean) {
        viewModelScope.launch {
            while (!ready || generating) delay(200)
            if (newChat) newChat()
            send(text)
        }
    }

    // Runs a call on the model thread and returns its result. Intents start from the main thread.
    private suspend fun runTool(call: ModelConfig.ToolCall): String = when (call.name) {
        "find_files" -> files.find(call.args["query"])
        "read_file" -> files.read(call.args["id"])
        else -> withContext(Dispatchers.Main) { Tools.run(getApplication(), call) }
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
    private fun setup(model: File) = JSONObject()
        .put("time_ms", System.currentTimeMillis())
        .put("model", model.name)
        .put("model_mb", model.length() / 1_048_576)
        .put("context", ModelConfig.CONTEXT_SIZE)
        .put("prompt_threads", ModelConfig.PROMPT_THREADS)
        .put("generation_threads", ModelConfig.GENERATION_THREADS)
        .put("temperature", ModelConfig.TEMPERATURE.toDouble())
        .put("top_k", ModelConfig.TOP_K)
        .put("presence_penalty", ModelConfig.PRESENCE_PENALTY.toDouble())
        .put("seed", ModelConfig.seed)
        .put("clock", ModelConfig.clock?.toString() ?: "real")
        .put("tools", JSONArray(ModelConfig.TOOLS.map { JSONObject(it).getJSONObject("function").getString("name") }))
        .put("system_tokens", systemTokens)
        .put("folders", JSONArray(files.folders().map(::folderName)))
        .put("load_s", loadSeconds)
        .put("warm_up_s", warmUpSeconds)
        .put("copy_kb", (warm?.size ?: 0) / 1024)
        .put("ready", ready)

    // Puts the system turn (prompt + tools) in the model's memory, on the model thread: restores the saved
    // copy, or reads the text and saves a copy. A copy made from other text (the prompt changed) is made again.
    private fun warmUp(): Boolean {
        val start = System.nanoTime()
        val copy = warm
        val restored = copy != null && warmText == ModelConfig.SYSTEM_TURN && LlamaEngine.restoreState(handle, copy)
        if (!restored) {
            LlamaEngine.reset(handle)
            systemTokens = LlamaEngine.prefill(handle, ModelConfig.SYSTEM_TURN.toByteArray())
            if (systemTokens < 0) return false
            warm = LlamaEngine.saveState(handle)
            warmText = ModelConfig.SYSTEM_TURN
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
        if (ready) LlamaEngine.stop(handle)
    }

    fun newChat() {
        if (!ready || generating) return
        messages.clear()
        status = ""
        viewModelScope.launch(modelThread) {
            if (!warmUp()) status = "Couldn't read the system prompt."
            isFirstTurn = true
            files.forget()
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
    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree != null) chat.addFolder(tree)
    }

    if (showFolders) {
        FoldersDialog(
            chat.folders,
            onAdd = { pickFolder.launch(null) },
            onRemove = chat::removeFolder,
            onClose = { showFolders = false },
        )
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
                TextButton(onClick = { showFolders = true }) { Text("Folders") }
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

            Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("Message") },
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
