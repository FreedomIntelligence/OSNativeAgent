package com.dynamicworld.sms.ui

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.BrokenImage
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Link
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dynamicworld.sms.contacts.SystemContact
import com.dynamicworld.sms.database.entities.Message
import java.text.DateFormat
import java.util.Date

private enum class ContentFilter(val label: String) { MEDIA("Media"), LINKS("Links"), FILES("Files") }
private enum class SharedContentType { MEDIA, LINK, FILE }
private data class SharedContentItem(
    val message: Message,
    val type: SharedContentType,
    val title: String,
    val subtitle: String,
    val unavailable: Boolean,
)

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun SharedContentScreen(
    address: String,
    messages: List<Message>,
    contact: SystemContact?,
    participantContacts: List<SystemContact> = emptyList(),
    onNavigateBack: () -> Unit,
    onOpenSourceMessage: (String) -> Unit,
) {
    var selectedFilter by remember { mutableStateOf(ContentFilter.MEDIA) }
    val identity = if (participantContacts.size > 1) participantContacts.joinToString(", ") { it.displayName } else contact?.displayName ?: address
    // Derived directly from the Room-backed message stream: injections, send and retry read back here.
    val allItems = remember(messages) { messages.mapNotNull(::sharedContentItem).sortedByDescending { it.message.timestamp } }
    val selectedItems = allItems.filter {
        when (selectedFilter) {
            ContentFilter.MEDIA -> it.type == SharedContentType.MEDIA
            ContentFilter.LINKS -> it.type == SharedContentType.LINK
            ContentFilter.FILES -> it.type == SharedContentType.FILE
        }
    }
    Scaffold(
        modifier = Modifier.testTag("screen_shared_content"),
        topBar = {
            TopAppBar(
                title = { Column { Text("Shared content", maxLines = 1, overflow = TextOverflow.Ellipsis); Text(identity, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
                navigationIcon = { IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_shared_content_back")) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ContentFilter.entries.forEach { filter ->
                    FilterChip(
                        selected = selectedFilter == filter,
                        onClick = { selectedFilter = filter },
                        label = { Text(filter.label) },
                        modifier = Modifier.testTag("shared_content_filter_${filter.name.lowercase()}"),
                    )
                }
            }
            Text("${selectedItems.size} item${if (selectedItems.size == 1) "" else "s"}", Modifier.padding(horizontal = 18.dp, vertical = 2.dp), style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (selectedItems.isEmpty()) EmptySharedContent(selectedFilter)
            else if (selectedFilter == ContentFilter.MEDIA) {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(3), modifier = Modifier.fillMaxSize().testTag("shared_media_grid"), contentPadding = PaddingValues(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
                ) { items(selectedItems, key = { it.message.message_id }) { item -> MediaCell(item) { onOpenSourceMessage(item.message.message_id) } } }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize().testTag(if (selectedFilter == ContentFilter.LINKS) "shared_links_list" else "shared_files_list"), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp),
                ) { items(selectedItems.size, key = { selectedItems[it].message.message_id }) { index -> SharedContentRow(selectedItems[index]) { onOpenSourceMessage(selectedItems[index].message.message_id) } } }
            }
        }
    }
}

@Composable
private fun EmptySharedContent(filter: ContentFilter) {
    Box(Modifier.fillMaxSize().testTag("shared_content_empty"), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
            Icon(Icons.Default.AttachFile, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(36.dp))
            Spacer(Modifier.height(12.dp)); Text("No ${filter.label.lowercase()} yet", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold); Text("Shared items from this conversation will appear here.", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun MediaCell(item: SharedContentItem, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = RoundedCornerShape(14.dp), modifier = Modifier.testTag("shared_media_${item.message.message_id}")) {
        Column {
            Box(Modifier.fillMaxWidth().height(112.dp), contentAlignment = Alignment.Center) {
                SyntheticAttachmentPreview(
                    item.message.attachment_file_id,
                    item.title,
                    item.unavailable,
                    Modifier.fillMaxSize(),
                )
                if (item.unavailable) {
                    Icon(Icons.Default.BrokenImage, contentDescription = item.title, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(34.dp))
                }
            }
            Text(item.title, Modifier.padding(8.dp), maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun SharedContentRow(item: SharedContentItem, onClick: () -> Unit) {
    Surface(onClick = onClick, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth().testTag("shared_content_${item.message.message_id}")) {
        Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(46.dp).background(MaterialTheme.colorScheme.secondaryContainer, RoundedCornerShape(13.dp)), contentAlignment = Alignment.Center) { Icon(contentIcon(item), contentDescription = null, tint = MaterialTheme.colorScheme.primary) }
            Spacer(Modifier.size(12.dp)); Column(Modifier.weight(1f)) { Text(item.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis); Text(item.subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis) }
        }
    }
}

private fun contentIcon(item: SharedContentItem): ImageVector = when (item.type) { SharedContentType.LINK -> Icons.Default.Link; SharedContentType.FILE -> Icons.Default.InsertDriveFile; SharedContentType.MEDIA -> Icons.Default.Image }
private fun sharedContentItem(message: Message): SharedContentItem? {
    val link = URL_PATTERN.find(message.body)?.value
    val fileName = message.attachment_name.trim()
    if (link == null && fileName.isBlank()) return null
    val type = when { fileName.isNotBlank() && isMediaFile(fileName) -> SharedContentType.MEDIA; link != null -> SharedContentType.LINK; else -> SharedContentType.FILE }
    val title = when (type) { SharedContentType.MEDIA, SharedContentType.FILE -> fileName; SharedContentType.LINK -> link.orEmpty().removePrefix("https://").removePrefix("http://") }
    val sender = message.sender_name.ifBlank { if (message.direction == "sent") "You" else message.address }
    val date = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(message.timestamp))
    val source = "$sender · $date"
    val unavailable = type != SharedContentType.LINK && message.attachment_file_id.isBlank()
    return SharedContentItem(message, type, title.ifBlank { "Shared item" }, if (unavailable) "$source · unavailable" else source, unavailable)
}
private fun isMediaFile(name: String): Boolean = name.substringAfterLast('.', "").lowercase() in setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "mp4", "mov", "m4v", "webm")
private val URL_PATTERN = Regex("https?://[^\\s]+", RegexOption.IGNORE_CASE)
