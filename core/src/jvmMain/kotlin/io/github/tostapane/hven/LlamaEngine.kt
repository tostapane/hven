// The functions of inference/hven.cpp, callable from Kotlin. Only LlamaModel.kt and ModelRun.kt use them.
package io.github.tostapane.hven

import java.nio.ByteBuffer

// Receives generated text from C++, a few bytes at a time (always whole UTF-8 characters).
internal fun interface PieceListener {
    fun onPiece(bytes: ByteArray)
}

// The model lives in native memory;
// `handle` is the address of the C++ Engine, which Kotlin only stores and passes back.
// Call everything except stop() and stats() from one thread only.
internal object LlamaEngine {
    const val DONE = 0
    const val CONTEXT_FULL = 1
    const val ERROR = 2
    const val TOKEN_LIMIT = 3

    init {
        System.loadLibrary("hven")
    }

    // Returns the handle, or 0 if the model can't be loaded, the grammar doesn't parse, or triggerText or one of
    // bannedTexts isn't one token. The grammar stays off until the model emits triggerText; the bannedTexts are
    // never written. A negative seed means a random one. reasoningMarkers: what opens and closes the reasoning.
    // The threads stay on the first promptThreads / generationThreads of cores (fastest first, Cpu.cores).
    external fun load(
        path: String,
        contextSize: Int,
        promptThreads: Int,
        generationThreads: Int,
        cores: IntArray,
        temperature: Float,
        topK: Int,
        topP: Float,
        presencePenalty: Float,
        repeatPenalty: Float,
        repack: Boolean,
        repackNonExperts: Boolean,
        prefetchThreads: Int,
        warmMb: Int,
        promptChunk: Int,
        randomAccess: Boolean,
        grammar: String,
        triggerText: String,
        bannedTexts: Array<String>,
        reasoningMarkers: Array<String>,
        seed: Int,
    ): Long

    // Feeds before + userText + after, then blocks until the answer is complete, stop() is called,
    // the context is full, or the model wants more than maxOutput tokens (0 = no limit; fixed probes ignore it).
    // Control markers like <|im_start|> only count in before and after: in userText they're plain text.
    // thinkingMethod and thinkingValue: see Thinking.kt. 0 leaves the reasoning alone; the rest is an ERROR for a model whose
    // reasoning markers aren't single tokens.
    // Returns DONE, CONTEXT_FULL, ERROR or TOKEN_LIMIT.
    external fun generate(
        handle: Long,
        before: ByteArray,
        userText: ByteArray,
        after: ByteArray,
        fixedPrompt: Int = 0,
        fixedOutput: Int = 0,
        maxOutput: Int = 0,
        counters: Boolean = false,
        thinkingMethod: Int = 0,
        thinkingValue: Float = 0f,
        listener: PieceListener,
    ): Int

    // Tokens in the model's memory.
    external fun used(handle: Long): Int

    // Tokens a turn takes, as generate() and prefill() count them. -1 on error.
    external fun count(handle: Long, before: ByteArray, userText: ByteArray, after: ByteArray): Int

    // Reads a turn into the model's memory without generating. Tokens read, -1 on error.
    external fun prefill(handle: Long, before: ByteArray, userText: ByteArray, after: ByteArray): Int

    // Tokens prefill() has read so far. Safe to call from any thread.
    external fun prefilled(handle: Long): Int

    // Asks prefill() and generate() to finish, before free(). Safe to call from any thread.
    external fun close(handle: Long)

    // Copies the model's memory into a direct buffer of stateSize() bytes. False on error.
    external fun stateSize(handle: Long): Long
    external fun saveState(handle: Long, state: ByteBuffer): Boolean

    // Replaces the model's memory with a saved copy. False on error.
    external fun restoreState(handle: Long, state: ByteBuffer): Boolean

    // The llama.cpp commit and how it lays out the model's memory: a saved copy only fits the same.
    external fun stateFormat(): String

    // Bytes of the layers' weights on a GPU, and of all of them. A CPU build has none on a GPU.
    external fun offload(handle: Long): LongArray

    // The GPU this build can use, as [backend, name], e.g. ["CUDA0", "Tesla T4"]; empty on a CPU build.
    external fun gpu(): Array<String>

    // Timings of the current or last generate(), safe to call from any thread while it runs:
    // [prompt tokens, prompt ms, generated tokens, generation ms].
    external fun stats(handle: Long): DoubleArray

    // Actual context, prompt/generation threads, batch, prompt chunk, prefetch threads, warm MiB,
    // advised ranges and the longest context the model was trained for.
    external fun configuration(handle: Long): IntArray

    // Repacked weight bytes, total expert weight bytes, and file-mapped expert bytes.
    external fun repackStats(handle: Long): LongArray

    // The model and GGUF weight type according to llama.cpp.
    external fun modelDescription(handle: Long): String

    // Non-faulting full-file cache estimate, or -1 if the OS cannot provide it.
    external fun residentBytes(handle: Long, path: String): Long

    // Actual prompt, output and end tokens, prefill/decode storage bytes, and prefill/decode CPU ns.
    // Missing phase counters are -1.
    external fun tokenTrace(handle: Long): LongArray

    // The last reply's reasoning: blocks, tokens, then two numbers for every block: its reasoning tokens, and how it ended
    // (Event in thinking.h).
    external fun thinkingTrace(handle: Long): DoubleArray

    // Fixed-probe wall milliseconds at output tokens 1, 16, 64, 128 and 256. Unreached times are 0.
    external fun checkpoints(handle: Long): DoubleArray

    // Safe to call from any thread: asks generate() to finish after the current token.
    external fun stop(handle: Long)

    // Replaces the tool-call grammar for the next answers, with the same trigger (tool routing, Router.kt).
    // False if it doesn't parse: the old grammar stays, and nothing may be generated with it.
    external fun setGrammar(handle: Long, grammar: String): Boolean

    // While on, the token that starts a tool call can't be written.
    external fun block(handle: Long, on: Boolean)

    // Forgets the conversation; the model stays loaded.
    external fun reset(handle: Long)

    external fun free(handle: Long)
}
