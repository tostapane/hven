// The app's only screen. Receives text shared by other apps. Debug builds also take test messages from adb
// (scripts/phone.py).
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
    companion object {
        // Whether the user sees Hven and no other app is in front of it.
        @Volatile var onScreen = false
            private set
    }

    override fun onResume() {
        super.onResume()
        onScreen = true
    }

    override fun onPause() {
        super.onPause()
        onScreen = false
    }

    // Created once and kept across screen rotations (see ChatViewModel).
    private val chat: ChatViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Debug builds only: scripts/speed_test.py starts the app with a model, a fixed seed and clock, and maybe threads
        // and prefetching (--es model lfm --ei seed 42 --es clock 2026-12-02T10:00 --ei generation_threads 4).
        if (isDebuggable() && !isShare(intent)) {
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
            val start = intent
            ModelConfig.overrideLimits = { it.override(start::getIntExtra) }
            ModelConfig.randomAccess = intent.getBooleanExtra("random_access", ModelConfig.randomAccess)
            ModelConfig.prefixCache = intent.getBooleanExtra("prefix_cache", true)
            ModelConfig.pin = intent.getBooleanExtra("pin", ModelConfig.pin)
            ModelConfig.repackNonExperts = intent.getBooleanExtra("repack_non_experts", false)
        }
        // Draw behind the status and navigation bars; Scaffold's padding keeps content clear of them.
        enableEdgeToEdge()
        setContent {
            MaterialTheme {
                if (Overnight.enabled) BenchmarkScreen(chat) else ChatScreen(chat)
            }
        }
        // After a rotation, or from the recent apps, the old Intent comes back: don't use it twice.
        val old = savedInstanceState != null || intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (!old) handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (isDebuggable() && !isShare(intent)) Overnight.configure(this, intent)
        handle(intent)
    }

    private fun isShare(intent: Intent) = intent.action == Intent.ACTION_SEND

    // Another app's share only fills the attachment. It can't send a message or set a debug option.
    private fun handle(intent: Intent) {
        if (!isShare(intent)) return sendTestMessage(intent)
        chat.receive(sharedText(intent.getStringExtra(Intent.EXTRA_SUBJECT), intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()))
    }

    // Debug builds only, for scripts/phone.py:
    // adb shell am start -n io.github.tostapane.hven/.MainActivity --es send "find my tax return" --ez new_chat true
    // --es shared "…" attaches made-up shared text. With new_chat, --ez keep_test_data true keeps what earlier test
    // messages saved, and --ez temporary true starts a temporary chat. --ez refuse true says no to every dialog.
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
        chat.sendWhenFree(text, intent.getBooleanExtra("new_chat", false), request, sharedText(null, intent.getStringExtra("shared")),
            intent.getBooleanExtra("keep_test_data", false), intent.getBooleanExtra("temporary", false),
            intent.getBooleanExtra("refuse", false))
    }

    private fun isDebuggable() = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
}
