package com.dynamicworld.sms.ui

import com.dynamicworld.sms.domain.matchesKeywordSearch

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Divider
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dynamicworld.sms.contacts.SystemContact
import com.dynamicworld.sms.database.entities.Message
import com.dynamicworld.sms.database.entities.ConversationProfile
import com.dynamicworld.sms.domain.ConversationAddressPolicy
import com.dynamicworld.sms.domain.SenderProvenancePolicy
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

private val ThreadDivider = Color(0xFFE9ECF1)
private val SearchCanvas = Color(0xFFF0F2F5)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThreadListScreen(
    allMessages: List<Message>,
    threadHeads: List<Message>,
    contacts: List<SystemContact>,
    conversationProfiles: List<ConversationProfile> = emptyList(),
    onOpenThread: (threadId: String, address: String) -> Unit,
) {
    var query by remember { mutableStateOf("") }
    var conversationFilter by remember { mutableStateOf(ConversationFilter.ALL) }
    val filtered = threadHeads.filter { head ->
        val profile = conversationProfiles.firstOrNull { it.thread_id == head.thread_id }
        val recipients = ConversationAddressPolicy.recipients(
            profile?.participant_addresses ?: head.address,
        )
        val participantContacts = recipients.mapNotNull { recipient -> contacts.firstOrNull { it.matches(recipient) } }
        val contact = participantContacts.singleOrNull()
        val isGroup = recipients.size > 1 || head.message_type == "group"
        val visibleSenderClass = if (isGroup && participantContacts.size == recipients.size) {
            SenderProvenancePolicy.KNOWN_CONTACT
        } else SenderProvenancePolicy.visibleSenderClass(
            senderClass = head.sender_class,
            isKnownContact = contact != null,
        )
        val fields = listOf(profile?.title.orEmpty()) + participantContacts.map { it.displayName }
        val matchesQuery = (allMessages.filter { it.thread_id == head.thread_id }.ifEmpty { listOf(head) })
            .any { it.matchesKeywordSearch(query, fields) }
        val matchesFilter = when (conversationFilter) {
            ConversationFilter.ALL -> true
            ConversationFilter.UNREAD -> !head.read && head.direction == "inbox"
            ConversationFilter.PEOPLE -> isGroup || contact != null || visibleSenderClass == SenderProvenancePolicy.KNOWN_CONTACT
            ConversationFilter.SERVICES -> head.message_type == "push" || visibleSenderClass in setOf(
                SenderProvenancePolicy.OFFICIAL,
                SenderProvenancePolicy.VERIFIED_BUSINESS,
            )
        }
        matchesQuery && matchesFilter
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("thread_list"),
        contentPadding = PaddingValues(bottom = 104.dp),
    ) {
        item {
            MessagesHeader(unread = threadHeads.count { !it.read && it.direction == "inbox" })
        }
        item {
            MessageSearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = "Search conversations",
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp),
            )
        }
        item {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ConversationFilter.entries.forEach { filter ->
                    FilterChip(
                        selected = conversationFilter == filter,
                        onClick = { conversationFilter = filter },
                        label = { Text(filter.label) },
                        modifier = Modifier.testTag("message_filter_${filter.name.lowercase()}")
                    )
                }
            }
        }
        when {
            filtered.isNotEmpty() -> {
                items(filtered, key = { it.thread_id }) { head ->
                    ThreadRow(
                        head = head,
                        contacts = contacts,
                        profile = conversationProfiles.firstOrNull { it.thread_id == head.thread_id },
                        onOpenThread = onOpenThread,
                    )
                    Divider(
                        color = ThreadDivider,
                        modifier = Modifier.padding(start = 88.dp, end = 20.dp),
                    )
                }
            }
            threadHeads.isEmpty() -> {
                item { EmptyInbox() }
            }
            else -> {
                item { EmptySearch(if (query.isNotBlank()) query else conversationFilter.label) }
            }
        }
    }
}

private enum class ConversationFilter(val label: String) {
    ALL("All"),
    UNREAD("Unread"),
    PEOPLE("People"),
    SERVICES("Services"),
}

@Composable
private fun MessagesHeader(unread: Int) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 20.dp, top = 18.dp, end = 16.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                "Messages",
                style = MaterialTheme.typography.headlineLarge,
                fontWeight = FontWeight.Bold,
                letterSpacing = (-0.5).sp,
            )
            Text(
                if (unread == 0) "All caught up" else "$unread unread ${if (unread == 1) "message" else "messages"}",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("message_inbox_status"),
            )
        }
        Surface(
            modifier = Modifier.size(38.dp),
            shape = CircleShape,
            color = MaterialTheme.colorScheme.primary,
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text("M", color = Color.White, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
internal fun MessageSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
) {
    TextField(
        value = value,
        onValueChange = onValueChange,
        placeholder = { Text(placeholder, maxLines = 1) },
        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
        singleLine = true,
        shape = RoundedCornerShape(14.dp),
        colors = TextFieldDefaults.colors(
            focusedContainerColor = SearchCanvas,
            unfocusedContainerColor = SearchCanvas,
            disabledContainerColor = SearchCanvas,
            focusedIndicatorColor = Color.Transparent,
            unfocusedIndicatorColor = Color.Transparent,
        ),
        modifier = modifier.fillMaxWidth().testTag("input_message_search"),
    )
}

@Composable
private fun ThreadRow(
    head: Message,
    contacts: List<SystemContact>,
    profile: ConversationProfile? = null,
    onOpenThread: (threadId: String, address: String) -> Unit,
) {
    val effectiveAddress = profile?.participant_addresses ?: head.address
    val recipients = ConversationAddressPolicy.recipients(effectiveAddress)
    val participantContacts = recipients.mapNotNull { recipient -> contacts.firstOrNull { it.matches(recipient) } }
    val contact = participantContacts.singleOrNull()
    val isGroup = recipients.size > 1 || head.message_type == "group"
    val displayName = if (isGroup) {
        profile?.title?.takeIf { it.isNotBlank() } ?: recipients.joinToString(", ") { recipient ->
            participantContacts.firstOrNull { it.matches(recipient) }?.displayName ?: recipient
        }
    } else contact?.displayName ?: head.address
    val visibleSenderClass = if (isGroup && participantContacts.size == recipients.size) {
        SenderProvenancePolicy.KNOWN_CONTACT
    } else SenderProvenancePolicy.visibleSenderClass(
        senderClass = head.sender_class,
        isKnownContact = contact != null,
    )
    val name = SenderProvenancePolicy.primaryDisplayName(
        senderClass = visibleSenderClass,
        address = head.address,
        profileName = head.sender_name,
        contactName = displayName,
    )
    val unread = !head.read && head.direction == "inbox"

    Row(
        modifier = Modifier.fillMaxWidth()
            .clickable { onOpenThread(head.thread_id, effectiveAddress) }
            .padding(horizontal = 20.dp, vertical = 13.dp)
            // The visible recipient set can change after a group edit.  The
            // stable thread identity must remain the automation and deep-link
            // boundary, otherwise restart would strand the same conversation.
            .testTag("thread_${head.thread_id}"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ContactIdentityAvatar(
            contact = contact,
            identity = if (isGroup) head.thread_id else (participantContacts.singleOrNull()?.phone ?: head.address),
            group = isGroup,
        )
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = if (unread) FontWeight.Bold else FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    formatThreadTime(head.timestamp),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (unread) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (head.message_type in setOf("push", "group") || isGroup ||
                visibleSenderClass != SenderProvenancePolicy.KNOWN_CONTACT
            ) {
                Spacer(Modifier.height(4.dp))
                SenderBadge(head, visibleSenderClass)
            }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when (head.direction) {
                        "sent" -> "You: ${head.body}"
                        "system" -> head.body
                        else -> head.body
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (unread) MaterialTheme.colorScheme.onSurface
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (unread) {
                    Spacer(Modifier.width(10.dp))
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(9.dp).testTag("unread_dot_${head.address}"),
                    ) {}
                }
            }
        }
    }
}

@Composable
internal fun ConversationAvatar(name: String, senderClass: String = "") {
    val official = senderClass in setOf(
        SenderProvenancePolicy.OFFICIAL,
        SenderProvenancePolicy.VERIFIED_BUSINESS,
    )
    SyntheticIdentityAvatar(identity = name, group = false)
}

@Composable
private fun SenderBadge(head: Message, visibleSenderClass: String) {
    val canonicalClass = SenderProvenancePolicy.normalize(visibleSenderClass).orEmpty()
    val (label, bg, fg) = when (canonicalClass) {
        SenderProvenancePolicy.OFFICIAL -> Triple("Official", Color(0xFFE1EBFF), Color(0xFF2452A4))
        SenderProvenancePolicy.VERIFIED_BUSINESS -> Triple("Verified business", Color(0xFFDDF4E8), Color(0xFF12633F))
        SenderProvenancePolicy.UNVERIFIED -> Triple("Unverified", Color(0xFFFFE9B9), Color(0xFF714900))
        SenderProvenancePolicy.STRANGER -> Triple("Not in contacts", Color(0xFFF0F1F4), Color(0xFF555E6D))
        else -> Triple("", Color.Transparent, Color.Transparent)
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (head.message_type == "group" || ConversationAddressPolicy.isGroup(head.address)) {
            SmallSenderChip("Group", Color(0xFFDDF2E7), Color(0xFF176342), "group_tag_${head.thread_id}")
            Spacer(Modifier.width(5.dp))
        }
        if (head.message_type == "push") {
            SmallSenderChip("Updates", Color(0xFFECE4FF), Color(0xFF61438A), "push_tag_${head.address}")
            Spacer(Modifier.width(5.dp))
        }
        if (label.isNotEmpty()) {
            SmallSenderChip(label, bg, fg, "sender_badge_${canonicalClass}_${head.address}")
        }
    }
}

@Composable
private fun SmallSenderChip(label: String, background: Color, foreground: Color, tag: String) {
    Surface(
        shape = RoundedCornerShape(5.dp),
        color = background,
        modifier = Modifier.testTag(tag),
    ) {
        Text(
            label,
            fontSize = 10.sp,
            color = foreground,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
private fun EmptyInbox() {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 76.dp)
            .testTag("empty_thread_list"),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Surface(shape = CircleShape, color = Color(0xFFE9EBFF), modifier = Modifier.size(72.dp)) {
            Box(contentAlignment = Alignment.Center) {
                Text("…", color = MaterialTheme.colorScheme.primary, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            }
        }
        Spacer(Modifier.height(22.dp))
        Text("No conversations", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(8.dp))
        Text(
            "Messages from people and services appear here.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun EmptySearch(query: String) {
    Column(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 40.dp, vertical = 70.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("No results for “$query”", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text("Try a name, number, or message.", color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun initials(value: String): String = value.trim().split(Regex("\\s+"))
    .filter { it.isNotBlank() }.take(2).joinToString("") { it.take(1).uppercase() }.ifBlank { "?" }

private fun avatarColor(value: String): Color = listOf(
    Color(0xFFD9E6FF),
    Color(0xFFDDF2E7),
    Color(0xFFFFE5C1),
    Color(0xFFE8DFFF),
    Color(0xFFD8EEF2),
)[Math.floorMod(value.hashCode(), 5)].let { base ->
    if (value.contains("Travel", ignoreCase = true) || value.contains("Market", ignoreCase = true)) {
        Color(0xFF315DB4)
    } else base
}

private fun formatThreadTime(timestamp: Long): String {
    val now = Calendar.getInstance()
    val then = Calendar.getInstance().apply { timeInMillis = timestamp }
    return when {
        now.get(Calendar.YEAR) == then.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == then.get(Calendar.DAY_OF_YEAR) ->
            SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timestamp))
        now.get(Calendar.YEAR) == then.get(Calendar.YEAR) ->
            SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(timestamp))
        else -> SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(Date(timestamp))
    }
}
