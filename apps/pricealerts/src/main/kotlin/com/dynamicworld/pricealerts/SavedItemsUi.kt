@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.ui.ExperimentalComposeUiApi::class)
package com.dynamicworld.pricealerts

import com.dynamicworld.search.KeywordSearch

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal

private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
private fun savedMoney(value: Long) = BigDecimal.valueOf(value, 2).toPlainString()
private fun openSpec(offer: JSONObject) = JSONObject().put("offer_id", offer.getString("offer_id"))
    .put("start_date", offer.optString("start_date")).put("quantity", 1).put("guests", 1)

/** One collection page. Reminders live on the saved item they refer to. */
@Composable
fun SavedItemsScreen(source: AlertSource, onBack: () -> Unit, onOpen: (JSONObject) -> Unit,
    artwork: (@Composable (JSONObject) -> Unit)? = null) {
    val context = LocalContext.current
    val service = remember(source) { PriceAlerts(context.applicationContext, source) }
    val scope = rememberCoroutineScope()
    val revision by PriceAlerts.revision.collectAsState()
    var rows by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("all") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var editor by remember { mutableStateOf<JSONObject?>(null) }
    var variants by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var removing by remember { mutableStateOf<JSONObject?>(null) }
    suspend fun refresh() { rows = withContext(Dispatchers.IO) { service.savedItems().getJSONArray("items").objects() } }
    fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true; error = null
        scope.launch {
            try { action(); refresh() } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "Please try again" }
            finally { busy = false }
        }
    }
    LaunchedEffect(revision) { try { refresh() } catch (e: Exception) { error = e.message } }
    BackHandler(enabled = editor == null && variants.isEmpty() && removing == null) { onBack() }
    val filtered = rows.filter { KeywordSearch.matches(query, listOf(it.getString("title"))) && when(filter) {
        "alerts" -> it.getJSONArray("alerts").length() > 0
        "available" -> it.getBoolean("available")
        else -> true
    } }
    Scaffold(containerColor = Color(0xFFF5F6F8), modifier = Modifier.fillMaxSize().systemBarsPadding()
        .semantics { testTagsAsResourceId = true }.testTag("screen_saved_items"), topBar = {
        Surface(color = Color.White) { Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) { Text("Back") }
                Text("My favorites (${rows.size})", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
            }
            OutlinedTextField(query, { query = it }, singleLine = true, placeholder = { Text("Search favorites") },
                shape = RoundedCornerShape(24.dp), modifier = Modifier.fillMaxWidth().testTag("input_search_favorites"))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("all" to "All", "alerts" to "Alerts on", "available" to "Available").forEach { (id, label) ->
                    FilterChip(filter == id, { filter = id }, label = { Text(label) }, modifier = Modifier.testTag("favorites_filter_$id"))
                }
            }
        } }
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            error?.let { item { Text(it, color = MaterialTheme.colorScheme.error) } }
            if (filtered.isEmpty()) item {
                Column(Modifier.fillMaxWidth().padding(24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(if (rows.isEmpty()) "Nothing saved yet" else "No matching favorites", style = MaterialTheme.typography.titleLarge)
                    Text("Save an item from its detail page. You can add a price alert whenever you like.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            items(filtered, key = { it.getString("favorite_id") }) { row ->
                val options = row.getJSONArray("offers").objects()
                val alerts = row.getJSONArray("alerts").objects()
                val first = options.firstOrNull()
                Surface(shape = RoundedCornerShape(16.dp), color = Color.White, modifier = Modifier.fillMaxWidth().testTag("saved_item_${row.getString("favorite_id")}")) {
                    Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Row(Modifier.fillMaxWidth().clickable(enabled = first != null) { first?.let { onOpen(if (alerts.size == 1) alerts[0].getJSONObject("spec") else openSpec(it)) } }, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (first != null) artwork?.let { render -> Box(Modifier.size(96.dp)) { render(first) } }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(row.getString("title"), fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                if (row.optString("subtitle").isNotBlank()) Text(row.getString("subtitle"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                val prices = options.filter { !it.isNull("price_minor") }.map { it.getLong("price_minor") }
                                Text(if (first == null) "No longer available" else if (!row.getBoolean("available")) "Currently unavailable" else
                                    prices.minOrNull()?.let { "${first.getString("currency")} ${savedMoney(it)}${if (options.size > 1) " from" else ""}${if (source.kind == "hotel") " / night" else ""}" } ?: "See current options",
                                    style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
                                if (source.kind == "flight") Text("Base fare · extras excluded", style = MaterialTheme.typography.labelSmall)
                                if (alerts.isEmpty()) Text("Reminder off", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        alerts.forEach { alert ->
                            val spec = alert.getJSONObject("spec")
                            val snap = alert.getJSONObject("snapshot")
                            Divider()
                            if (options.size > 1 || alerts.size > 1) Text(alert.getString("title").removePrefix(row.getString("title")).trim(' ', '·').ifBlank { alert.getString("title") },
                                style = MaterialTheme.typography.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.clickable(enabled = options.any { it.optString("offer_id") == spec.optString("offer_id") }) { onOpen(spec) })
                            if (source.kind != "product" || spec.optInt("quantity", 1) > 1) Text(conditions(source.kind, spec), style = MaterialTheme.typography.bodySmall)
                            Text(conditionLabel(spec), color = MaterialTheme.colorScheme.primary)
                            if (!snap.isNull("price_minor") && (source.kind == "hotel" || spec.optInt("quantity", 1) > 1)) Text("Last checked total: ${spec.getString("currency")} ${savedMoney(snap.getLong("price_minor"))}", style = MaterialTheme.typography.bodySmall)
                            if (alert.optString("notification_status") != "enabled") NotificationSettingsLink()
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                TextButton(enabled = !busy && first != null, onClick = { editor = JSONObject(spec.toString()).put("subscription_id", alert.getString("subscription_id")) }) { Text("Edit reminder") }
                                TextButton(enabled = !busy, modifier = Modifier.testTag("turn_off_${alert.getString("subscription_id")}"), onClick = { work { withContext(Dispatchers.IO) { service.cancel(alert.getString("subscription_id")) } } }) { Text("Turn off") }
                                Spacer(Modifier.weight(1f))
                                if (alert === alerts.last()) TextButton(enabled = !busy, onClick = { removing = row }, modifier = Modifier.testTag("remove_saved_${row.getString("favorite_id")}")) { Text("Remove") }
                            }
                        }
                        if (alerts.isEmpty()) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            TextButton(enabled = !busy && first != null, modifier = Modifier.weight(1f).testTag("saved_item_alert_${row.getString("favorite_id")}"), onClick = {
                                when {
                                    alerts.size == 1 -> editor = JSONObject(alerts[0].getJSONObject("spec").toString()).put("subscription_id", alerts[0].getString("subscription_id"))
                                    source.kind == "hotel" -> first?.let { onOpen(openSpec(it).put("configure_price_alert", true)) }
                                    options.size > 1 -> variants = options
                                    else -> first?.let { editor = openSpec(it) }
                                }
                            }) { Text(if (alerts.isEmpty()) { if (source.kind == "hotel") "Set dates & price alert" else "Price drop alert" } else "Reminder settings") }
                            TextButton(enabled = !busy, onClick = { removing = row }, modifier = Modifier.testTag("remove_saved_${row.getString("favorite_id")}")) { Text("Remove") }
                        }
                    }
                }
            }
        }
    }
    editor?.let { spec -> PriceAlertsMenu(source, true, { editor = null }, initialSpec = spec, onOpen = onOpen) }
    if (variants.isNotEmpty()) AlertDialog(onDismissRequest = { variants = emptyList() }, title = { Text("Choose a variant") },
        text = { LazyColumn { items(variants) { offer -> TextButton(onClick = { editor = openSpec(offer); variants = emptyList() }) { Text(offer.getString("title")) } } } },
        confirmButton = {}, dismissButton = { TextButton(onClick = { variants = emptyList() }) { Text("Cancel") } })
    removing?.let { row -> RemoveSavedDialog(row.getJSONArray("alerts").length() > 0, onDismiss = { removing = null }, onRemove = {
        removing = null; work { withContext(Dispatchers.IO) { service.setSavedItem(row.getString("favorite_id"), false) } }
    }) }
}

@Composable
fun RemoveSavedDialog(hasAlerts: Boolean, onDismiss: () -> Unit, onRemove: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Remove favorite?") },
        text = { Text(if (hasAlerts) "This also turns off its price reminders. To keep the item, use Turn off reminder instead." else "Remove this item from your favorites?") },
        confirmButton = { TextButton(onClick = onRemove) { Text("Remove favorite") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Keep favorite") } })
}

@Composable
fun FavoritesAccountEntry(onClick: () -> Unit) {
    Surface(Modifier.fillMaxWidth().clickable(onClick = onClick).testTag("account_favorites"), shape = RoundedCornerShape(16.dp), color = Color.White) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("My favorites", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text("Saved items and price reminders", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Detail hearts and the collection page use the same removal semantics. */
@Composable
fun rememberFavoriteActions(source: AlertSource): (String, Boolean) -> Unit {
    val context = LocalContext.current
    val service = remember(source) { PriceAlerts(context.applicationContext, source) }
    val scope = rememberCoroutineScope()
    var removing by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            try { withContext(Dispatchers.IO) { action() } }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { android.widget.Toast.makeText(context, e.message ?: "Please try again", android.widget.Toast.LENGTH_LONG).show() }
            finally { busy = false }
        }
    }
    LaunchedEffect(source) { work { service.savedItems() } }
    removing?.let { key -> RemoveSavedDialog(true, { removing = null }, {
        removing = null; work { service.setSavedItem(key, false) }
    }) }
    return { key, currentlySaved -> work {
        if (!currentlySaved) service.setSavedItem(key, true)
        else {
            val row = service.savedItems().getJSONArray("items").objects().firstOrNull { it.getString("favorite_id") == key }
            if ((row?.getJSONArray("alerts")?.length() ?: 0) > 0) withContext(Dispatchers.Main) { removing = key }
            else service.setSavedItem(key, false)
        }
    } }
}
