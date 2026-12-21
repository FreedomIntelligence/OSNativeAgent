package com.dynamicworld.designsystem

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue

/** A persistent, viewport-independent error. Dismissal never retries a transaction. */
@Composable
fun WorldErrorDialog(message: String?, title: String = "Unable to continue") {
    var dismissed by remember(message) { mutableStateOf(false) }
    if (!message.isNullOrBlank() && !dismissed) {
        AlertDialog(
            onDismissRequest = { dismissed = true },
            title = { Text(title) },
            text = { Text(message) },
            confirmButton = { TextButton(onClick = { dismissed = true }) { Text("OK") } },
        )
    }
}
