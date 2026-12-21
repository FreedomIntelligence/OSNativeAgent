package com.phoneuse.mweibo.ui.screens

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable

@Composable
internal fun DiscardPostDialog(onKeepEditing: () -> Unit, onDiscard: () -> Unit) {
    AlertDialog(
        onDismissRequest = onKeepEditing,
        title = { Text("放弃编辑？") },
        text = { Text("尚未发送的内容将被丢弃。") },
        confirmButton = { TextButton(onClick = onDiscard) { Text("放弃") } },
        dismissButton = { TextButton(onClick = onKeepEditing) { Text("继续编辑") } },
    )
}
