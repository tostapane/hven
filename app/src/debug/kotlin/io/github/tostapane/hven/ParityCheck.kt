// Runs the scripted chats and the storage rules on this phone, for evaluation/scripts/parity_test.py: first with the simulated storage,
// then with the app's SQLite code on an empty database in memory. It loads no model and opens no user data.
package io.github.tostapane.hven

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.io.File
import kotlinx.coroutines.runBlocking

class ParityCheck : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val simulated = storageRules(SimulatedStorage()) + runBlocking { scriptedChats(simulatedPhone { scriptTime }) }
        val sqlite = Store(context, file = null).use(::storageRules) + Store(context, file = null).use { store ->
            runBlocking { scriptedChats(simulatedPhone { scriptTime }.run {
                Phone(clock, permissions, calendar, contacts, store, store, reminders, files, apps, media, device, notifications)
            }) }
        }
        val folder = context.getExternalFilesDir(null)
        File(folder, "parity-simulated.txt").writeText(simulated.joinToString("\n", postfix = "\n"))
        File(folder, "parity-sqlite.txt").writeText(sqlite.joinToString("\n", postfix = "\n"))
    }
}
