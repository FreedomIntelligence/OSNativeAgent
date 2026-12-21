@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.dynamicworld.pricealerts

import com.dynamicworld.search.KeywordSearch

import androidx.activity.compose.BackHandler
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.platform.testTag
import android.app.Activity
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.math.BigDecimal

/** A product price reminder; GUI and AppFunctions use the same durable records. */
@Composable
fun PriceAlertsMenu(source: AlertSource, requestedOpen: Boolean, onDismiss: () -> Unit,
                    initialSpec: JSONObject? = null, artwork: (@Composable (JSONObject) -> Unit)? = null, onOpen: (JSONObject) -> Unit) {
    val context = LocalContext.current
    val service = remember(source) { PriceAlerts(context.applicationContext, source) }
    val scope = rememberCoroutineScope()
    var rows by remember { mutableStateOf<List<JSONObject>>(emptyList()) }
    var offers by remember { mutableStateOf<List<AlertOffer>>(emptyList()) }
    var selected by remember { mutableStateOf<AlertOffer?>(null) }
    var spec by remember { mutableStateOf(JSONObject()) }
    var editingId by remember { mutableStateOf<String?>(null) }
    var selecting by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    var current by remember { mutableStateOf<OfferSnapshot?>(null) }
    var target by remember { mutableStateOf("") }
    var mode by remember { mutableStateOf("below_price") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    fun work(action: suspend () -> Unit) {
        if (busy) return
        busy = true; error = null
        scope.launch {
            try { action() } catch (e: CancellationException) { throw e }
            catch (e: Exception) { error = e.message ?: "Please try again" }
            finally { busy = false }
        }
    }
    suspend fun refresh() {
        val result = withContext(Dispatchers.IO) { service.list().getJSONArray("items") }
        rows = (0 until result.length()).map { result.getJSONObject(it) }
        offers = withContext(Dispatchers.IO) { source.offers() }
    }
    suspend fun choose(input: JSONObject, row: JSONObject? = null) {
        current = null; target = ""
        spec = JSONObject(input.toString())
        selected = offers.firstOrNull { it.id == spec.optString("offer_id") }
        check(selected != null) { "This offer is no longer available" }
        spec.put("currency", selected!!.currency)
        selecting = false; saved = false; editingId = row?.getString("subscription_id")
        mode = row?.getJSONObject("spec")?.optString("mode") ?: "below_price"
        current = withContext(Dispatchers.IO) { source.snapshot(spec) }
        target = if (row != null && !spec.isNull("maximum_price_minor")) money(spec.getLong("maximum_price_minor"))
            else current?.priceMinor?.let { money((it * 0.9).toLong().coerceAtLeast(1)) }.orEmpty()
    }
    val launchSpec = (context as? Activity)?.intent?.getStringExtra("price_alert_spec")
    LaunchedEffect(launchSpec) {
        if (launchSpec != null) {
            (context as? Activity)?.intent?.removeExtra("price_alert_spec")
            onOpen(JSONObject(launchSpec))
        }
    }
    LaunchedEffect(requestedOpen) {
        if (requestedOpen) {
            selected = null; selecting = false; saved = false; search = ""; current = null
            work {
                refresh()
                initialSpec?.let { input ->
                    val existing = rows.firstOrNull { row ->
                        val stored = row.getJSONObject("spec")
                        listOf("offer_id", "start_date", "end_date").all { stored.optString(it) == input.optString(it) } &&
                            stored.optInt("quantity", 1) == input.optInt("quantity", 1) && stored.optInt("guests", 1) == input.optInt("guests", 1) &&
                            (!input.has("subscription_id") || row.getString("subscription_id") == input.getString("subscription_id"))
                    }
                    choose(existing?.getJSONObject("spec") ?: input, existing)
                }
            }
        }
    }
    if (!requestedOpen) return
    val fullPage = initialSpec == null
    BackHandler(enabled = fullPage) {
        if (!busy) {
            if (selected != null || selecting) { selected = null; selecting = false } else onDismiss()
        }
    }
    val content: @Composable () -> Unit = {
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(24.dp).navigationBarsPadding(), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(if (selected == null) "My price alerts" else "Price drop alert", Modifier.weight(1f), style = MaterialTheme.typography.headlineSmall)
                        TextButton(enabled = !busy, onClick = { if (initialSpec == null && (selected != null || selecting)) { selected = null; selecting = false } else onDismiss() }) { Text(if (initialSpec == null) "Back" else "Close") }
                    }
                    if (busy) Text("Loading…")
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    if (saved) Text("Saved to favorites · ${conditionLabel(spec)}.", color = MaterialTheme.colorScheme.primary)
                    val offer = selected
                    if (offer != null) {
                        Text(offer.title, style = MaterialTheme.typography.titleMedium)
                        Text(conditions(source.kind, spec), style = MaterialTheme.typography.bodyMedium)
                        Text("Current price", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(current?.priceMinor?.let { "${offer.currency} ${money(it)}" } ?: "Unavailable", style = MaterialTheme.typography.headlineLarge)
                        if (current?.available == false) Text("Currently unavailable. We'll remind you only when it is available below your target.")
                        // Preserve existing non-price AppFunction alerts without silently changing their condition.
                        if (mode != "below_price") Text("Existing condition: ${conditionLabel(spec)}", style = MaterialTheme.typography.bodySmall)
                        if (mode != "any_change") {
                            OutlinedTextField(target, { target = it; saved = false }, enabled = !busy, modifier = Modifier.fillMaxWidth(),
                                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), label = { Text("Target price · ${offer.currency}") })
                            Text(if (mode == "at_or_below_price") "Notify me at or below this total." else "Notify me when the total falls below this price.", style = MaterialTheme.typography.bodySmall)
                        }
                        Button(enabled = !busy && !saved, modifier = Modifier.fillMaxWidth(), onClick = { work {
                            val input = JSONObject(spec.toString()).put("currency", offer.currency).put("mode", mode)
                            if (mode != "any_change") input.put("maximum_price_minor", target.toBigDecimal().movePointRight(2).longValueExact())
                            val row = withContext(Dispatchers.IO) { service.subscribe(input) }
                            val newId = row.getString("subscription_id")
                            editingId?.takeIf { it != newId }?.let { old -> withContext(Dispatchers.IO) { service.cancel(old) } }
                            editingId = newId; spec = row.getJSONObject("spec"); saved = true; refresh()
                        } }) { Text(if (saved) "Alert on" else if (editingId == null) "Remind me" else "Save changes") }
                        if (editingId != null) TextButton(enabled = !busy, onClick = { work {
                            withContext(Dispatchers.IO) { service.cancel(editingId!!) }; selected = null; saved = false; refresh()
                            if (initialSpec != null) onDismiss()
                        } }) { Text("Turn off reminder · keep favorite") }
                        val status = rows.firstOrNull { it.optString("subscription_id") == editingId }?.optString("notification_status")
                        if (status != null && status != "enabled") NotificationSettingsLink()
                    } else if (selecting) {
                        OutlinedTextField(search, { search = it }, label = { Text("Find an item") }, modifier = Modifier.fillMaxWidth())
                        Text("Open an item to set a price alert for your selected options.", style = MaterialTheme.typography.bodySmall)
                        offers.filter { KeywordSearch.matches(search, listOf(it.title, it.id)) }.forEach { item ->
                            TextButton(enabled = !busy, onClick = {
                                // Use the normal detail page to select hotel dates, rooms or product variants.
                                val input = JSONObject().put("offer_id", item.id).put("start_date", item.startDate).put("quantity", 1).put("guests", 1)
                                if (source.kind == "hotel") {
                                    input.put("start_date", "").put("end_date", "")
                                }
                                onDismiss(); onOpen(input)
                            }) { Text(item.title) }
                        }
                    } else {
                        if (rows.isEmpty()) {
                            Text("No price alerts yet", style = MaterialTheme.typography.titleLarge)
                            Text("Open a ${when (source.kind) { "hotel" -> "room"; "flight" -> "flight"; else -> "product" }} and tap Price drop alert to get started.")
                        } else Text("${rows.size} active reminders", style = MaterialTheme.typography.labelLarge)
                        rows.forEach { row ->
                            val value = row.getJSONObject("spec")
                            val snapshot = row.getJSONObject("snapshot")
                            Card(Modifier.fillMaxWidth().clickable(enabled = !busy) { onDismiss(); onOpen(value) }) {
                                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                        artwork?.let { render -> Box(Modifier.size(80.dp)) { render(value) } }
                                        Text(row.getString("title"), style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                                    }
                                    Text(conditions(source.kind, value), style = MaterialTheme.typography.bodySmall)
                                    Text(if (snapshot.isNull("price_minor")) "Unavailable" else "${value.getString("currency")} ${money(snapshot.getLong("price_minor"))}", style = MaterialTheme.typography.headlineSmall)
                                    if (!snapshot.getBoolean("available")) Text(when (source.kind) { "hotel" -> "Sold out for these dates"; "flight" -> "Currently unavailable"; else -> "Out of stock" })
                                    Text(conditionLabel(value), color = MaterialTheme.colorScheme.primary)
                                    if (!value.isNull("maximum_price_minor") && !snapshot.isNull("price_minor") && snapshot.getBoolean("available")) {
                                        val difference = value.getLong("maximum_price_minor") - snapshot.getLong("price_minor")
                                        if (difference > 0) Text("${value.getString("currency")} ${money(difference)} below your target", color = MaterialTheme.colorScheme.primary)
                                    }
                                    Text("Last checked price", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (row.has("evaluation_error")) Text("Price update unavailable. Please try again later.", color = MaterialTheme.colorScheme.error)
                                    if (row.optString("notification_status") != "enabled") NotificationSettingsLink()
                                    Row {
                                        TextButton(enabled = !busy, onClick = { work { choose(value, row) } }) { Text("Edit alert") }
                                        TextButton(enabled = !busy, onClick = { work { withContext(Dispatchers.IO) { service.cancel(row.getString("subscription_id")) }; refresh() } }) { Text("Cancel alert") }
                                    }
                                }
                            }
                        }
                        TextButton(enabled = !busy, onClick = { selecting = true }) { Text("Find an item") }
                    }
                }
    }
    if (fullPage) {
        Surface(Modifier.fillMaxSize().zIndex(100f).systemBarsPadding()
            .semantics { testTagsAsResourceId = true }.testTag("screen_price_alerts"), color = MaterialTheme.colorScheme.background) {
            content()
        }
    } else {
        Dialog(onDismissRequest = { if (!busy) onDismiss() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
            Box(Modifier.fillMaxSize().imePadding(), contentAlignment = Alignment.BottomCenter) {
                Surface(Modifier.fillMaxWidth().heightIn(max = 720.dp), shape = androidx.compose.foundation.shape.RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) { content() }
            }
        }
    }
}

private fun money(value: Long) = BigDecimal.valueOf(value, 2).toPlainString()
internal fun conditions(kind: String, spec: JSONObject): String {
    val quantity = spec.optInt("quantity", 1)
    return when (kind) {
        "hotel" -> "${spec.optString("start_date")} → ${spec.optString("end_date")} · $quantity room(s) · ${spec.optInt("guests", 1)} guest(s)"
        "flight" -> "${spec.optString("start_date")} · $quantity traveler(s)"
        else -> "$quantity ${if (quantity == 1) "item" else "items"} · delivery excluded"
    }
}
internal fun conditionLabel(spec: JSONObject) = when (spec.getString("mode")) {
    "any_change" -> "Changes alert on"
    "at_or_below_price" -> "Alert at or below ${spec.getString("currency")} ${money(spec.getLong("maximum_price_minor"))}"
    else -> "Alert below ${spec.getString("currency")} ${money(spec.getLong("maximum_price_minor"))}"
}
@Composable internal fun NotificationSettingsLink() {
    val context = LocalContext.current
    Text("Enable notifications to receive your price alert.", style = MaterialTheme.typography.bodySmall)
    TextButton(onClick = { context.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)) }) { Text("Notification settings") }
}
