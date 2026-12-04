// The app's only screen. Debug builds also take test messages from adb (scripts/phone_test.py).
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
        // Debug builds only: scripts/bench.py starts the app with a fixed seed and clock
        // (--ei seed 42 --es clock 2026-12-02T10:00).
        if (isDebuggable()) {
            ModelConfig.seed = intent.getIntExtra("seed", -1)
            ModelConfig.clock = intent.getStringExtra("clock")?.let(LocalDateTime::parse)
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
        sendTestMessage(intent)
    }

    // Debug builds only, for scripts/phone_test.py:
    // adb shell am start -n io.github.tostapane.hven/.MainActivity --es send "find my tax return" --ez new_chat true
    private fun sendTestMessage(intent: Intent) {
        val text = intent.getStringExtra("send") ?: return
        if (!isDebuggable()) return
        chat.sendWhenFree(text, intent.getBooleanExtra("new_chat", false))
    }

    private fun isDebuggable() = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
}
