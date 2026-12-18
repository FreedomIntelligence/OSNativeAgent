package com.dynamicworld.sms

import android.Manifest
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.content.pm.PackageManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import android.view.WindowManager
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.dynamicworld.sms.database.SmsDatabase
import com.dynamicworld.sms.ui.ConversationScreen
import com.dynamicworld.sms.ui.ConversationInfoScreen
import com.dynamicworld.sms.ui.NewConversationScreen
import com.dynamicworld.sms.ui.MessagingHomeScreen
import com.dynamicworld.sms.ui.MessagingProfileSettingsScreen
import com.dynamicworld.sms.ui.OutboundMessageResult
import com.dynamicworld.sms.ui.SharedContentScreen
import com.dynamicworld.sms.ui.SmsViewModel
import com.dynamicworld.sms.domain.ConversationAddressPolicy
import com.dynamicworld.designsystem.WorldAppKind
import com.dynamicworld.designsystem.WorldSurfaceCard
import com.dynamicworld.designsystem.WorldTheme
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.size

class MainActivity : ComponentActivity() {
    private var nextComposeRequestId = 0L
    private var composeEnvelope by mutableStateOf<SmsComposeEnvelope?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        requestContactsPermissionsIfNeeded()
        acceptComposeIntent(intent)
        setContent {
            WorldTheme(WorldAppKind.COMMUNICATION) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background
                ) {
                    SmsApp(
                        composeRequest = composeEnvelope?.request,
                        composeRequestId = composeEnvelope?.requestId ?: 0L,
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptComposeIntent(intent)
    }

    private fun acceptComposeIntent(intent: Intent?) {
        val request = SmsComposeRequest.fromIntent(intent) ?: return
        nextComposeRequestId += 1L
        composeEnvelope = SmsComposeEnvelope(nextComposeRequestId, request)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CONTACTS_REQUEST_CODE &&
            grantResults.any { it == PackageManager.PERMISSION_GRANTED }
        ) {
            recreate()
        }
    }

    private fun requestContactsPermissionsIfNeeded() {
        val required = arrayOf(
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.WRITE_CONTACTS,
        ).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (required.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, required.toTypedArray(), CONTACTS_REQUEST_CODE)
        }
    }

    companion object {
        private const val CONTACTS_REQUEST_CODE = 2401
    }
}

internal data class SmsComposeEnvelope(
    val requestId: Long,
    val request: SmsComposeRequest,
)

data class SmsComposeRequest(
    val address: String,
    val body: String,
    val recipientName: String,
    val healthShareReceiptHandle: String,
) {
    companion object {
        fun fromIntent(intent: Intent?): SmsComposeRequest? {
            if (intent?.action != Intent.ACTION_SENDTO) return null
            val uri = intent.data ?: return null
            if (uri.scheme !in setOf("sms", "smsto")) return null
            val address = Uri.decode(uri.schemeSpecificPart.substringBefore('?')).trim()
            if (address.isBlank()) return null
            return SmsComposeRequest(
                address = address,
                body = intent.getStringExtra("sms_body").orEmpty(),
                recipientName = intent.getStringExtra("recipient_name").orEmpty(),
                healthShareReceiptHandle = intent.getStringExtra("health_share_receipt_handle").orEmpty(),
            )
        }
    }
}

@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun SmsApp(
    composeRequest: SmsComposeRequest? = null,
    composeRequestId: Long = 0L,
) {
    val context = LocalContext.current
    val application = context.applicationContext as android.app.Application
    val navController = rememberNavController()
    val database = remember { SmsDatabase.getDatabase(context) }
    val viewModel: SmsViewModel = viewModel(
        factory = object : androidx.lifecycle.ViewModelProvider.Factory {
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                @Suppress("UNCHECKED_CAST")
                return SmsViewModel(application, database) as T
            }
        }
    )
    val systemState by viewModel.systemState.collectAsState()
    val contacts by viewModel.contacts.collectAsState()

    LaunchedEffect(composeRequestId, composeRequest) {
        val request = composeRequest ?: return@LaunchedEffect
        val threadId = viewModel.conversationThreadId(request.address)
        navController.navigate("conversation/${Uri.encode(threadId)}/${Uri.encode(request.address)}") {
            launchSingleTop = true
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        NavHost(
            navController = navController,
            startDestination = "thread_list",
            modifier = Modifier.semantics { testTagsAsResourceId = true }
        ) {
            composable("thread_list") {
                val threadHeads by viewModel.threadHeads.collectAsState()
                val profiles by viewModel.conversationProfiles.collectAsState(initial = emptyList())
                val allMessages by viewModel.allMessages.collectAsState(initial = emptyList())
                MessagingHomeScreen(
                    allMessages = allMessages,
                    threadHeads = threadHeads,
                    contacts = contacts,
                    conversationProfiles = profiles,
                    onOpenThread = { threadId, address ->
                        val tEnc = Uri.encode(threadId)
                        val aEnc = Uri.encode(address)
                        navController.navigate("conversation/$tEnc/$aEnc")
                    },
                    onOpenContact = { address ->
                        val threadId = viewModel.conversationThreadId(address)
                        navController.navigate(
                            "conversation/${Uri.encode(threadId)}/${Uri.encode(address)}"
                        )
                    },
                    onNewConversation = { navController.navigate("new_conversation") },
                    onOpenSettings = { navController.navigate("profile_settings") },
                    onAddContact = viewModel::addContact,
                )
            }

            composable("profile_settings") {
                val messages by viewModel.allMessages.collectAsState(initial = emptyList())
                MessagingProfileSettingsScreen(
                    messageCount = messages.size,
                    onBack = { navController.popBackStack() },
                )
            }

            composable("new_conversation") {
                val recentThreads by viewModel.threadHeads.collectAsState()
                NewConversationScreen(
                    contacts = contacts,
                    recentAddresses = recentThreads.map { it.address },
                    onStartConversation = { recipients ->
                        val address = viewModel.canonicalConversationAddress(recipients)
                        val threadId = viewModel.conversationThreadId(address)
                        navController.navigate(
                            "conversation/${Uri.encode(threadId)}/${Uri.encode(address)}"
                        ) {
                            popUpTo("new_conversation") { inclusive = true }
                        }
                    },
                    onNavigateBack = { navController.popBackStack() },
                )
            }

            composable(
                "conversation/{threadId}/{address}?focusMessageId={focusMessageId}",
                arguments = listOf(
                    navArgument("threadId") { type = NavType.StringType },
                    navArgument("address") { type = NavType.StringType },
                    navArgument("focusMessageId") { type = NavType.StringType; nullable = true; defaultValue = null },
                )
            ) { backStackEntry ->
                val threadId = backStackEntry.arguments?.getString("threadId").orEmpty()
                val address = backStackEntry.arguments?.getString("address").orEmpty()
                val profile by remember(threadId) { viewModel.conversationProfile(threadId) }.collectAsState()
                val effectiveAddress = profile?.participant_addresses ?: address
                val focusMessageId = backStackEntry.arguments?.getString("focusMessageId")
                val participantContacts = ConversationAddressPolicy.recipients(effectiveAddress).mapNotNull { recipient ->
                    contacts.firstOrNull { it.matches(recipient) }
                }
                val contact = participantContacts.singleOrNull()
                ConversationScreen(
                    threadId = threadId,
                    address = effectiveAddress,
                    viewModel = viewModel,
                    contact = contact,
                    participantContacts = participantContacts,
                    focusMessageId = focusMessageId,
                    initialDraft = composeRequest
                        ?.takeIf { it.address == address }
                        ?.body
                        .orEmpty(),
                    initialDraftRequestId = composeRequestId,
                    shareReceiptHandle = composeRequest
                        ?.takeIf { it.address == address }
                        ?.healthShareReceiptHandle
                        .orEmpty(),
                    onOutboundResult = { result ->
                        composeRequest
                            ?.takeIf { it.address == address }
                            ?.let { notifyHealthShareResult(context, it, result) }
                    },
                    onAddContact = viewModel::addContact,
                    onViewContact = { selectedContact ->
                        runCatching {
                            context.startActivity(
                                Intent(Intent.ACTION_VIEW, selectedContact.contactUri)
                            )
                        }
                    },
                    onOpenConversationInfo = {
                        navController.navigate("conversation_info/${Uri.encode(threadId)}/${Uri.encode(effectiveAddress)}")
                    },
                    onNavigateBack = { navController.popBackStack() }
                )
            }

            composable(
                "conversation_info/{threadId}/{address}",
                arguments = listOf(
                    navArgument("threadId") { type = NavType.StringType },
                    navArgument("address") { type = NavType.StringType },
                ),
            ) { backStackEntry ->
                val threadId = backStackEntry.arguments?.getString("threadId").orEmpty()
                val address = backStackEntry.arguments?.getString("address").orEmpty()
                val messages by remember(threadId) { viewModel.threadMessages(threadId) }.collectAsState()
                val profile by remember(threadId) { viewModel.conversationProfile(threadId) }.collectAsState()
                val effectiveAddress = profile?.participant_addresses ?: address
                val participantContacts = ConversationAddressPolicy.recipients(effectiveAddress).mapNotNull { recipient ->
                    contacts.firstOrNull { it.matches(recipient) }
                }
                val contact = participantContacts.singleOrNull()
                ConversationInfoScreen(
                    threadId = threadId,
                    address = effectiveAddress,
                    profile = profile,
                    messages = messages,
                    contact = contact,
                    participantContacts = participantContacts,
                    allContacts = contacts,
                    onRenameGroup = viewModel::renameGroup,
                    onAddGroupParticipant = viewModel::addGroupParticipant,
                    onRemoveGroupParticipant = viewModel::removeGroupParticipant,
                    onNavigateBack = { navController.popBackStack() },
                    onOpenSharedContent = {
                        navController.navigate(
                            "shared_content/${Uri.encode(threadId)}/${Uri.encode(effectiveAddress)}"
                        )
                    },
                    onViewContact = { selectedContact ->
                        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, selectedContact.contactUri)) }
                    },
                )
            }

            composable(
                "shared_content/{threadId}/{address}",
                arguments = listOf(
                    navArgument("threadId") { type = NavType.StringType },
                    navArgument("address") { type = NavType.StringType },
                ),
            ) { backStackEntry ->
                val threadId = backStackEntry.arguments?.getString("threadId").orEmpty()
                val address = backStackEntry.arguments?.getString("address").orEmpty()
                val messages by remember(threadId) { viewModel.threadMessages(threadId) }.collectAsState()
                val participantContacts = ConversationAddressPolicy.recipients(address).mapNotNull { recipient ->
                    contacts.firstOrNull { it.matches(recipient) }
                }
                val contact = participantContacts.singleOrNull()
                SharedContentScreen(
                    address = address,
                    messages = messages,
                    contact = contact,
                    participantContacts = participantContacts,
                    onNavigateBack = { navController.popBackStack() },
                    onOpenSourceMessage = { messageId ->
                        navController.navigate(
                            "conversation/${Uri.encode(threadId)}/${Uri.encode(address)}?focusMessageId=${Uri.encode(messageId)}"
                        ) {
                            popUpTo("conversation_info/${Uri.encode(threadId)}/${Uri.encode(address)}") {
                                inclusive = true
                            }
                            launchSingleTop = true
                        }
                    },
                )
            }
        }

        AnimatedVisibility(
            visible = !systemState.networkAvailable,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(horizontal = 16.dp, vertical = 8.dp)
                .testTag("overlay_no_network")
        ) {
            OfflineBanner()
        }
    }
}

private fun notifyHealthShareResult(
    context: android.content.Context,
    request: SmsComposeRequest,
    result: OutboundMessageResult,
) {
    if (request.healthShareReceiptHandle.isBlank()) return
    context.sendBroadcast(
        Intent("com.dynamicworld.healthmanager.SHARE_RESULT").apply {
            setPackage("com.dynamicworld.healthmanager")
            putExtra("health_share_receipt_handle", request.healthShareReceiptHandle)
            putExtra("message_id", result.messageId)
            putExtra("send_status", result.status)
            putExtra("failure_reason", result.failureReason)
        }
    )
}

@Composable
private fun OfflineBanner() {
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(14.dp),
        shadowElevation = 4.dp,
        modifier = Modifier
            .fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                Icons.Default.WifiOff,
                contentDescription = null,
                modifier = Modifier.size(22.dp),
                tint = MaterialTheme.colorScheme.onErrorContainer,
            )
            Column {
                Text("Messages are offline", style = MaterialTheme.typography.titleSmall)
                Text(
                    "You can keep reading. New replies will show as not sent until retried.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                )
            }
        }
    }
}
