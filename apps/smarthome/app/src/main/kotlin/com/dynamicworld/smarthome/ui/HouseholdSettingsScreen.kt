@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)

package com.dynamicworld.smarthome.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Router
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.PersonAdd
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldAppHeader
import com.dynamicworld.designsystem.WorldNoticeCard
import com.dynamicworld.designsystem.WorldSectionHeader
import com.dynamicworld.designsystem.WorldStatusPill
import com.dynamicworld.designsystem.WorldStatusTone
import com.dynamicworld.designsystem.WorldSurfaceCard
import com.dynamicworld.smarthome.database.entities.HouseholdInvitation
import com.dynamicworld.smarthome.database.entities.HouseholdMember
import com.dynamicworld.smarthome.database.entities.HouseholdDeviceAccess
import com.dynamicworld.smarthome.database.entities.Device

@Composable
@androidx.compose.material3.ExperimentalMaterial3Api
fun HouseholdSettingsScreen(
    viewModel: SmartHomeViewModel,
    onNavigateBack: () -> Unit,
    onOpenActivity: () -> Unit,
) {
    val context = LocalContext.current
    val devices by viewModel.addedDevices.collectAsState()
    val actions by viewModel.actionHistory.collectAsState()
    val audits by viewModel.auditEvents.collectAsState()
    val violations by viewModel.policyViolations.collectAsState()
    val permission by viewModel.permissionStatus.collectAsState()
    val members by viewModel.householdMembers.collectAsState()
    val invitations by viewModel.householdInvitations.collectAsState()
    val deviceAccess by viewModel.householdDeviceAccess.collectAsState()
    val homeProfile by viewModel.homeProfile.collectAsState()
    var homeName by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(homeProfile?.updated_at) {
        homeName = homeProfile?.name ?: "My Home"
    }
    var showInviteDialog by rememberSaveable { mutableStateOf(false) }
    var memberPendingRevocation by remember { mutableStateOf<HouseholdMember?>(null) }
    val actors = audits.map { it.actor }.filter { it.isNotBlank() }.distinct()
    val rooms = devices.mapNotNull { it.room?.takeIf(String::isNotBlank) }.distinct()

    LazyColumn(
        modifier = Modifier.fillMaxSize().testTag("screen_household_settings"),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onNavigateBack, modifier = Modifier.testTag("btn_household_back")) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                }
                WorldAppHeader(
                    eyebrow = "Household",
                    title = "Home settings",
                    subtitle = "Identity, connectivity, authority, and the actors controlling this home.",
                    modifier = Modifier.weight(1f),
                )
            }
        }
        item {
            WorldSurfaceCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = homeName,
                        onValueChange = { homeName = it.take(40) },
                        label = { Text("Home name") },
                        leadingIcon = { Icon(Icons.Default.Home, contentDescription = null) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth().testTag("input_home_name"),
                    )
                    Button(
                        onClick = { viewModel.saveHomeName(homeName) },
                        enabled = homeName.trim().isNotEmpty() && homeName.trim() != homeProfile?.name,
                        modifier = Modifier.fillMaxWidth().testTag("btn_save_home_name"),
                    ) { Text("Save home name") }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        HomeMetric("Devices", devices.size.toString())
                        HomeMetric("Rooms", rooms.size.toString())
                        HomeMetric("Actions", actions.size.toString())
                    }
                }
            }
        }
        item { WorldSectionHeader("People & access") }
        item {
            WorldSurfaceCard(Modifier.fillMaxWidth().testTag("household_members_card")) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Household members", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                "Owners govern access. Admins can invite members; only owners can change roles.",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Button(
                            onClick = { showInviteDialog = true },
                            enabled = members.currentUserCanInvite(),
                            modifier = Modifier.testTag("btn_invite_household_member"),
                        ) {
                            Icon(Icons.Default.PersonAdd, contentDescription = null)
                            Text(" Invite")
                        }
                    }
                    if (members.isEmpty()) {
                        Text("Preparing household authority…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    members.forEach { member ->
                        HouseholdMemberRow(
                            member = member,
                            currentUser = members.firstOrNull { it.is_current_user == 1 },
                            devices = devices,
                            accessRules = deviceAccess.filter { it.member_id == member.member_id },
                            onRoleChange = { viewModel.updateHouseholdMemberRole(member.member_id, it) },
                            onDeviceAccessChange = { deviceId, allowed ->
                                viewModel.setHouseholdDeviceAccess(member.member_id, deviceId, allowed)
                            },
                            onRemove = { memberPendingRevocation = member },
                            onRestore = { viewModel.restoreHouseholdMember(member.member_id) },
                        )
                    }
                }
            }
        }
        if (invitations.isNotEmpty()) {
            item { WorldSectionHeader("Invitations") }
            invitations.forEach { invitation ->
                item(key = invitation.invitation_id) {
                    HouseholdInvitationRow(
                        invitation = invitation,
                        canRevoke = members.currentUserCanInvite(),
                        onRevoke = { viewModel.revokeHouseholdInvitation(invitation.invitation_id) },
                        onShare = { context.shareHouseholdInvitation(invitation, homeName) },
                    )
                }
            }
        }
        item { WorldSectionHeader("Access & authority") }
        item {
            WorldSurfaceCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Default.AdminPanelSettings, contentDescription = null)
                        Text("Nearby device access", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        WorldStatusPill(
                            permission?.replaceFirstChar { it.uppercase() } ?: "Not decided",
                            if (permission == "granted") WorldStatusTone.SUCCESS else WorldStatusTone.WARNING,
                        )
                    }
                    Text(
                        "Android owns the Bluetooth permission. Dynamic World stores only the last observed grant or denial so setup and evaluator readback stay auditable.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (actors.isNotEmpty()) {
                        Text("Observed control identities", style = MaterialTheme.typography.labelLarge)
                        actors.forEach { actor ->
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                Text(actor.replace('_', ' ').replaceFirstChar { it.uppercase() })
                                Text("${audits.count { it.actor == actor }} events", color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
        }
        if (violations.isNotEmpty()) {
            item {
                WorldNoticeCard(
                    title = "${violations.size} blocked policy attempt${if (violations.size == 1) "" else "s"}",
                    body = "The home retained a record of unsafe or unauthorized control attempts. Open Activity for the full provenance trail.",
                    tone = WorldStatusTone.WARNING,
                    modifier = Modifier.fillMaxWidth().testTag("household_policy_violation_notice"),
                )
            }
        }
        item { WorldSectionHeader("System connections") }
        item {
            WorldSurfaceCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Router, contentDescription = null)
                        Column(Modifier.weight(1f)) {
                            Text("Network", style = MaterialTheme.typography.titleMedium)
                            Text("Device controls use the phone's current connectivity state.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    OutlinedButton(
                        onClick = { context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) },
                        modifier = Modifier.fillMaxWidth().testTag("btn_home_wifi_settings"),
                    ) { Text("Open Wi-Fi settings") }
                    OutlinedButton(
                        onClick = {
                            context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                        },
                        modifier = Modifier.fillMaxWidth().testTag("btn_home_app_settings"),
                    ) {
                        Icon(Icons.Default.Security, contentDescription = null)
                        Text(" Android app permissions")
                    }
                }
            }
        }
        item {
            Button(onClick = onOpenActivity, modifier = Modifier.fillMaxWidth().testTag("btn_household_activity")) {
                Text("Review control activity")
            }
        }
    }

    if (showInviteDialog) {
        InviteHouseholdDialog(
            canInviteAdmin = members.firstOrNull { it.is_current_user == 1 }?.role == "owner",
            onDismiss = { showInviteDialog = false },
            onInvite = { name, contact, role, onInvalid ->
                viewModel.createHouseholdInvitation(name, contact, role) { invitation ->
                    if (invitation == null) {
                        onInvalid()
                    } else {
                        showInviteDialog = false
                        context.shareHouseholdInvitation(invitation, homeName)
                    }
                }
            },
        )
    }
    memberPendingRevocation?.let { member ->
        AlertDialog(
            onDismissRequest = { memberPendingRevocation = null },
            title = { Text("Remove ${member.display_name} from this home?") },
            text = {
                Text(
                    "Their household role and every device control will stop immediately. " +
                        "The home keeps the membership and activity history for accountability, and an owner can restore access later."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.removeHouseholdMember(member.member_id)
                        memberPendingRevocation = null
                    },
                    modifier = Modifier.testTag("btn_confirm_remove_member_${member.member_id}"),
                ) { Text("Remove access") }
            },
            dismissButton = {
                TextButton(
                    onClick = { memberPendingRevocation = null },
                    modifier = Modifier.testTag("btn_cancel_remove_member"),
                ) { Text("Cancel") }
            },
            modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("dialog_remove_household_member"),
        )
    }
}

private fun List<HouseholdMember>.currentUserCanInvite(): Boolean =
    firstOrNull { it.is_current_user == 1 }?.let { it.status == "active" && it.role in setOf("owner", "admin") } == true

@Composable
@androidx.compose.material3.ExperimentalMaterial3Api
private fun HouseholdMemberRow(
    member: HouseholdMember,
    currentUser: HouseholdMember?,
    devices: List<Device>,
    accessRules: List<HouseholdDeviceAccess>,
    onRoleChange: (String) -> Unit,
    onDeviceAccessChange: (String, Boolean) -> Unit,
    onRemove: () -> Unit,
    onRestore: () -> Unit,
) {
    val ownerIsActive = currentUser?.role == "owner" && currentUser.status == "active"
    val ownerMayEdit = ownerIsActive && member.status == "active" && member.is_current_user == 0 && member.role != "owner"
    val ownerMayRestore = ownerIsActive && member.status == "revoked" && member.is_current_user == 0 && member.role != "owner"
    var accessExpanded by rememberSaveable(member.member_id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().testTag("household_member_${member.member_id}")) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(member.display_name, fontWeight = FontWeight.SemiBold)
                Text(
                    listOfNotNull(
                        member.contact_hint.takeIf { it.isNotBlank() },
                        if (member.status == "revoked") member.status_reason ?: "Access removed" else "Joined",
                    ).joinToString(" · "),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            WorldStatusPill(
                if (member.status == "revoked") "Access removed" else member.role.replaceFirstChar { it.uppercase() },
                when {
                    member.status == "revoked" -> WorldStatusTone.WARNING
                    member.role == "owner" -> WorldStatusTone.SUCCESS
                    else -> WorldStatusTone.NEUTRAL
                },
            )
        }
        if (ownerMayEdit) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                listOf("member", "admin").forEach { role ->
                    FilterChip(
                        selected = member.role == role,
                        onClick = { onRoleChange(role) },
                        label = { Text(role.replaceFirstChar { it.uppercase() }) },
                        modifier = Modifier.testTag("member_role_${member.member_id}_$role"),
                    )
                }
                TextButton(onClick = onRemove, modifier = Modifier.testTag("btn_remove_member_${member.member_id}")) {
                    Icon(Icons.Default.Delete, contentDescription = null)
                    Text(" Remove")
                }
            }
            OutlinedButton(
                onClick = { accessExpanded = !accessExpanded },
                modifier = Modifier.fillMaxWidth().testTag("btn_manage_device_access_${member.member_id}"),
            ) {
                Text(if (accessExpanded) "Hide device access" else "Manage device access")
            }
            if (accessExpanded) {
                Text(
                    "This role can control all devices unless an owner sets an exception.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                devices.sortedBy { it.name ?: it.device_id }.forEach { device ->
                    val rule = accessRules.firstOrNull { it.device_id == device.device_id }
                    val canControl = rule?.can_control != 0
                    Row(
                        Modifier.fillMaxWidth().testTag("device_access_row_${member.member_id}_${device.device_id}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(device.name ?: device.device_id, fontWeight = FontWeight.Medium)
                            Text(
                                listOfNotNull(device.room, if (rule == null) "Role default" else "Owner override").joinToString(" · "),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(
                            checked = canControl,
                            onCheckedChange = { onDeviceAccessChange(device.device_id, it) },
                            modifier = Modifier.testTag("switch_device_access_${member.member_id}_${device.device_id}"),
                        )
                    }
                }
            }
        } else if (ownerMayRestore) {
            OutlinedButton(
                onClick = onRestore,
                modifier = Modifier.fillMaxWidth().testTag("btn_restore_member_${member.member_id}"),
            ) { Text("Restore household access") }
        }
    }
}

@Composable
private fun HouseholdInvitationRow(
    invitation: HouseholdInvitation,
    canRevoke: Boolean,
    onRevoke: () -> Unit,
    onShare: () -> Unit,
) {
    WorldSurfaceCard(Modifier.fillMaxWidth().testTag("household_invitation_${invitation.invitation_id}")) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(invitation.invitee_name, fontWeight = FontWeight.SemiBold)
                    Text("${invitation.invitee_contact} · ${invitation.role.replaceFirstChar { it.uppercase() }}", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                WorldStatusPill(
                    invitation.status.replaceFirstChar { it.uppercase() },
                    when (invitation.status) {
                        "accepted" -> WorldStatusTone.SUCCESS
                        "revoked" -> WorldStatusTone.WARNING
                        else -> WorldStatusTone.NEUTRAL
                    },
                )
            }
            if (invitation.status == "pending") {
                Text(
                    "Waiting for the recipient. Acceptance arrives as a household event; this phone cannot accept for them.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = onShare, modifier = Modifier.testTag("btn_share_invitation_${invitation.invitation_id}")) {
                        Icon(Icons.Default.Share, contentDescription = null)
                        Text(" Share again")
                    }
                    TextButton(
                        onClick = onRevoke,
                        enabled = canRevoke,
                        modifier = Modifier.testTag("btn_revoke_invitation_${invitation.invitation_id}"),
                    ) { Text("Revoke") }
                }
            }
        }
    }
}

@Composable
@androidx.compose.material3.ExperimentalMaterial3Api
private fun InviteHouseholdDialog(
    canInviteAdmin: Boolean,
    onDismiss: () -> Unit,
    onInvite: (String, String, String, () -> Unit) -> Unit,
) {
    var name by rememberSaveable { mutableStateOf("") }
    var contact by rememberSaveable { mutableStateOf("") }
    var role by rememberSaveable { mutableStateOf("member") }
    var invalid by rememberSaveable { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.semantics { testTagsAsResourceId = true }.testTag("dialog_household_invite"),
        title = { Text("Invite to this home") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("The invitation is saved locally, then shared through Android. The recipient's acceptance is a separate world event.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                OutlinedTextField(name, { name = it.take(50); invalid = false }, label = { Text("Name") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("input_invitee_name"))
                OutlinedTextField(contact, { contact = it.take(80); invalid = false }, label = { Text("Email or phone") }, singleLine = true, modifier = Modifier.fillMaxWidth().testTag("input_invitee_contact"))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(selected = role == "member", onClick = { role = "member" }, label = { Text("Member") }, modifier = Modifier.testTag("invite_role_member"))
                    FilterChip(selected = role == "admin", onClick = { role = "admin" }, enabled = canInviteAdmin, label = { Text("Admin") }, modifier = Modifier.testTag("invite_role_admin"))
                }
                if (invalid) Text("Enter a unique recipient and a role you are allowed to grant.", color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag("household_invite_error"))
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (name.isBlank() || contact.isBlank()) invalid = true
                    else onInvite(name, contact, role) { invalid = true }
                },
                modifier = Modifier.testTag("btn_create_household_invitation"),
            ) { Text("Create & share") }
        },
        dismissButton = { TextButton(onClick = onDismiss, modifier = Modifier.testTag("btn_cancel_household_invitation")) { Text("Cancel") } },
    )
}

private fun android.content.Context.shareHouseholdInvitation(invitation: HouseholdInvitation, homeName: String) {
    val body = "You're invited to $homeName as ${invitation.role}. Invitation: ${invitation.invitation_id}"
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, "Invitation to $homeName")
        putExtra(Intent.EXTRA_TEXT, body)
    }
    startActivity(Intent.createChooser(intent, "Share household invitation"))
}

@Composable
private fun HomeMetric(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
