package com.dynamicworld.ticketbooking

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dynamicworld.ticketbooking.database.entities.Trip
import com.dynamicworld.ticketbooking.domain.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal fun fareMoney(minor: Long): String = "$${"%.2f".format(Locale.US, minor / 100.0)}"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun FlightFareOptionsScreen(trip: Trip, now: Long, onBack: () -> Unit, onChoose: (FlightFare) -> Unit,
    onPriceAlerts: () -> Unit, watched: Boolean, onWatch: (Boolean) -> Unit, isSaved: Boolean, onToggleSaved: () -> Unit) {
    val catalog = remember(trip.fare_options_json) { FlightFarePolicy.catalog(trip) }
    val available = trip.seats_left > 0 && TicketWorldPolicy.effectiveDepartAt(trip.depart_ts, trip.delay_min) > now && trip.service_status in setOf("scheduled", "boarding")
    val clock = remember { SimpleDateFormat("HH:mm", Locale.US) }
    val day = remember { SimpleDateFormat("EEE, MMM d", Locale.US) }
    Scaffold(containerColor = Color(0xFFF3F5F9), modifier = Modifier.testTag("ticket_screen_fare_options"), topBar = {
        TopAppBar(title = { Text("${trip.origin} → ${trip.destination}", style = MaterialTheme.typography.titleMedium) },
            navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to results") } },
            actions = { IconButton(onClick = onToggleSaved) { Icon(if (isSaved) Icons.Default.Favorite else Icons.Default.FavoriteBorder, if (isSaved) "Remove saved flight" else "Save flight") }; TextButton(onClick = onPriceAlerts) { Text("Price alert") } })
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item {
                Surface(shape = RoundedCornerShape(18.dp), color = Color.White) {
                    Column(Modifier.fillMaxWidth().padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("${trip.carrier} · ${trip.trip_id} · ${day.format(Date(trip.depart_ts))}", style = MaterialTheme.typography.labelLarge)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(clock.format(Date(TicketWorldPolicy.effectiveDepartAt(trip.depart_ts, trip.delay_min))), style = MaterialTheme.typography.headlineMedium)
                            Text("${trip.duration_min / 60}h ${trip.duration_min % 60}m", modifier = Modifier.align(Alignment.CenterVertically))
                            Text(clock.format(Date(TicketWorldPolicy.effectiveArriveAt(trip.arrive_ts, trip.delay_min))), style = MaterialTheme.typography.headlineMedium)
                        }
                        Text("${trip.terminal.ifBlank { "Departure terminal pending" }} → ${trip.arrival_terminal.ifBlank { "Arrival terminal pending" }}", style = MaterialTheme.typography.bodySmall)
                        Text("${trip.cabin_class.replaceFirstChar { it.titlecase() }} · ${if (trip.stops == 0) "Nonstop" else "${trip.stops} stops"} · ${trip.seats_left} seats left", color = MaterialTheme.colorScheme.primary)
                        TextButton(onClick = { onWatch(!watched) }, contentPadding = PaddingValues(0.dp)) { Text(if (watched) "Flight updates on" else "Get flight updates") }
                    }
                }
            }
            item { Text("Choose your fare", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold) }
            items(catalog?.fares.orEmpty(), key = { it.id }) { fare ->
                Surface(shape = RoundedCornerShape(18.dp), color = Color.White, modifier = Modifier.fillMaxWidth().testTag("fare_option_${fare.id}")) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(fare.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Column {
                                Text(fareMoney(FlightFarePolicy.minor(trip.price) + fare.extraMinor), style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                                Text("per traveler · taxes included", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Button(onClick = { onChoose(fare) }, enabled = available, shape = RoundedCornerShape(12.dp), modifier = Modifier.testTag("choose_fare_${fare.id}")) { Text("Book") }
                        }
                        Text(FlightFarePolicy.baggageRules(fare), color = if (fare.checkedKg > 0) Color(0xFF137856) else MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(FlightFarePolicy.refundRules(fare), style = MaterialTheme.typography.bodyMedium)
                        Text(FlightFarePolicy.changeRules(fare), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Divider()
                        Text("${trip.carrier} · Direct booking", style = MaterialTheme.typography.labelMedium)
                    }
                }
            }
            if (catalog == null) item { Text("Fares are unavailable. Return to search for another flight.") }
            item { Text(if (available) "Extra baggage and optional insurance can be selected on the next page. Nothing is added automatically." else "This flight is no longer available to book.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
internal fun FlightInsuranceOptions(catalog: FlightFareCatalog, selected: String, travelerCount: Int, onSelect: (String) -> Unit) {
    var expanded by remember { mutableStateOf("") }
    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth().testTag("insurance_options")) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("Travel insurance", style = MaterialTheme.typography.titleLarge)
            Text("Optional · applies to all $travelerCount traveler${if (travelerCount == 1) "" else "s"}", style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth().clickable { onSelect("none") }.testTag("insurance_none"), verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected == "none", { onSelect("none") }); Text("No insurance", Modifier.weight(1f)); Text("$0.00")
            }
            catalog.insurance.forEach { plan ->
                Column {
                    Row(Modifier.fillMaxWidth().clickable { onSelect(plan.id) }.testTag("insurance_${plan.id}"), verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(selected == plan.id, { onSelect(plan.id) })
                        Column(Modifier.weight(1f)) { Text(plan.title); Text("${fareMoney(plan.premiumMinor)} / traveler", style = MaterialTheme.typography.bodySmall) }
                        Text("+${fareMoney(plan.premiumMinor * travelerCount)}", fontWeight = FontWeight.SemiBold)
                    }
                    TextButton(onClick = { expanded = if (expanded == plan.id) "" else plan.id }, modifier = Modifier.testTag("insurance_terms_${plan.id}")) { Text(if (expanded == plan.id) "Hide coverage & exclusions" else "Coverage & exclusions") }
                    if (expanded == plan.id) Text(plan.terms, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
