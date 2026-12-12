package io.github.tostapane.hven

// Receives generated text from C++, a few bytes at a time (always whole UTF-8 characters).
fun interface PieceListener {
    fun onPiece(bytes: ByteArray)
}

// The native functions in app/src/main/cpp/hven.cpp. The model lives in native memory;
// `handle` is the address of the C++ Engine, which Kotlin only stores and passes back.
// Call everything except stop() and stats() from one thread only.
object LlamaEngine {
    const val DONE = 0
    const val CONTEXT_FULL = 1
    const val ERROR = 2
    const val TOKEN_LIMIT = 3

    init {
        System.loadLibrary("hven")
    }

    // Returns the handle, or 0 if the model can't be loaded, the grammar doesn't parse, or triggerText or one of
    // bannedTexts isn't one token. The grammar stays off until the model emits triggerText; the bannedTexts are
    // never written. A negative seed means a random one.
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
        seed: Int,
    ): Long

    // Feeds before + userText + after, then blocks until the answer is complete, stop() is called,
    // the context is full, or the model wants more than maxOutput tokens (0 = no limit; fixed probes ignore it).
    // Control markers like <|im_start|> only count in before and after: in userText they're plain text.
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
        listener: PieceListener,
    ): Int

    // Reads text into the model's memory without generating (the system turn). Tokens read, -1 on error.
    external fun prefill(handle: Long, text: ByteArray): Int

    // A copy of the model's memory, restored by restoreState(); null on error.
    external fun saveState(handle: Long): ByteArray?

    // Replaces the model's memory with a saved copy. False on error.
    external fun restoreState(handle: Long, state: ByteArray): Boolean

    // Timings of the current or last generate(), safe to call from any thread while it runs:
    // [prompt tokens, prompt ms, generated tokens, generation ms].
    external fun stats(handle: Long): DoubleArray

    // Actual context, prompt/generation threads, batch, prompt chunk, prefetch threads, warm MiB and advised ranges.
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

    // Fixed-probe wall milliseconds at output tokens 1, 16, 64, 128 and 256. Unreached times are 0.
    external fun checkpoints(handle: Long): DoubleArray

    // Safe to call from any thread: asks generate() to finish after the current token.
    external fun stop(handle: Long)

    // Forgets the conversation; the model stays loaded.
    external fun reset(handle: Long)

    external fun free(handle: Long)
}
