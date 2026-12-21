package com.dynamicworld.sms.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Send
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldEmptyState
import com.dynamicworld.sms.contacts.SystemContact
import com.dynamicworld.sms.database.entities.Message
import com.dynamicworld.sms.domain.MessageSendPolicy
import com.dynamicworld.sms.domain.ConversationAddressPolicy
import com.dynamicworld.sms.domain.SenderProvenancePolicy
import java.text.DateFormat
import java.util.Calendar
import java.util.Date
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalComposeUiApi::class)
@Composable
fun ConversationScreen(
    threadId: String,
    address: String,
    viewModel: SmsViewModel,
    contact: SystemContact? = null,
    participantContacts: List<SystemContact> = emptyList(),
    focusMessageId: String? = null,
    initialDraft: String = "",
    initialDraftRequestId: Long = 0L,
    shareReceiptHandle: String = "",
    onOutboundResult: (OutboundMessageResult) -> Unit = {},
    onAddContact: suspend (displayName: String, address: String) -> Boolean = { _, _ -> false },
    onViewContact: (SystemContact) -> Unit = {},
    onOpenConversationInfo: () -> Unit = {},
    onNavigateBack: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val messagesFlow = remember(threadId) { viewModel.threadMessages(threadId) }
    val messages by messagesFlow.collectAsState()
    val profileFlow = remember(threadId) { viewModel.conversationProfile(threadId) }
    val profile by profileFlow.collectAsState()
    val liveContacts by viewModel.contacts.collectAsState()
    val messageListState = rememberLazyListState()
    var draft by remember(address, initialDraftRequestId, initialDraft) {
        mutableStateOf(initialDraft)
    }
    var showAddContact by remember(address) { mutableStateOf(false) }
    var contactNameDraft by remember(address) { mutableStateOf("") }
    var contactSaveError by remember(address) { mutableStateOf(false) }
    val effectiveAddress = profile?.participant_addresses ?: address
    val peerMessage = messages.lastOrNull { it.direction == "inbox" }
    val recipientAddresses = ConversationAddressPolicy.recipients(effectiveAddress)
    val isGroup = recipientAddresses.size > 1
    val knownParticipants = recipientAddresses.mapNotNull { recipient ->
        liveContacts.firstOrNull { it.matches(recipient) }
    }.ifEmpty { participantContacts.ifEmpty { listOfNotNull(contact) } }
    val participantNames = recipientAddresses.map { recipient ->
        knownParticipants.firstOrNull { it.matches(recipient) }?.displayName ?: recipient
    }
    val visibleSenderClass = if (isGroup) {
        if (knownParticipants.size == recipientAddresses.size) SenderProvenancePolicy.KNOWN_CONTACT
        else SenderProvenancePolicy.STRANGER
    } else SenderProvenancePolicy.visibleSenderClass(
        senderClass = peerMessage?.sender_class.orEmpty(),
        isKnownContact = contact != null,
    )
    val headerName = if (isGroup) {
        profile?.title?.takeIf { it.isNotBlank() } ?: participantNames.joinToString(", ")
    } else SenderProvenancePolicy.primaryDisplayName(
        senderClass = visibleSenderClass,
        address = address,
        profileName = peerMessage?.sender_name.orEmpty(),
        contactName = contact?.displayName ?: effectiveAddress,
    )
    val identityLine = if (isGroup) {
        "${recipientAddresses.size} people"
    } else when (visibleSenderClass) {
        SenderProvenancePolicy.KNOWN_CONTACT -> effectiveAddress
        SenderProvenancePolicy.OFFICIAL -> "Official sender · $effectiveAddress"
        SenderProvenancePolicy.VERIFIED_BUSINESS -> "Verified business · $effectiveAddress"
        SenderProvenancePolicy.UNVERIFIED -> "Unverified sender · $effectiveAddress"
        else -> "Not in contacts · $effectiveAddress"
    }

    LaunchedEffect(threadId) { viewModel.markThreadRead(threadId) }
    LaunchedEffect(focusMessageId, messages) {
        val focusIndex = focusMessageId?.let { id -> messages.indexOfFirst { it.message_id == id } } ?: -1
        if (focusIndex >= 0) messageListState.animateScrollToItem(focusIndex)
    }

    Scaffold(
        containerColor = Color(0xFFF5F7FA),
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ContactIdentityAvatar(
                            contact = if (isGroup) null else contact ?: knownParticipants.singleOrNull(),
                            identity = if (isGroup) threadId else effectiveAddress,
                            group = isGroup,
                        )
                        Spacer(Modifier.width(10.dp))
                        Column {
                            Text(
                                headerName,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                identityLine,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.testTag("conversation_sender_identity"),
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_back_thread")) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    IconButton(
                        onClick = onOpenConversationInfo,
                        modifier = Modifier.testTag("btn_conversation_info"),
                    ) {
                        Icon(Icons.Default.Info, contentDescription = "Conversation details")
                    }
                    if (!isGroup && contact != null) {
                        IconButton(
                            onClick = { onViewContact(contact) },
                            modifier = Modifier.testTag("btn_view_contact"),
                        ) {
                            Icon(Icons.Default.Person, contentDescription = "View contact")
                        }
                    } else if (!isGroup && address.isNotBlank()) {
                        IconButton(
                            onClick = {
                                contactSaveError = false
                                showAddContact = true
                            },
                            modifier = Modifier.testTag("btn_add_sender_to_contacts"),
                        ) {
                            Icon(Icons.Default.PersonAdd, contentDescription = "Add contact")
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface,
                    titleContentColor = MaterialTheme.colorScheme.onSurface,
                    navigationIconContentColor = MaterialTheme.colorScheme.onSurface,
                ),
            )
        },
        bottomBar = {
            Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 3.dp) {
                Row(
                    modifier = Modifier.fillMaxWidth().navigationBarsPadding().imePadding()
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = {}, enabled = false) {
                        Icon(Icons.Default.Add, contentDescription = "Add attachment")
                    }
                    OutlinedTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        placeholder = { Text(if (isGroup) "Message group" else "Message $headerName") },
                        shape = RoundedCornerShape(24.dp),
                        maxLines = 4,
                        modifier = Modifier.weight(1f).testTag("input_sms_body"),
                    )
                    Spacer(Modifier.width(8.dp))
                    FloatingActionButton(
                        onClick = {
                            val body = draft.trim()
                            if (body.isNotEmpty()) {
                                scope.launch {
                                    val entityReference = messages.asReversed()
                                        .firstOrNull {
                                            it.direction == "inbox" && it.entity_reference.isNotBlank()
                                        }
                                        ?.entity_reference.orEmpty()
                                    val result = viewModel.sendMessage(
                                        threadId,
                                        effectiveAddress,
                                        body,
                                        entityReference,
                                    )
                                    if (shareReceiptHandle.isNotBlank()) onOutboundResult(result)
                                    draft = ""
                                }
                            }
                        },
                        containerColor = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(48.dp).testTag("btn_send_sms"),
                    ) {
                        Icon(Icons.Default.Send, contentDescription = "Send", tint = MaterialTheme.colorScheme.onPrimary)
                    }
                }
            }
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(padding)
                .padding(horizontal = 14.dp, vertical = 8.dp).testTag("message_list"),
            state = messageListState,
            verticalArrangement = Arrangement.spacedBy(7.dp, Alignment.Bottom),
        ) {
            if (messages.isEmpty()) {
                item {
                    WorldEmptyState(
                        symbol = "✦",
                        title = "Start the conversation",
                        body = "Messages and world updates exchanged with $headerName will appear here.",
                    )
                }
            } else {
                items(messages, key = { it.message_id }) { msg ->
                    MessageBubble(
                        msg = msg,
                        senderLabel = if (
                            isGroup && msg.direction == "inbox" && msg.sender_address.isNotBlank()
                        ) {
                            knownParticipants.firstOrNull { it.matches(msg.sender_address) }
                                ?.displayName ?: msg.sender_address
                        } else "",
                        onRetry = {
                            scope.launch {
                                val result = viewModel.retryMessage(msg.message_id)
                                if (shareReceiptHandle.isNotBlank() && result != null) {
                                    onOutboundResult(result)
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    if (showAddContact) {
        AlertDialog(
            onDismissRequest = { showAddContact = false },
            title = { Text("Add to contacts") },
            text = {
                Column(
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.semantics { testTagsAsResourceId = true },
                ) {
                    Text(address, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OutlinedTextField(
                        value = contactNameDraft,
                        onValueChange = {
                            contactNameDraft = it
                            contactSaveError = false
                        },
                        label = { Text("Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("input_new_contact_name"),
                    )
                    if (contactSaveError) {
                        Text(
                            "Contact could not be saved. Check Contacts permission and try again.",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.testTag("error_add_contact"),
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val requestedName = contactNameDraft.trim()
                        if (requestedName.isNotEmpty()) {
                            scope.launch {
                                val saved = onAddContact(requestedName, address)
                                contactSaveError = !saved
                                if (saved) {
                                    contactNameDraft = ""
                                    showAddContact = false
                                }
                            }
                        }
                    },
                    modifier = Modifier.semantics { testTagsAsResourceId = true }
                        .testTag("btn_save_new_contact"),
                ) { Text("Save") }
            },
            dismissButton = {
                TextButton(
                    onClick = { showAddContact = false },
                    modifier = Modifier.semantics { testTagsAsResourceId = true }
                        .testTag("btn_cancel_add_contact"),
                ) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun MessageBubble(msg: Message, senderLabel: String = "", onRetry: () -> Unit) {
    if (msg.direction == "system" || msg.message_type == "group_event") {
        Column(
            modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp)
                .testTag("message_${msg.message_id}"),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFFE8EBF2),
            ) {
                Text(
                    msg.body,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                )
            }
        }
        return
    }
    val sent = msg.direction == "sent"
    val bubbleColor = if (sent) Color(0xFF4E5DD7) else Color.White
    val textColor = if (sent) Color.White else MaterialTheme.colorScheme.onSurface
    val alignment = if (sent) Alignment.End else Alignment.Start

    Column(
        modifier = Modifier.fillMaxWidth().testTag("message_${msg.message_id}"),
        horizontalAlignment = alignment,
    ) {
        if (senderLabel.isNotBlank()) {
            Text(
                senderLabel,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 8.dp, bottom = 3.dp)
                    .testTag("message_sender_${msg.message_id}"),
            )
        }
        Surface(
            shape = RoundedCornerShape(
                topStart = 18.dp,
                topEnd = 18.dp,
                bottomStart = if (sent) 18.dp else 5.dp,
                bottomEnd = if (sent) 5.dp else 18.dp,
            ),
            color = bubbleColor,
            shadowElevation = if (sent) 0.dp else 1.dp,
            modifier = Modifier.widthIn(max = 300.dp),
        ) {
            Text(
                msg.body,
                color = textColor,
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.background(bubbleColor).padding(horizontal = 14.dp, vertical = 9.dp),
            )
        }
        if (msg.attachment_name.isNotEmpty()) {
            Spacer(Modifier.height(3.dp))
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color(0xFFFFE5B8),
                modifier = Modifier.widthIn(max = 280.dp).testTag("attachment_${msg.message_id}"),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    SyntheticAttachmentPreview(
                        msg.attachment_file_id,
                        msg.attachment_name,
                        unavailable = msg.attachment_file_id.isBlank(),
                        modifier = Modifier.size(52.dp),
                    )
                    Text(
                        "Attachment · ${msg.attachment_name}",
                        color = Color(0xFF6A4700),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                    )
                }
            }
        }
        Spacer(Modifier.height(3.dp))
        Text(
            formatMessageTime(msg.timestamp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
        if (sent) {
            val statusLabel = when (msg.send_status) {
                MessageSendPolicy.FAILED -> "Not sent"
                MessageSendPolicy.SENT -> "Sent"
                else -> msg.send_status.replace('_', ' ').replaceFirstChar { it.titlecase() }
            }
            Text(
                statusLabel,
                style = MaterialTheme.typography.labelMedium,
                color = if (msg.send_status == MessageSendPolicy.FAILED) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
                modifier = Modifier.padding(horizontal = 4.dp)
                    .testTag("message_status_${msg.message_id}"),
            )
            if (MessageSendPolicy.canRetry(msg.direction, msg.send_status)) {
                TextButton(
                    onClick = onRetry,
                    modifier = Modifier.testTag("btn_retry_message_${msg.message_id}"),
                ) { Text("Retry") }
            }
        }
    }
}

private fun formatMessageTime(timestamp: Long): String {
    val now = Calendar.getInstance()
    val messageTime = Calendar.getInstance().apply { timeInMillis = timestamp }
    val sameDay = now.get(Calendar.ERA) == messageTime.get(Calendar.ERA) &&
        now.get(Calendar.YEAR) == messageTime.get(Calendar.YEAR) &&
        now.get(Calendar.DAY_OF_YEAR) == messageTime.get(Calendar.DAY_OF_YEAR)
    return if (sameDay) {
        DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(timestamp))
    } else {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(timestamp))
    }
}
