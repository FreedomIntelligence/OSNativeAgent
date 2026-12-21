package com.dynamicworld.sms.ui

import com.dynamicworld.search.KeywordSearch

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ChatBubble
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Message
import androidx.compose.material.icons.filled.Group
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldEmptyState
import com.dynamicworld.sms.contacts.SystemContact
import com.dynamicworld.sms.database.entities.Message
import com.dynamicworld.sms.database.entities.ConversationProfile
import kotlinx.coroutines.launch

private enum class HomeSection { MESSAGES, CONTACTS }

/**
 * Stable, user-visible home for the messaging domain.
 *
 * Contacts are intentionally read from Android ContactsProvider. This screen
 * only exposes normal user actions; it is not an evaluator or private-data UI.
 */
@Composable
fun MessagingHomeScreen(
    allMessages: List<Message>,
    threadHeads: List<Message>,
    contacts: List<SystemContact>,
    conversationProfiles: List<ConversationProfile> = emptyList(),
    onOpenThread: (threadId: String, address: String) -> Unit,
    onOpenContact: (String) -> Unit,
    onNewConversation: () -> Unit,
    onOpenSettings: () -> Unit,
    onAddContact: suspend (displayName: String, address: String) -> Boolean,
) {
    var section by rememberSaveable { mutableStateOf(HomeSection.MESSAGES) }

    Scaffold(
        modifier = Modifier.testTag("messaging_home"),
        containerColor = MaterialTheme.colorScheme.surface,
        bottomBar = {
            NavigationBar(
                containerColor = MaterialTheme.colorScheme.surface,
                tonalElevation = 2.dp,
            ) {
                NavigationBarItem(
                    selected = section == HomeSection.MESSAGES,
                    onClick = { section = HomeSection.MESSAGES },
                    icon = { Icon(Icons.Default.ChatBubble, contentDescription = null) },
                    label = { Text("Messages") },
                    modifier = Modifier.testTag("tab_messages"),
                )
                NavigationBarItem(
                    selected = false,
                    onClick = onOpenSettings,
                    icon = { Icon(Icons.Default.Settings, contentDescription = "Settings") },
                    label = { Text("Settings") },
                    modifier = Modifier.testTag("tab_messaging_settings"),
                )
                NavigationBarItem(
                    selected = section == HomeSection.CONTACTS,
                    onClick = { section = HomeSection.CONTACTS },
                    icon = { Icon(Icons.Default.Person, contentDescription = null) },
                    label = { Text("Contacts") },
                    modifier = Modifier.testTag("tab_contacts"),
                )
            }
        },
        floatingActionButton = {
            androidx.compose.material3.FloatingActionButton(
                onClick = onNewConversation,
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier.testTag("btn_new_conversation"),
            ) { Icon(Icons.Default.Edit, contentDescription = "New message") }
        },
    ) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            when (section) {
                HomeSection.MESSAGES -> ThreadListScreen(
                    allMessages = allMessages,
                    threadHeads = threadHeads,
                    contacts = contacts,
                    conversationProfiles = conversationProfiles,
                    onOpenThread = onOpenThread,
                )
                HomeSection.CONTACTS -> ContactsScreen(
                    contacts = contacts,
                    threadHeads = threadHeads,
                    onOpenContact = onOpenContact,
                    onNewConversation = onNewConversation,
                    onAddContact = onAddContact,
                )
            }
        }
    }
}

@Composable
private fun ContactsScreen(
    contacts: List<SystemContact>,
    threadHeads: List<Message>,
    onOpenContact: (String) -> Unit,
    onNewConversation: () -> Unit,
    onAddContact: suspend (displayName: String, address: String) -> Boolean,
) {
    var query by rememberSaveable { mutableStateOf("") }
    var showAddContact by rememberSaveable { mutableStateOf(false) }
    val filtered = remember(contacts, query) {
        contacts.filter {
            KeywordSearch.matches(query, listOf(it.displayName, it.phone))
        }
    }
    val recentContacts = remember(contacts, threadHeads) {
        threadHeads.flatMap { head -> head.address.split(',') }
            .mapNotNull { address -> contacts.firstOrNull { it.matches(address.trim()) } }
            .distinctBy { it.contactId }
            .take(3)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("contacts_screen"),
        contentPadding = PaddingValues(bottom = 110.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 20.dp, top = 18.dp, end = 12.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Contacts", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
                    Text(
                        when (contacts.size) {
                            0 -> "People saved on this device"
                            1 -> "1 contact"
                            else -> "${contacts.size} contacts"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(
                    onClick = { showAddContact = true },
                    modifier = Modifier.testTag("btn_add_contact"),
                ) { Icon(Icons.Default.Add, contentDescription = "Add contact") }
            }
        }
        item {
            MessageSearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = "Search contacts",
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
                    .testTag("input_contact_search"),
            )
        }
        item {
            Surface(
                onClick = onNewConversation,
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(6.dp),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp)
                    .testTag("btn_contacts_new_group"),
            ) {
                Row(Modifier.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Group, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text("New group", fontWeight = FontWeight.SemiBold)
                        Text("Choose two or more people", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
        if (query.isBlank() && recentContacts.isNotEmpty()) {
            item {
                Text(
                    "Recent",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
            }
            items(recentContacts, key = { "recent:${it.contactId}" }) { contact ->
                ContactMessageRow(contact = contact, onClick = { onOpenContact(contact.phone) })
            }
            item {
                Text(
                    "All contacts",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
                )
            }
        }
        if (filtered.isEmpty()) {
            item {
                Box(Modifier.padding(horizontal = 20.dp).testTag("empty_contacts")) {
                    WorldEmptyState(
                        symbol = "+",
                        title = if (contacts.isEmpty()) "No contacts yet" else "No matching contacts",
                        body = if (contacts.isEmpty()) {
                            "Add a person here, or start a message with any phone number."
                        } else {
                            "Try another name or phone number."
                        },
                    )
                }
            }
        } else {
            items(filtered, key = { "${it.contactId}:${it.phone}" }) { contact ->
                ContactMessageRow(contact = contact, onClick = { onOpenContact(contact.phone) })
                androidx.compose.material3.Divider(
                    modifier = Modifier.padding(start = 86.dp, end = 20.dp),
                    color = androidx.compose.ui.graphics.Color(0xFFE9ECF1),
                )
            }
        }
    }

    if (showAddContact) {
        NewContactDialog(
            onDismiss = { showAddContact = false },
            onSave = onAddContact,
        )
    }
}

@Composable
private fun ContactMessageRow(contact: SystemContact, onClick: () -> Unit) {
    Column(modifier = Modifier.fillMaxWidth().testTag("contact_${contact.contactId}")) {
      Row(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick)
            .padding(horizontal = 20.dp, vertical = 12.dp)
            .testTag("home_contact_${contact.contactId}"),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        ContactIdentityAvatar(contact = contact, identity = contact.phone, size = 50.dp)
        Spacer(Modifier.width(14.dp))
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
        Icon(Icons.Default.Message, contentDescription = "Message ${contact.displayName}")
      }
    }
}

@Composable
@OptIn(ExperimentalComposeUiApi::class)
private fun NewContactDialog(
    onDismiss: () -> Unit,
    onSave: suspend (displayName: String, address: String) -> Boolean,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var phone by rememberSaveable { mutableStateOf("") }
    var saveError by rememberSaveable { mutableStateOf(false) }
    var saving by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    AlertDialog(
        onDismissRequest = { if (!saving) onDismiss() },
        title = { Text("New contact") },
        text = {
            Column(
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.semantics { testTagsAsResourceId = true },
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it; saveError = false },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_contact_name"),
                )
                OutlinedTextField(
                    value = phone,
                    onValueChange = { phone = it; saveError = false },
                    label = { Text("Phone number") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("input_contact_phone"),
                )
                if (saveError) {
                    Text(
                        "Contact could not be saved. Check the name, number, and Contacts permission.",
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !saving && name.isNotBlank() && phone.isNotBlank(),
                onClick = {
                    saving = true
                    scope.launch {
                        val saved = onSave(name.trim(), phone.trim())
                        saving = false
                        saveError = !saved
                        if (saved) onDismiss()
                    }
                },
                modifier = Modifier.testTag("btn_save_contact"),
            ) { Text(if (saving) "Saving…" else "Save") }
        },
        dismissButton = {
            TextButton(
                onClick = onDismiss,
                enabled = !saving,
                modifier = Modifier.testTag("btn_cancel_contact"),
            ) { Text("Cancel") }
        },
    )
}
