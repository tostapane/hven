// What the phone shows during bench.py: the dashboard (Dashboard.kt) or the live chat, read-only. Normal use never gets here.
// The laptop sends the progress with every case, and the rest are numbers the benchmark already collects.
package io.github.tostapane.hven

import android.graphics.Color.TRANSPARENT
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

// Where the run is, from bench.py. case: the one being answered, from 1. 0 while the model loads.
internal class BenchProgress(
    val suite: String, val case: Int, val cases: Int, val name: String, val profile: Int, val profiles: Int,
    val round: Int, val rounds: Int, private val elapsedSeconds: Int, val batteryC: Float?, private val receivedMs: Long,
) {
    @Volatile var finished = false // the case has its answer

    val done get() = if (finished) case else maxOf(case - 1, 0)
    val suiteText get() = if (suite == "all") "All suites" else "Suite $suite"

    // Since this run's app start, e.g. "1h 24m elapsed".
    fun elapsed(nowMs: Long): String {
        val minutes = (elapsedSeconds + (nowMs - receivedMs) / 1000) / 60
        return (if (minutes < 60) "${minutes}m" else "${minutes / 60}h ${minutes % 60}m") + " elapsed"
    }

    companion object {
        fun parse(json: String, nowMs: Long): BenchProgress {
            val fields = Json.parseToJsonElement(json).jsonObject
            fun text(name: String) = fields.getValue(name).jsonPrimitive
            return BenchProgress(text("suite").content, text("case").int, text("cases").int, text("name").content, text("profile").int,
                text("profiles").int, text("round").int, text("rounds").int, text("elapsed_s").int, text("battery_c").floatOrNull, nowMs)
        }
    }
}

// "LFM2.5-8B-A1B-UD-Q2_K_XL.gguf" to "LFM2.5 8B-A1B" and "UD-Q2_K_XL".
internal fun modelName(fileName: String): Pair<String, String> {
    val (name, quantization) = Regex("""(.+?)[-_]((?:UD-)?I?[Qq]\d.*)\.gguf""").matchEntire(fileName)?.destructured
        ?: return fileName.removeSuffix(".gguf") to "unknown"
    return name.replaceFirst('-', ' ').replaceFirstChar(Char::uppercase) to quantization
}

// 16384 to "16K".
internal fun contextText(tokens: Int) = if (tokens % 1024 == 0) "${tokens / 1024}K" else "$tokens"

// Reads the numbers once a second, only while the dashboard is on screen. With "dashboard": false in the plan the screen
// is plain black, to measure what the dashboard costs.
@Composable
fun BenchmarkScreen(chat: ChatViewModel) {
    val activity = LocalActivity.current as ComponentActivity
    LaunchedEffect(chat.chatOpen) { // the status bar's icons: dark over the chat, light over the dashboard
        if (chat.chatOpen) activity.enableEdgeToEdge()
        else activity.enableEdgeToEdge(SystemBarStyle.dark(TRANSPARENT), SystemBarStyle.dark(TRANSPARENT))
    }
    if (!Overnight.dashboard) return Box(Modifier.fillMaxSize().background(Color.Black))
    if (chat.chatOpen) {
        BackHandler { chat.openChat(false) }
        return ChatScreen(chat, onDashboard = { chat.openChat(false) })
    }
    var state by remember { mutableStateOf(chat.dashboard()) }
    var night by remember { mutableStateOf(Overnight.night(activity)) }
    var settings by remember { mutableStateOf<List<SettingsGroup>?>(null) }
    LaunchedEffect(Unit) {
        activity.repeatOnLifecycle(Lifecycle.State.STARTED) { // stops while the activity isn't visible
            while (true) {
                state = chat.dashboard()
                delay(1000)
            }
        }
    }
    BackHandler(enabled = settings != null) { settings = null }
    DashboardScreen(
        state, night, settings,
        onSettings = { settings = chat.runSettings() },
        onChat = { chat.openChat(true) },
        onNight = { night = !night; Overnight.setNight(activity, night) },
        onClose = { settings = null },
    )
}

// The clock progress times are measured with.
internal fun benchClock() = SystemClock.elapsedRealtime()
