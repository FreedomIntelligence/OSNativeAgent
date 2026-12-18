package com.dynamicworld.sms.ui

import com.dynamicworld.search.KeywordSearch

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldEmptyState
import com.dynamicworld.designsystem.WorldSurfaceCard
import com.dynamicworld.sms.contacts.SystemContact

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewConversationScreen(
    contacts: List<SystemContact>,
    recentAddresses: List<String>,
    onStartConversation: (List<String>) -> Unit,
    onNavigateBack: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<List<String>>(emptyList()) }
    val requested = query.trim()
    val filtered = contacts.filter { contact ->
        KeywordSearch.matches(requested, listOf(contact.displayName, contact.phone))
    }
    val exactContact = contacts.any { it.matches(requested) }
    val recentContacts = recentAddresses
        .flatMap { it.split(',') }
        .mapNotNull { address -> contacts.firstOrNull { it.matches(address) } }
        .distinctBy { it.contactId }
        .take(4)

    fun toggle(address: String) {
        selected = if (selected.any { it == address }) selected - address else selected + address
        query = ""
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("New conversation") },
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier.testTag("btn_back_new_conversation"),
                    ) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                ),
            )
        },
        bottomBar = {
            Surface(shadowElevation = 8.dp) {
                Button(
                    onClick = { onStartConversation(selected) },
                    enabled = selected.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp)
                        .testTag("btn_start_conversation"),
                ) {
                    Icon(if (selected.size > 1) Icons.Default.Group else Icons.Default.Chat, contentDescription = null)
                    Spacer(Modifier.width(8.dp))
                    Text(if (selected.size > 1) "Start group" else "Start conversation")
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding)
                .testTag("new_conversation_screen"),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    label = { Text("To") },
                    placeholder = { Text("Name or phone number") },
                    leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    singleLine = true,
                    shape = RoundedCornerShape(18.dp),
                    modifier = Modifier.fillMaxWidth()
                        .testTag("input_new_conversation_address"),
                )
            }

            if (selected.isNotEmpty()) {
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            if (selected.size == 1) "Recipient" else "${selected.size} recipients",
                            style = MaterialTheme.typography.labelLarge,
                        )
                        selected.forEach { address ->
                            val contact = contacts.firstOrNull { it.matches(address) }
                            Surface(
                                shape = RoundedCornerShape(14.dp),
                                color = MaterialTheme.colorScheme.primaryContainer,
                                modifier = Modifier.fillMaxWidth().testTag("recipient_chip_${recipientTag(address)}"),
                            ) {
                                Row(
                                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(contact?.displayName ?: address, modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                                    IconButton(onClick = { toggle(address) }) {
                                        Icon(Icons.Default.Close, contentDescription = "Remove recipient")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (requested.isNotBlank() && !exactContact) {
                item {
                    WorldSurfaceCard(
                        modifier = Modifier.fillMaxWidth().testTag("btn_add_recipient"),
                        onClick = { toggle(requested) },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(15.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier.size(44.dp).clip(CircleShape)
                                    .background(MaterialTheme.colorScheme.primaryContainer),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("+", fontWeight = FontWeight.Bold)
                            }
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text("Add $requested", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "Not in contacts",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            if (requested.isBlank() && recentContacts.isNotEmpty()) {
                item {
                    Text("Recent", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 4.dp))
                }
                items(recentContacts, key = { "recent:${it.contactId}" }) { contact ->
                    ContactRow(
                        contact = contact,
                        selected = selected.any { it == contact.phone },
                        tagPrefix = "recent_recipient",
                        onClick = { toggle(contact.phone) },
                    )
                }
            }

            item {
                Text(
                    if (requested.isBlank()) "Contacts" else "Matching contacts",
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            if (filtered.isEmpty()) {
                item {
                    WorldEmptyState(
                        symbol = "⌕",
                        title = if (contacts.isEmpty()) "No contacts yet" else "No matching contacts",
                        body = if (contacts.isEmpty()) {
                            "Type a phone number above, or add a contact from a conversation."
                        } else {
                            "Try another name or enter a phone number."
                        },
                    )
                }
            } else {
                items(
                    items = filtered,
                    key = { "${it.contactId}:${it.phone}" },
                ) { contact ->
                    ContactRow(
                        contact = contact,
                        selected = selected.any { it == contact.phone },
                        tagPrefix = "recipient",
                        onClick = { toggle(contact.phone) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ContactRow(
    contact: SystemContact,
    selected: Boolean,
    tagPrefix: String,
    onClick: () -> Unit,
) {
    WorldSurfaceCard(
        modifier = Modifier.fillMaxWidth().testTag("${tagPrefix}_${contact.contactId}"),
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier.size(44.dp).clip(CircleShape)
                    .background(MaterialTheme.colorScheme.secondaryContainer),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.Person, contentDescription = null)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    contact.displayName,
                    style = MaterialTheme.typography.titleMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    contact.phone,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (selected) {
                Surface(shape = CircleShape, color = MaterialTheme.colorScheme.primary) {
                    Icon(
                        Icons.Default.Check,
                        contentDescription = "Selected",
                        tint = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.padding(6.dp).size(18.dp),
                    )
                }
            } else {
                Icon(Icons.Default.Person, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

private fun recipientTag(value: String): String = value.lowercase()
    .replace(Regex("[^a-z0-9]+"), "_")
    .trim('_')
