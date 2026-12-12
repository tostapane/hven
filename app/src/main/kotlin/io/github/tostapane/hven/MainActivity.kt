// The app's only screen. Debug builds also take test messages from adb (scripts/phone.py).
package io.github.tostapane.hven

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.material3.MaterialTheme
import java.time.LocalDateTime

class MainActivity : ComponentActivity() {
    // Created once and kept across screen rotations (see ChatViewModel).
    private val chat: ChatViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Debug builds only: scripts/speed_test.py starts the app with a model, a fixed seed and clock, and maybe threads
        // and prefetching (--es model lfm --ei seed 42 --es clock 2026-12-02T10:00 --ei generation_threads 4).
        if (isDebuggable()) {
            Overnight.configure(this, intent)
            val testModel = ModelConfig.MODELS[intent.getStringExtra("model")]
            ModelConfig.current = testModel ?: ModelConfig.current
            ModelConfig.seed = intent.getIntExtra("seed", -1)
            ModelConfig.clock = intent.getStringExtra("clock")?.let(LocalDateTime::parse)
            ModelConfig.promptThreads = intent.getIntExtra("prompt_threads", ModelConfig.promptThreads)
            ModelConfig.generationThreads = intent.getIntExtra("generation_threads", ModelConfig.generationThreads)
            ModelConfig.prefetchThreads = intent.getIntExtra("prefetch_threads", ModelConfig.prefetchThreads)
            ModelConfig.warmMb = intent.getIntExtra("warm_mb", ModelConfig.warmMb)
            ModelConfig.promptChunk = intent.getIntExtra("prompt_chunk", ModelConfig.promptChunk)
            ModelConfig.maxReplyTokens = intent.getIntExtra("max_reply_tokens", ModelConfig.maxReplyTokens)
            ModelConfig.randomAccess = intent.getBooleanExtra("random_access", ModelConfig.randomAccess)
            ModelConfig.pin = intent.getBooleanExtra("pin", ModelConfig.pin)
            ModelConfig.repackNonExperts = intent.getBooleanExtra("repack_non_experts", false)
        }
        // Draw behind the status and navigation bars; Scaffold's padding keeps content clear of them.
        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                ChatScreen(chat)
            }
        }
        // After a rotation the old Intent comes back: don't send its message twice.
        if (savedInstanceState == null) sendTestMessage(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (isDebuggable()) Overnight.configure(this, intent)
        sendTestMessage(intent)
    }

    // Debug builds only, for scripts/phone.py:
    // adb shell am start -n io.github.tostapane.hven/.MainActivity --es send "find my tax return" --ez new_chat true
    private fun sendTestMessage(intent: Intent) {
        if (!isDebuggable()) return
        intent.getStringExtra("bench_snapshot")?.let {
            chat.snapshotWhenFree(it)
            return
        }
        val text = intent.getStringExtra("send") ?: return
        val request = if (Overnight.enabled) BenchRequest(
            intent.getStringExtra("bench_id"),
            intent.getIntExtra("bench_prompt", 0),
            intent.getIntExtra("bench_output", 0),
            intent.getBooleanExtra("bench_raw", false),
            intent.getBooleanExtra("bench_overflow", false),
        ) else null
        chat.sendWhenFree(text, intent.getBooleanExtra("new_chat", false), request)
    }

    private fun isDebuggable() = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
}
