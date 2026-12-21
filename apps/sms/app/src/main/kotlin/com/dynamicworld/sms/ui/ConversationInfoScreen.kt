package com.dynamicworld.sms.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.ContactPage
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.RemoveCircleOutline
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Sms
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard
import com.dynamicworld.sms.contacts.SystemContact
import com.dynamicworld.sms.database.entities.Message
import com.dynamicworld.sms.database.entities.ConversationProfile
import com.dynamicworld.sms.domain.MessageSendPolicy
import com.dynamicworld.sms.domain.ConversationAddressPolicy
import com.dynamicworld.sms.domain.SenderProvenancePolicy
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.launch

@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun ConversationInfoScreen(
    threadId: String,
    address: String,
    profile: ConversationProfile? = null,
    messages: List<Message>,
    contact: SystemContact?,
    participantContacts: List<SystemContact> = emptyList(),
    allContacts: List<SystemContact> = emptyList(),
    onRenameGroup: suspend (String, String) -> Boolean = { _, _ -> false },
    onAddGroupParticipant: suspend (String, String) -> Boolean = { _, _ -> false },
    onRemoveGroupParticipant: suspend (String, String) -> Boolean = { _, _ -> false },
    onNavigateBack: () -> Unit,
    onOpenSharedContent: () -> Unit,
    onViewContact: (SystemContact) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var showRenameDialog by remember(threadId) { mutableStateOf(false) }
    var titleDraft by remember(threadId, profile?.title) { mutableStateOf(profile?.title.orEmpty()) }
    var showAddPeopleDialog by remember(threadId) { mutableStateOf(false) }
    var pendingRemoval by remember(threadId) { mutableStateOf<String?>(null) }
    val peerMessage = messages.lastOrNull { it.direction == "inbox" }
    val recipients = ConversationAddressPolicy.recipients(address)
    val isGroup = recipients.size > 1
    val knownParticipants = participantContacts.ifEmpty { listOfNotNull(contact) }
    val participantNames = recipients.map { recipient ->
        knownParticipants.firstOrNull { it.matches(recipient) }?.displayName ?: recipient
    }
    val senderClass = if (isGroup) {
        if (knownParticipants.size == recipients.size) SenderProvenancePolicy.KNOWN_CONTACT
        else SenderProvenancePolicy.STRANGER
    } else SenderProvenancePolicy.visibleSenderClass(
        senderClass = peerMessage?.sender_class.orEmpty(),
        isKnownContact = contact != null,
    )
    val displayName = if (isGroup) {
        profile?.title?.takeIf { it.isNotBlank() } ?: participantNames.joinToString(", ")
    } else SenderProvenancePolicy.primaryDisplayName(
        senderClass = senderClass,
        address = address,
        profileName = peerMessage?.sender_name.orEmpty(),
        contactName = contact?.displayName ?: address,
    )
    val attachments = messages.filter { it.attachment_name.isNotBlank() }
    val outgoing = messages.filter { it.direction == "sent" }
    val failed = outgoing.count { it.send_status == MessageSendPolicy.FAILED }
    val trustLabel = if (isGroup) "Group · ${recipients.size} people" else when (senderClass) {
        SenderProvenancePolicy.KNOWN_CONTACT -> "Saved contact"
        SenderProvenancePolicy.OFFICIAL -> "Official sender"
        SenderProvenancePolicy.VERIFIED_BUSINESS -> "Verified business"
        SenderProvenancePolicy.UNVERIFIED -> "Unverified sender"
        else -> "Unknown sender"
    }

    Scaffold(
        modifier = Modifier.testTag("screen_conversation_info"),
        containerColor = Color(0xFFF5F7FA),
        topBar = {
            Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 1.dp, modifier = Modifier.statusBarsPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_conversation_info_back")) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                    Text("Conversation details", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    ContactIdentityAvatar(
                        contact = if (isGroup) null else contact,
                        identity = if (isGroup) address else address,
                        size = 82.dp,
                        group = isGroup,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        displayName,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (isGroup) participantNames.joinToString(" · ") else address,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(8.dp))
                    WorldStatusPill(
                        trustLabel,
                        if (senderClass in setOf(SenderProvenancePolicy.KNOWN_CONTACT, SenderProvenancePolicy.OFFICIAL, SenderProvenancePolicy.VERIFIED_BUSINESS)) {
                            WorldStatusTone.SUCCESS
                        } else WorldStatusTone.WARNING,
                    )
                    if (isGroup) {
                        TextButton(
                            onClick = {
                                titleDraft = profile?.title.orEmpty()
                                showRenameDialog = true
                            },
                            modifier = Modifier.testTag("btn_group_rename"),
                        ) {
                            Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(6.dp))
                            Text(if (profile?.title.isNullOrBlank()) "Name group" else "Edit name")
                        }
                    }
                }
            }
            if (contact != null) {
                item {
                    InfoActionRow(
                        icon = Icons.Default.ContactPage,
                        title = "View in Contacts",
                        detail = "Android Contacts is the identity source",
                        tag = "btn_info_view_contact",
                        onClick = { onViewContact(contact) },
                    )
                }
            }
            if (isGroup) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "${recipients.size} people",
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = { showAddPeopleDialog = true },
                            modifier = Modifier.testTag("btn_group_add_people"),
                        ) {
                            Icon(Icons.Default.PersonAdd, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.size(5.dp))
                            Text("Add people")
                        }
                    }
                }
                items(recipients, key = { "participant:$it" }) { recipient ->
                    val participant = knownParticipants.firstOrNull { it.matches(recipient) }
                    ParticipantRow(
                        title = participant?.displayName ?: recipient,
                        detail = participant?.phone ?: "Not in Android Contacts",
                        contact = participant,
                        // Contact IDs are device-local and can change after a
                        // reset.  The phone identity is the canonical member
                        // key and therefore the stable UI/resource boundary.
                        tag = "group_participant_${recipientTag(recipient)}",
                        canRemove = recipients.size > 2,
                        onOpen = { if (participant != null) onViewContact(participant) },
                        onRemove = { pendingRemoval = recipient },
                    )
                }
            }
            item {
                InfoActionRow(
                    icon = Icons.Default.Notifications,
                    title = "Message notifications",
                    detail = "Sounds, alerts and lock-screen visibility",
                    tag = "btn_info_notifications",
                    onClick = {
                        context.startActivity(
                            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                                .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                        )
                    },
                )
            }
            item {
                WorldSurfaceCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Security, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Spacer(Modifier.size(10.dp))
                            Text("Identity and trust", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        }
                        Text(
                            if (isGroup) {
                                "${recipients.size} current members. People are resolved through Android Contacts; group identity stays stable when membership changes."
                            } else when (senderClass) {
                                SenderProvenancePolicy.KNOWN_CONTACT -> "This address matches $displayName in Android Contacts."
                                SenderProvenancePolicy.OFFICIAL -> "The world transport marks this sender as an official service."
                                SenderProvenancePolicy.VERIFIED_BUSINESS -> "The world transport marks this sender as a verified business."
                                else -> "This sender is not verified by Android Contacts or a trusted service profile. Treat links and requests carefully."
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            item {
                InfoActionRow(
                    icon = Icons.Default.AttachFile,
                    title = "Shared content",
                    detail = if (attachments.isEmpty()) {
                        "Media, links and files · nothing shared yet"
                    } else {
                        "${attachments.size} shared item${if (attachments.size == 1) "" else "s"} · open gallery"
                    },
                    tag = "btn_info_shared_content",
                    onClick = onOpenSharedContent,
                )
            }
            if (attachments.isEmpty()) {
                item {
                    WorldSurfaceCard(Modifier.fillMaxWidth()) {
                        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.AttachFile, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.size(12.dp))
                            Column {
                                Text("No shared files", fontWeight = FontWeight.SemiBold)
                                Text("Attachments in this thread will appear here", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            } else {
                items(attachments, key = { it.message_id }) { message ->
                    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("shared_attachment_${message.message_id}")) {
                        Row(Modifier.padding(15.dp), verticalAlignment = Alignment.CenterVertically) {
                            SyntheticAttachmentPreview(
                                fileId = message.attachment_file_id,
                                name = message.attachment_name,
                                unavailable = message.attachment_file_id.isBlank(),
                                modifier = Modifier.size(52.dp),
                            )
                            Spacer(Modifier.size(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(message.attachment_name, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(message.timestamp)), color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showRenameDialog) {
        AlertDialog(
            onDismissRequest = { showRenameDialog = false },
            title = { Text("Group name") },
            text = {
                OutlinedTextField(
                    value = titleDraft,
                    onValueChange = { titleDraft = it.take(80) },
                    label = { Text("Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                        .semantics { testTagsAsResourceId = true }
                        .testTag("input_group_name"),
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            if (onRenameGroup(threadId, titleDraft)) showRenameDialog = false
                        }
                    },
                    enabled = titleDraft.trim().isNotBlank(),
                    modifier = Modifier.semantics { testTagsAsResourceId = true }
                        .testTag("btn_group_name_save"),
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(
                    onClick = { showRenameDialog = false },
                    modifier = Modifier.semantics { testTagsAsResourceId = true }
                        .testTag("btn_group_name_cancel"),
                ) { Text("Cancel") }
            },
        )
    }

    if (showAddPeopleDialog) {
        val candidates = allContacts.filter { candidate ->
            recipients.none { ConversationAddressPolicy.sameParticipant(it, candidate.phone) }
        }
        AlertDialog(
            onDismissRequest = { showAddPeopleDialog = false },
            title = { Text("Add people") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (candidates.isEmpty()) {
                        Text("Everyone in Contacts is already here.")
                    } else candidates.take(6).forEach { candidate ->
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            onClick = {
                                scope.launch {
                                    if (onAddGroupParticipant(threadId, candidate.phone)) {
                                        showAddPeopleDialog = false
                                    }
                                }
                            },
                            modifier = Modifier.fillMaxWidth()
                                .semantics { testTagsAsResourceId = true }
                                .testTag("btn_group_add_${recipientTag(candidate.phone)}"),
                        ) {
                            Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                SyntheticIdentityAvatar(identity = candidate.phone, size = 38.dp)
                                Spacer(Modifier.size(10.dp))
                                Column {
                                    Text(candidate.displayName, fontWeight = FontWeight.SemiBold)
                                    Text(candidate.phone, style = MaterialTheme.typography.bodySmall)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(
                    onClick = { showAddPeopleDialog = false },
                    modifier = Modifier.semantics { testTagsAsResourceId = true }
                        .testTag("btn_group_add_done"),
                ) { Text("Done") }
            },
        )
    }

    pendingRemoval?.let { recipient ->
        val person = knownParticipants.firstOrNull { it.matches(recipient) }
        val label = person?.displayName ?: recipient
        AlertDialog(
            onDismissRequest = { pendingRemoval = null },
            title = { Text("Remove $label?") },
            text = { Text("They will no longer receive new messages in this conversation. Earlier messages stay in the history.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        scope.launch {
                            if (onRemoveGroupParticipant(threadId, recipient)) pendingRemoval = null
                        }
                    },
                    modifier = Modifier.semantics { testTagsAsResourceId = true }
                        .testTag("btn_group_remove_confirm"),
                ) { Text("Remove", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingRemoval = null },
                    modifier = Modifier.semantics { testTagsAsResourceId = true }
                        .testTag("btn_group_remove_cancel"),
                ) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun InfoMetric(value: String, label: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun InfoActionRow(icon: ImageVector, title: String, detail: String, tag: String, onClick: () -> Unit) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth().testTag(tag),
        onClick = onClick,
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(46.dp).background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            }
            Spacer(Modifier.size(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold)
                Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            Icon(Icons.Default.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ParticipantRow(
    title: String,
    detail: String,
    contact: SystemContact?,
    tag: String,
    canRemove: Boolean,
    onOpen: () -> Unit,
    onRemove: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth().testTag(tag),
    ) {
        Row(Modifier.padding(start = 16.dp, top = 10.dp, bottom = 10.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            ContactIdentityAvatar(contact = contact, identity = title, size = 46.dp)
            Spacer(Modifier.size(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold)
                Text(detail, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
            }
            IconButton(onClick = onOpen) {
                Icon(Icons.Default.ContactPage, contentDescription = "Open contact")
            }
            if (canRemove) {
                IconButton(onClick = onRemove, modifier = Modifier.testTag("${tag}_remove")) {
                    Icon(Icons.Default.RemoveCircleOutline, contentDescription = "Remove $title", tint = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}

private fun avatarColor(value: String): Color {
    val palette = listOf(Color(0xFF4E5DD7), Color(0xFF008577), Color(0xFF9C4D8B), Color(0xFFB05D25))
    return palette[(value.hashCode() and Int.MAX_VALUE) % palette.size]
}

private fun recipientTag(value: String): String = value.lowercase()
    .replace(Regex("[^a-z0-9]+"), "_")
    .trim('_')
