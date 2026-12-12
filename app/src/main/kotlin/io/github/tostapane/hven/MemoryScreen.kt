// The Memory screen: everything Hven remembers, to check, edit and delete without the model.
package io.github.tostapane.hven

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier

// memories is null until they are read.
@Composable
fun MemoryDialog(
    memories: List<Memory>?, error: String, onEdit: (Memory, String, String) -> Unit, onForget: (List<Memory>) -> Unit, onClose: () -> Unit,
) {
    var editing by remember { mutableStateOf<Memory?>(null) }
    editing?.let { memory ->
        EditMemoryDialog(memory, onSave = { key, value -> onEdit(memory, key, value); editing = null }, onClose = { editing = null })
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Memory") },
        text = {
            Column {
                Text("What you asked Hven to remember. It stays on this phone, also after New chat.")
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
                if (memories?.isEmpty() == true) Text("Nothing yet.")
                LazyColumn {
                    items(memories.orEmpty(), key = { it.id }) { memory ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(memory.line, Modifier.weight(1f))
                            TextButton(onClick = { editing = memory }) { Text("Edit") }
                            TextButton(onClick = { onForget(listOf(memory)) }) { Text("Delete") }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
        dismissButton = { TextButton(onClick = { onForget(memories.orEmpty()) }, enabled = !memories.isNullOrEmpty()) { Text("Delete all") } },
    )
}

// The kind can't change. A person's name is looked up in the contacts again.
@Composable
private fun EditMemoryDialog(memory: Memory, onSave: (String, String) -> Unit, onClose: () -> Unit) {
    var key by remember { mutableStateOf(memory.key) }
    var value by remember { mutableStateOf(memory.value) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Edit ${memory.kind}") },
        text = {
            Column {
                OutlinedTextField(key, { key = it.take(MAX_KEY) }, label = { Text("Name") })
                OutlinedTextField(value, { value = it.take(MAX_VALUE) }, label = { Text(if (memory.kind == "person") "Contact" else "Value") })
            }
        },
        confirmButton = { TextButton(onClick = { onSave(key, value) }, enabled = key.isNotBlank() && value.isNotBlank()) { Text("Save") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Cancel") } },
    )
}
