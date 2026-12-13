// The Memory sheet: everything Hven remembers, to check, edit and delete without the model.
package io.github.tostapane.hven

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp

// memories is null until they are read. Deleting asks first (ChatViewModel.forgetMemories).
@Composable
internal fun MemoryPage(
    memories: List<Memory>?, error: String, onEdit: (Memory, String, String) -> Unit, onForget: (List<Memory>) -> Unit,
) {
    var editing by remember { mutableStateOf<Memory?>(null) }
    editing?.let { memory ->
        EditPage(memory, onSave = { key, value -> onEdit(memory, key, value); editing = null },
            onForget = { onForget(listOf(memory)); editing = null }, onClose = { editing = null })
        return
    }
    SheetPage("Memory") {
        Explanation("What you asked Hven to remember. It stays on this phone, also after a new chat.", Modifier.padding(bottom = 8.dp))
        if (error.isNotEmpty()) Text(error, Modifier.padding(vertical = 8.dp), MaterialTheme.colorScheme.error)
        if (memories?.isEmpty() == true) Text("Nothing yet.", Modifier.padding(vertical = 12.dp))
        for (memory in memories.orEmpty()) {
            Column(Modifier.fillMaxWidth().clickable(role = Role.Button) { editing = memory }.padding(vertical = 12.dp)) {
                Explanation(memory.key.replaceFirstChar(Char::uppercase))
                Text(memory.value)
                if (memory.kind == "person" && memory.link == null) Explanation("Not linked to a contact")
            }
            Hairline()
        }
        if (!memories.isNullOrEmpty()) {
            QuietButton("Delete all", Modifier.align(Alignment.CenterHorizontally).padding(top = 12.dp), destructive = true) { onForget(memories) }
        }
    }
}

// The kind can't change. A person's name is looked up in the contacts again.
@Composable
private fun EditPage(memory: Memory, onSave: (String, String) -> Unit, onForget: () -> Unit, onClose: () -> Unit) {
    var key by remember { mutableStateOf(memory.key) }
    var value by remember { mutableStateOf(memory.value) }
    SheetPage("Edit memory") {
        OutlinedTextField(key, { key = it.take(MAX_KEY) }, Modifier.fillMaxWidth(), label = { Text("Name") })
        OutlinedTextField(value, { value = it.take(MAX_VALUE) }, Modifier.fillMaxWidth().padding(top = 8.dp),
            label = { Text(if (memory.kind == "person") "Contact" else "Value") })
        Row(Modifier.fillMaxWidth().padding(top = 20.dp), Arrangement.spacedBy(4.dp)) {
            QuietButton("Delete", destructive = true, onClick = onForget)
            QuietButton("Cancel", Modifier.weight(1f), onClick = onClose)
            MainButton("Save", enabled = key.isNotBlank() && value.isNotBlank()) { onSave(key, value) }
        }
    }
}
