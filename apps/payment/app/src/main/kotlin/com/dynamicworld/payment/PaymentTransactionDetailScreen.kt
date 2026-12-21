package com.dynamicworld.payment

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun PaymentTransactionDetailScreen(record: PaymentHistoryEntry?, onNavigateBack: () -> Unit) {
    Scaffold(
        modifier = Modifier.testTag("screen_transaction_detail"),
        topBar = { TopAppBar(title = { Text("Transaction details") }, navigationIcon = { IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_transaction_detail_back")) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } }) },
    ) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (record == null) {
                item { Text("Transaction unavailable") }
            } else {
                val checkout = record.checkout
                val payment = record.payment
                val status = payment?.status ?: checkout.status
                item {
                    Surface(color = MaterialTheme.colorScheme.surface, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth().testTag("transaction_summary")) {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(paymentStatusLabel(status), style = MaterialTheme.typography.titleLarge)
                            Text(checkout.merchant, style = MaterialTheme.typography.headlineSmall)
                            Text(formatCurrency(payment?.amount ?: checkout.amount), style = MaterialTheme.typography.displaySmall)
                        }
                    }
                }
                item {
                    Surface(color = MaterialTheme.colorScheme.surface, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth().testTag("transaction_lifecycle")) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Lifecycle", style = MaterialTheme.typography.titleMedium)
                            ReceiptLine("Request", formatTimestamp(checkout.created_at))
                            ReceiptLine("Last update", formatTimestamp(checkout.updated_at))
                            ReceiptLine("Status", paymentStatusLabel(status))
                            checkout.status_reason.takeIf { it.isNotBlank() }?.let { ReceiptLine("Reason", it) }
                        }
                    }
                }
                item {
                    Surface(color = MaterialTheme.colorScheme.surface, shape = MaterialTheme.shapes.large, modifier = Modifier.fillMaxWidth().testTag("transaction_references")) {
                        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("References", style = MaterialTheme.typography.titleMedium)
                            ReceiptLine(referenceLabel(checkout.source_app), publicReference(checkout.source_app, checkout.order_handle))
                            ReceiptLine("Source app", friendlySource(checkout.source_app))
                            payment?.let { ReceiptLine("Transaction", transactionReference(it.payment_id)) }
                            record.method?.let { ReceiptLine("Method", "${it.label.ifBlank { it.type }} •••• ${it.card_last4}") }
                        }
                    }
                }
            }
        }
    }
}
