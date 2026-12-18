package com.dynamicworld.email

import android.Manifest
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MailOutline
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldAppKind
import com.dynamicworld.designsystem.WorldEmptyState
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldTheme
import com.dynamicworld.email.domain.EmailRepository
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

class MainActivity : ComponentActivity() {
    private var incomingMessageId by mutableStateOf<String?>(null)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        incomingMessageId = intent.getStringExtra("messageId")
        setContent { WorldTheme(WorldAppKind.PRODUCTIVITY) { EmailScreen(incomingMessageId) } }
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); setIntent(intent); incomingMessageId = intent.getStringExtra("messageId") }
}

private fun JSONArray.objects(): List<JSONObject> = (0 until length()).map { getJSONObject(it) }
private fun JSONObject.arrayText(name: String): String = (optJSONArray(name) ?: JSONArray()).let { value ->
    (0 until value.length()).joinToString(", ") { value.optString(it) }
}
private fun recipients(value: String): JSONArray = JSONArray(value.split(',', ';', '\n').map(String::trim).filter(String::isNotBlank))
private fun checked(value: JSONObject): JSONObject {
    if (value.has("error") || !value.optBoolean("ok", true)) throw IllegalArgumentException(value.optJSONObject("error")?.optString("message") ?: "Operation failed")
    return value
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EmailScreen(initialMessageId: String?) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val repository = remember { EmailRepository.get(context) }
    val scope = rememberCoroutineScope()
    // A RESET may reuse revision 1; every Room invalidation must refresh the UI.
    var refreshToken by remember { mutableLongStateOf(0L) }
    LaunchedEffect(repository) { repository.observeRevision().collect { refreshToken++ } }
    var folder by rememberSaveable { mutableStateOf("Inbox") }
    var query by rememberSaveable { mutableStateOf("") }
    var selectedId by rememberSaveable { mutableStateOf(initialMessageId.orEmpty()) }
    var draftId by rememberSaveable { mutableStateOf("") }
    var composing by rememberSaveable { mutableStateOf(false) }
    var to by rememberSaveable { mutableStateOf("") }
    var cc by rememberSaveable { mutableStateOf("") }
    var bcc by rememberSaveable { mutableStateOf("") }
    var subject by rememberSaveable { mutableStateOf("") }
    var body by rememberSaveable { mutableStateOf("") }
    var htmlBody by rememberSaveable { mutableStateOf("") }
    var replyToMessageId by rememberSaveable { mutableStateOf("") }
    var fromAddress by rememberSaveable { mutableStateOf("") }
    var rows by remember { mutableStateOf(emptyList<JSONObject>()) }
    var attachments by remember { mutableStateOf(emptyList<JSONObject>()) }
    var detail by remember { mutableStateOf<JSONObject?>(null) }
    var detailError by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    var nextPage by remember { mutableStateOf("") }
    var loadPage by remember { mutableStateOf("") }
    val snackbar = remember { SnackbarHostState() }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    LaunchedEffect(Unit) { permission.launch(Manifest.permission.POST_NOTIFICATIONS) }

    suspend fun call(function: String, args: JSONObject = JSONObject()): JSONObject = checked(repository.execute(function, args, "gui"))
    fun payload(): JSONObject = JSONObject().put("to", recipients(to)).put("cc", recipients(cc)).put("bcc", recipients(bcc)).put("subject", subject).put("body", body).put("htmlBody", htmlBody).also {
        if (replyToMessageId.isNotBlank()) it.put("replyToMessageId", replyToMessageId)
    }
    suspend fun save(): JSONObject {
        val args = payload()
        val result = if (draftId.isBlank()) call("create_draft", args.put("requestId", UUID.randomUUID().toString()))
            else checked(repository.saveDraftFields(draftId, args, "gui"))
        draftId = result.getString("id")
        fromAddress = result.getJSONObject("message").getString("from")
        attachments = (result.getJSONObject("message").optJSONArray("attachments") ?: JSONArray()).objects()
        return result
    }
    fun action(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch { try { block() } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            notice = failure.message ?: "Unable to complete this action"
        } finally { busy = false } }
    }
    fun close() { action { if (composing) { save(); composing = false; draftId = ""; notice = "Draft saved" } else selectedId = "" } }
    fun openDraft(value: JSONObject) {
        val message = value.getJSONObject("message")
        draftId = value.getString("id"); selectedId = ""; composing = true
        fromAddress = message.getString("from")
        to = message.arrayText("toRecipients"); cc = message.arrayText("ccRecipients"); bcc = message.arrayText("bccRecipients")
        subject = message.optString("subject"); body = message.optString("plaintextBody")
        htmlBody = message.optString("htmlBody"); replyToMessageId = message.optString("replyToMessageId")
        if (body.isBlank() && htmlBody.isNotBlank()) body = android.text.Html.fromHtml(htmlBody, android.text.Html.FROM_HTML_MODE_LEGACY).toString()
        attachments = (message.optJSONArray("attachments") ?: JSONArray()).objects()
    }
    LaunchedEffect(initialMessageId) {
        if (!initialMessageId.isNullOrBlank() && !composing) {
            try {
                call("modify_message", JSONObject().put("messageId", initialMessageId).put("removeLabelIds", JSONArray().put("UNREAD")))
                selectedId = initialMessageId
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                notice = failure.message ?: "Could not open email"
            }
        }
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) action {
            save()
            // Import copies the bytes before the picker task's temporary grant
            // expires; retaining source access after that would be unnecessary.
            checked(repository.importAttachment(draftId, uri))
            notice = "Attachment added"
        }
    }
    LaunchedEffect(notice) { if (notice.isNotEmpty()) { snackbar.showSnackbar(notice); notice = "" } }
    LaunchedEffect(folder, query, refreshToken) { loadPage = ""; rows = emptyList() }
    LaunchedEffect(folder, query, refreshToken, loadPage, composing, selectedId) {
        try {
            if (composing && draftId.isNotBlank()) {
                val currentDraft = checked(repository.getDraftForGui(draftId))
                attachments = currentDraft.getJSONObject("message").optJSONArray("attachments")?.objects() ?: emptyList()
            } else if (selectedId.isNotBlank()) {
                detail = call("get_message", JSONObject().put("messageId", selectedId))
                detailError = ""
            } else {
                val params = JSONObject().put("q", query).put("maxResults", 50)
                if (loadPage.isNotBlank()) params.put("pageToken", loadPage)
                val value = if (folder == "Drafts") call("list_drafts", params) else {
                    if (folder != "All mail") params.put("labelIds", JSONArray().put(when (folder) { "Sent" -> "SENT"; "Trash" -> "TRASH"; else -> "INBOX" }))
                    if (folder == "Trash") params.put("includeSpamTrash", true)
                    call("list_messages", params)
                }
                val listed = value.getJSONArray(if (folder == "Drafts") "drafts" else "messages").objects()
                val incoming = if (folder == "Drafts") listed else listed.map { call("get_message", JSONObject().put("messageId", it.getString("id"))) }
                rows = if (loadPage.isBlank()) incoming else (rows + incoming).distinctBy { it.getString("id") }
                nextPage = value.optString("nextPageToken")
            }
        } catch (failure: Exception) {
            if (failure is CancellationException) throw failure
            if (selectedId.isNotBlank()) { detail = null; detailError = failure.message ?: "This email is no longer available" }
            else if (!composing) rows = emptyList()
            notice = failure.message ?: "Could not load mail"
        }
    }
    BackHandler(composing || selectedId.isNotBlank()) { close() }

    Scaffold(
        topBar = { TopAppBar(title = { Text(if (composing) "Compose" else if (selectedId.isNotBlank()) "Email" else "Email · $folder") },
            navigationIcon = { if (composing || selectedId.isNotBlank()) IconButton(onClick = { close() }, enabled = !busy) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") } }) },
        snackbarHost = { SnackbarHost(snackbar) },
        floatingActionButton = { if (!composing && selectedId.isBlank()) FloatingActionButton(onClick = { action { openDraft(call("create_draft", JSONObject().put("requestId", UUID.randomUUID().toString()))) } }) { Icon(Icons.Default.Edit, "Compose email") } },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            when {
                composing -> LazyColumn(Modifier.fillMaxSize().imePadding(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item { Text("From: $fromAddress", style = MaterialTheme.typography.bodyMedium) }
                    item { OutlinedTextField(to, { to = it }, label = { Text("To") }, modifier = Modifier.fillMaxWidth(), enabled = !busy) }
                    item { OutlinedTextField(cc, { cc = it }, label = { Text("Cc") }, modifier = Modifier.fillMaxWidth(), enabled = !busy) }
                    item { OutlinedTextField(bcc, { bcc = it }, label = { Text("Bcc") }, modifier = Modifier.fillMaxWidth(), enabled = !busy) }
                    item { OutlinedTextField(subject, { subject = it }, label = { Text("Subject") }, modifier = Modifier.fillMaxWidth(), enabled = !busy) }
                    item { OutlinedTextField(body, { body = it; htmlBody = "" }, label = { Text("Message") }, minLines = 6, modifier = Modifier.fillMaxWidth(), enabled = !busy) }
                    item { Text("Attachments (${attachments.size})", style = MaterialTheme.typography.titleMedium) }
                    items(attachments, key = { it.getString("attachmentId") }) { attachment ->
                        AttachmentRow(attachment, onPreview = { context.startActivity(AttachmentPreviewActivity.intent(context, attachment)) },
                            onRemove = { action { save(); call("remove_attachment", JSONObject().put("draftId", draftId).put("attachmentId", attachment.getString("attachmentId"))) } }, enabled = !busy)
                    }
                    item { OutlinedButton(onClick = { picker.launch(arrayOf("image/*", "application/pdf")) }, enabled = !busy) { Icon(Icons.Default.AttachFile, null); Text("Add attachment") } }
                    item { Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(onClick = { action { save(); notice = "Draft saved" } }, enabled = !busy) { Text("Save draft") }
                        Button(onClick = { action { save(); call("send_draft", JSONObject().put("draftId", draftId).put("requestId", UUID.randomUUID().toString())); composing = false; draftId = ""; folder = "Sent"; notice = "Email sent" } }, enabled = !busy) { Text("Send") }
                    } }
                    item { TextButton(onClick = { action { call("delete_draft", JSONObject().put("draftId", draftId)); composing = false; draftId = ""; notice = "Draft deleted" } }, enabled = !busy) { Text("Delete draft") } }
                }
                selectedId.isNotBlank() -> detail?.let { message -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item { Text(message.optString("subject").ifBlank { "(No subject)" }, style = MaterialTheme.typography.headlineMedium) }
                    item { Text("From: ${message.optString("from")}"); Text("To: ${message.arrayText("toRecipients")}"); if (message.arrayText("ccRecipients").isNotBlank()) Text("Cc: ${message.arrayText("ccRecipients")}") }
                    item { WorldStatusPill(message.optString("deliveryStatus").ifBlank { if (message.arrayText("labelIds").contains("SENT")) "Sent" else "Received" }, WorldStatusTone.INFO) }
                    item { Text(message.optString("plaintextBody").ifBlank { android.text.Html.fromHtml(message.optString("htmlBody"), android.text.Html.FROM_HTML_MODE_LEGACY).toString() }, style = MaterialTheme.typography.bodyLarge) }
                    item { OutlinedButton(onClick = { action {
                        val originalSubject = message.optString("subject")
                        val replySubject = if (originalSubject.startsWith("Re:", ignoreCase = true)) originalSubject else "Re: $originalSubject"
                        openDraft(call("create_draft", JSONObject().put("to", JSONArray().put(message.getString("from")))
                            .put("subject", replySubject).put("body", "").put("replyToMessageId", message.getString("id"))
                            .put("requestId", UUID.randomUUID().toString())))
                    } }, enabled = !busy) { Text("Reply") } }
                    if (message.arrayText("labelIds").contains("TRASH")) {
                        item { Text("Restore this email to preview its attachments.", style = MaterialTheme.typography.bodyMedium) }
                        item { Button(onClick = { action { call("modify_message", JSONObject().put("messageId", selectedId).put("removeLabelIds", JSONArray().put("TRASH")).put("addLabelIds", JSONArray().put("INBOX"))); notice = "Restored to Inbox" } }, enabled = !busy) { Text("Restore") } }
                    } else items((message.optJSONArray("attachments") ?: JSONArray()).objects(), key = { it.getString("attachmentId") }) { attachment -> AttachmentRow(attachment, onPreview = { context.startActivity(AttachmentPreviewActivity.intent(context, attachment)) }) }
                    item { Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { action { call("modify_message", JSONObject().put("messageId", selectedId).put("removeLabelIds", JSONArray().put("INBOX"))); selectedId = ""; notice = "Archived" } }, enabled = !busy) { Text("Archive") }
                        OutlinedButton(onClick = { action { call("modify_message", JSONObject().put("messageId", selectedId).put("addLabelIds", JSONArray().put("UNREAD"))); selectedId = ""; notice = "Marked unread" } }, enabled = !busy) { Text("Unread") }
                        TextButton(onClick = { action { call("modify_message", JSONObject().put("messageId", selectedId).put("addLabelIds", JSONArray().put("TRASH")).put("removeLabelIds", JSONArray().put("INBOX"))); selectedId = ""; notice = "Moved to Trash" } }, enabled = !busy) { Text("Trash") }
                    } }
                } } ?: Box(Modifier.padding(24.dp)) { Text(detailError.ifBlank { "Loading email…" }) }
                else -> {
                    ScrollableTabRow(selectedTabIndex = listOf("Inbox", "Sent", "Drafts", "Trash", "All mail").indexOf(folder), edgePadding = 8.dp) {
                        listOf("Inbox", "Sent", "Drafts", "Trash", "All mail").forEach { name -> Tab(selected = folder == name, onClick = { folder = name }, text = { Text(name) }) }
                    }
                    OutlinedTextField(query, { query = it }, singleLine = true, label = { Text("Search mail") }, leadingIcon = { Icon(Icons.Default.Search, null) }, modifier = Modifier.fillMaxWidth().padding(16.dp))
                    if (rows.isEmpty()) WorldEmptyState(if (query.isBlank()) "No mail here" else "No matching mail", "Your current messages appear here.", symbol = "✉")
                    LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(rows, key = { it.getString("id") }) { row ->
                            val message = row.optJSONObject("message") ?: row
                            Card(Modifier.fillMaxWidth().clickable { if (folder == "Drafts") openDraft(row) else action {
                                val full = call("get_message", JSONObject().put("messageId", message.getString("id")))
                                call("modify_message", JSONObject().put("messageId", full.getString("id")).put("removeLabelIds", JSONArray().put("UNREAD")))
                                detail = full; selectedId = full.getString("id")
                            } }) { Column(Modifier.padding(16.dp)) {
                                Text(message.optString("from").ifBlank { "Unknown sender" }, style = MaterialTheme.typography.labelLarge)
                                Text(message.optString("subject").ifBlank { "(No subject)" }, fontWeight = if (message.arrayText("labelIds").contains("UNREAD")) FontWeight.Bold else FontWeight.Normal)
                                Text(message.optString("snippet", message.optString("plaintextBody")), maxLines = 2, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
                                if ((message.optJSONArray("attachments")?.length() ?: 0) > 0) Text("${message.getJSONArray("attachments").length()} attachment(s)", style = MaterialTheme.typography.labelMedium)
                            } }
                        }
                        if (nextPage.isNotBlank()) item { TextButton(onClick = { loadPage = nextPage }) { Text("Load more") } }
                        item { Spacer(Modifier.height(88.dp)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun AttachmentRow(value: JSONObject, onPreview: () -> Unit, onRemove: (() -> Unit)? = null, enabled: Boolean = true) {
    Surface(Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.medium) {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Column(Modifier.weight(1f).clickable(enabled = enabled, onClick = onPreview)) {
                Text(value.optString("filename"), style = MaterialTheme.typography.titleSmall)
                Text("${value.optString("mimeType")} · ${value.optLong("size")} bytes", style = MaterialTheme.typography.bodySmall)
            }
            TextButton(onClick = onPreview, enabled = enabled) { Text("Preview") }
            if (onRemove != null) TextButton(onClick = onRemove, enabled = enabled) { Text("Remove") }
        }
    }
}
