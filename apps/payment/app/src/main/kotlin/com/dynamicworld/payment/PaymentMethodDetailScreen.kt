package com.dynamicworld.payment

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CreditCard
import androidx.compose.material.icons.filled.Security
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.payment.database.entities.PaymentMethod

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun PaymentMethodDetailScreen(
    method: PaymentMethod?,
    onNavigateBack: () -> Unit,
    onSetDefault: (String, (Boolean, String) -> Unit) -> Unit,
) {
    var mutationInFlight by remember(method?.method_id, method?.version) { mutableStateOf(false) }
    var mutationError by remember(method?.method_id, method?.version) { mutableStateOf<String?>(null) }
    Scaffold(
        modifier = Modifier.testTag("screen_payment_method_detail"),
        topBar = { TopAppBar(title = { Text("Payment method") }, navigationIcon = { IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_payment_method_back")) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back") } }) },
    ) { padding ->
        if (method == null) {
            Column(Modifier.fillMaxSize().padding(padding).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) { Text("Payment method unavailable"); TextButton(onClick = onNavigateBack) { Text("Back") } }
        } else {
            Column(Modifier.fillMaxSize().padding(padding).padding(18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Surface(shape = RoundedCornerShape(24.dp), color = Color(0xFF163C32), modifier = Modifier.fillMaxWidth().testTag("payment_method_credential")) {
                    Column(Modifier.padding(22.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Default.CreditCard, contentDescription = null, tint = Color.White, modifier = Modifier.size(32.dp)); Spacer(Modifier.width(12.dp)); Text(method.type.uppercase(), color = Color.White, fontWeight = FontWeight.Bold) }
                        Text(method.label.ifBlank { "Payment method" }, color = Color.White, style = MaterialTheme.typography.titleLarge)
                        Text("••••  ••••  ••••  ${method.card_last4}", color = Color.White, style = MaterialTheme.typography.headlineSmall, letterSpacing = 1.2.sp)
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { Column(Modifier.weight(1f)) { Text("Default credential", fontWeight = FontWeight.SemiBold); Text("Used when a checkout does not select another method", color = MaterialTheme.colorScheme.onSurfaceVariant) }; WorldStatusPill(if (method.is_default) "Default" else "Available", if (method.is_default) WorldStatusTone.SUCCESS else WorldStatusTone.NEUTRAL) }
                Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth().testTag("payment_method_security")) { Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Default.Security, contentDescription = null); Spacer(Modifier.width(10.dp)); Column { Text("Protected by Android device security", fontWeight = FontWeight.SemiBold); Text("Full card number is never exposed in this world.", color = MaterialTheme.colorScheme.onSurfaceVariant) } } }
                mutationError?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("payment_method_error"))
                }
                if (!method.is_default) Button(
                    enabled = !mutationInFlight,
                    onClick = {
                        mutationInFlight = true
                        mutationError = null
                        onSetDefault(method.method_id) { successful, message ->
                            mutationInFlight = false
                            if (!successful) mutationError = message
                        }
                    },
                    modifier = Modifier.fillMaxWidth().testTag("btn_payment_method_set_default"),
                ) { Text(if (mutationInFlight) "Updating…" else "Set as default") }
            }
        }
    }
}
