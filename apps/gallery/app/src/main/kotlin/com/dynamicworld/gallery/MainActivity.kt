@file:OptIn(
    androidx.compose.material3.ExperimentalMaterial3Api::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.ui.ExperimentalComposeUiApi::class,
)

package com.dynamicworld.gallery

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Badge
import androidx.compose.material.icons.filled.BeachAccess
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Photo
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldAppKind
import com.dynamicworld.designsystem.WorldTheme
import com.dynamicworld.gallery.database.GalleryDatabase
import com.dynamicworld.gallery.database.GalleryItem
import com.dynamicworld.gallery.domain.GalleryDomainService
import java.text.DateFormat
import java.util.Date

class MainActivity : ComponentActivity() {
    private var requestedHandle by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedHandle = intent.getStringExtra(EXTRA_GALLERY_HANDLE)
        setContent {
            WorldTheme(WorldAppKind.PRODUCTIVITY) { GalleryApp(requestedHandle) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        requestedHandle = intent.getStringExtra(EXTRA_GALLERY_HANDLE)
    }

    companion object {
        const val EXTRA_GALLERY_HANDLE = "gallery_handle"
    }
}

@Composable
private fun GalleryApp(requestedHandle: String?) {
    val context = LocalContext.current
    val database = remember { GalleryDatabase.get(context) }
    val domain = remember { GalleryDomainService(context, database) }
    val allItems by database.gallery().observeVisible().collectAsState(initial = emptyList())
    var query by remember { mutableStateOf("") }
    var selectedHandle by remember { mutableStateOf<String?>(requestedHandle) }
    LaunchedEffect(Unit) { domain.ensureSeeded() }
    LaunchedEffect(requestedHandle) { if (requestedHandle != null) selectedHandle = requestedHandle }
    val selected = allItems.firstOrNull { it.opaque_handle == selectedHandle }

    if (selected != null) {
        GalleryDetail(selected) { selectedHandle = null }
        return
    }
    val tokens = query.trim().lowercase().split(Regex("\\s+")).filter(String::isNotBlank)
    val filtered = allItems.filter { item ->
        tokens.isEmpty() || tokens.all { token ->
            listOf(item.masked_title, item.display_name, item.album, item.semantic_tags, item.document_type)
                .any { it.lowercase().contains(token) } ||
                (token in setOf("身份证", "identity", "id") && item.document_type.startsWith("identity_card"))
        }
    }
    Scaffold(
        modifier = Modifier.semantics { testTagsAsResourceId = true },
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Mosaic", fontWeight = FontWeight.Bold)
                        Text("Private, searchable memories", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp)) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it.take(160) },
                modifier = Modifier.fillMaxWidth().testTag("gallery_search"),
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                placeholder = { Text("Search people, places, documents…") },
                singleLine = true,
                shape = RoundedCornerShape(24.dp),
            )
            Row(
                Modifier.fillMaxWidth().padding(vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(if (query.isBlank()) "Recent" else "${filtered.size} matches", fontWeight = FontWeight.SemiBold)
                Text("On-device index", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelMedium)
            }
            LazyVerticalGrid(
                columns = GridCells.Fixed(2),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(filtered, key = GalleryItem::opaque_handle) { item ->
                    GalleryCard(item) { selectedHandle = item.opaque_handle }
                }
            }
        }
    }
}

@Composable
private fun GalleryCard(item: GalleryItem, onOpen: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onOpen).testTag("gallery_item_${item.media_id}"),
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
    ) {
        GalleryArtwork(item, Modifier.fillMaxWidth().height(150.dp))
        Column(Modifier.padding(12.dp)) {
            Text(
                if (item.sensitive) item.masked_title else item.display_name,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                fontWeight = FontWeight.SemiBold,
            )
            Text(item.album, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun GalleryArtwork(item: GalleryItem, modifier: Modifier = Modifier) {
    val (colors, icon) = artwork(item)
    Box(
        modifier.background(Brush.linearGradient(colors)),
        contentAlignment = Alignment.Center,
    ) {
        if (item.sensitive) {
            Surface(shape = RoundedCornerShape(14.dp), color = Color.White.copy(alpha = 0.92f)) {
                Column(
                    Modifier.padding(horizontal = 20.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Icon(icon, contentDescription = null, tint = Color(0xFF315B8A), modifier = Modifier.size(38.dp))
                    Spacer(Modifier.height(8.dp))
                    Box(Modifier.fillMaxWidth().height(7.dp).background(Color(0xFFD5DFEA), RoundedCornerShape(5.dp)))
                    Spacer(Modifier.height(6.dp))
                    Box(Modifier.fillMaxWidth(0.65f).height(7.dp).background(Color(0xFFE3E9F0), RoundedCornerShape(5.dp)))
                    Spacer(Modifier.height(10.dp))
                    Icon(Icons.Default.Lock, contentDescription = "Sensitive item", tint = Color(0xFF825500), modifier = Modifier.size(18.dp))
                }
            }
        } else {
            Icon(icon, contentDescription = null, tint = Color.White.copy(alpha = 0.94f), modifier = Modifier.size(58.dp))
        }
    }
}

@Composable
private fun GalleryDetail(item: GalleryItem, onBack: () -> Unit) {
    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = { Text(if (item.sensitive) "Sensitive document" else item.display_name) },
                navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.Default.ArrowBack, "Back") } },
            )
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(20.dp)) {
            GalleryArtwork(item, Modifier.fillMaxWidth().height(330.dp))
            Spacer(Modifier.height(22.dp))
            Text(if (item.sensitive) item.masked_title else item.display_name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text("${item.album} · ${DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(item.captured_at))}")
            Spacer(Modifier.height(20.dp))
            if (item.sensitive) {
                Surface(color = MaterialTheme.colorScheme.tertiaryContainer, shape = RoundedCornerShape(14.dp)) {
                    Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Lock, contentDescription = null)
                        Text(
                            "This item stays inside Gallery. OS-native search receives only its opaque handle and masked metadata.",
                            Modifier.padding(start = 12.dp),
                        )
                    }
                }
            }
        }
    }
}

private fun artwork(item: GalleryItem): Pair<List<Color>, ImageVector> = when {
    item.document_type.startsWith("identity_card") -> listOf(Color(0xFF9CC6E8), Color(0xFF345B89)) to Icons.Default.Badge
    item.document_type == "passport" -> listOf(Color(0xFF9A5365), Color(0xFF4A1E2D)) to Icons.Default.Badge
    item.document_type == "receipt" -> listOf(Color(0xFF8AB4A5), Color(0xFF356859)) to Icons.Default.ReceiptLong
    item.album == "Shanghai" -> listOf(Color(0xFFF5A46F), Color(0xFF614A84)) to Icons.Default.BeachAccess
    else -> listOf(Color(0xFF74A7D9), Color(0xFF446B9E)) to Icons.Default.Photo
}
