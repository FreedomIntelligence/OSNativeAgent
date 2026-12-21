package com.phoneuse.mqq.ui.navigation

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.compose.ui.unit.dp
import com.phoneuse.mqq.ui.theme.QQColors
import com.phoneuse.mqq.ui.screens.*

private val TAB_ROUTES = setOf("tab_messages", "tab_channels", "tab_contacts", "tab_dynamics")

private data class TabItem(val route: String, val label: String, val icon: ImageVector)
private val TABS = listOf(
    TabItem("tab_messages", "消息", Icons.Filled.Chat),
    TabItem("tab_channels", "频道", Icons.Filled.Tag),
    TabItem("tab_contacts", "联系人", Icons.Filled.People),
    TabItem("tab_dynamics", "动态", Icons.Filled.Refresh)
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun QQNavGraph(notificationIntent: android.content.Intent? = null) {
    val navController = rememberNavController()
    androidx.compose.runtime.LaunchedEffect(notificationIntent) {
        val uri = notificationIntent?.data
        val id = uri?.pathSegments?.singleOrNull()?.toIntOrNull()
        if (uri?.scheme == "mqq" && uri.host == "chat" && id != null && id > 0) {
            navController.navigate("chat/$id") { launchSingleTop = true }
        }
    }

    Scaffold(
        bottomBar = {
            val navBackStackEntry by navController.currentBackStackEntryAsState()
            val currentRoute = navBackStackEntry?.destination?.route
            if (currentRoute in TAB_ROUTES) {
                NavigationBar(
                    containerColor = QQColors.Background,
                    tonalElevation = 0.dp
                ) {
                    TABS.forEach { tab ->
                        NavigationBarItem(
                            selected = currentRoute == tab.route,
                            onClick = {
                                navController.navigate(tab.route) {
                                    popUpTo("tab_messages") { inclusive = false }
                                    launchSingleTop = true
                                }
                            },
                            icon = { Icon(tab.icon, contentDescription = tab.label) },
                            label = {
                                Text(
                                    tab.label,
                                    fontSize = 11.sp,
                                    fontWeight = if (currentRoute == tab.route) FontWeight.Bold else FontWeight.Normal
                                )
                            },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = QQColors.TabSelected,
                                selectedTextColor = QQColors.TabSelected,
                                unselectedIconColor = QQColors.TabUnselected,
                                unselectedTextColor = QQColors.TabUnselected,
                                indicatorColor = QQColors.Background
                            )
                        )
                    }
                }
            }
        }
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = "tab_messages",
            modifier = Modifier.padding(padding)
        ) {
            // Bottom tabs
            composable("tab_messages") { MessageListScreen(navController) }
            composable("tab_channels") { ChannelsScreen(navController) }
            composable("tab_contacts") { ContactsScreen(navController) }
            composable("tab_dynamics") { DynamicsScreen(navController) }

            // Chat
            composable(
                "chat/{conversationId}",
                arguments = listOf(navArgument("conversationId") { type = NavType.IntType })
            ) { entry ->
                ChatDetailScreen(navController, entry.arguments?.getInt("conversationId") ?: 0)
            }
            composable(
                "chat_new/{contactId}",
                arguments = listOf(navArgument("contactId") { type = NavType.IntType })
            ) { entry ->
                val contactId = entry.arguments?.getInt("contactId") ?: 0
                val context = androidx.compose.ui.platform.LocalContext.current
                val contact = androidx.compose.runtime.remember(contactId) {
                    com.phoneuse.mqq.data.SeedLoader.getContact(context, contactId)
                }
                val conversationId = androidx.compose.runtime.remember(contactId) {
                    contact?.let { com.phoneuse.mqq.data.QQDatabase(context)
                        .getOrCreatePrivateConversation(it.id, it.nickname, it.avatarEmoji) }
                }
                if (conversationId != null) ChatDetailScreen(navController, conversationId)
                else Text("联系人不存在")
            }

            // Search
            composable("search") { SearchScreen(navController) }
            composable(
                "search_results/{query}",
                arguments = listOf(navArgument("query") { type = NavType.StringType })
            ) { entry ->
                SearchResultsScreen(navController, entry.arguments?.getString("query") ?: "")
            }

            // Profile
            composable(
                "friend_profile/{contactId}",
                arguments = listOf(navArgument("contactId") { type = NavType.IntType })
            ) { entry ->
                FriendProfileScreen(navController, entry.arguments?.getInt("contactId") ?: 0)
            }
            composable("my_profile") { MyProfileScreen(navController) }
            composable("edit_profile") { EditProfileScreen(navController) }
            composable("signature_edit") { SignatureEditScreen(navController) }

            // QZone
            composable(
                "qzone/{userId}",
                arguments = listOf(navArgument("userId") { type = NavType.IntType })
            ) { entry ->
                QZoneScreen(navController, entry.arguments?.getInt("userId") ?: 0)
            }
            composable(
                "qzone_post/{postId}",
                arguments = listOf(navArgument("postId") { type = NavType.IntType })
            ) { entry ->
                QZonePostDetailScreen(navController, entry.arguments?.getInt("postId") ?: 0)
            }
            composable("publish_post") { PublishPostScreen(navController) }

            // Groups
            composable(
                "group_info/{groupId}",
                arguments = listOf(navArgument("groupId") { type = NavType.IntType })
            ) { entry ->
                GroupInfoScreen(navController, entry.arguments?.getInt("groupId") ?: 0)
            }

            // Friends
            composable("add_friend") { AddFriendScreen(navController) }
            composable(
                "send_friend_request/{contactId}",
                arguments = listOf(navArgument("contactId") { type = NavType.IntType })
            ) { entry ->
                SendFriendRequestScreen(navController, entry.arguments?.getInt("contactId") ?: 0)
            }
            composable("new_friends") { NewFriendsScreen(navController) }
            composable("create_group") { CreateGroupScreen(navController) }

            // Settings
            composable("settings") { SettingsScreen(navController) }
            composable("notification_settings") { NotificationSettingsScreen(navController) }

            // Text content pages (user agreement, privacy policy etc.)
            composable(
                "text_content/{key}",
                arguments = listOf(navArgument("key") { type = NavType.StringType })
            ) { entry ->
                TextContentScreen(navController, entry.arguments?.getString("key") ?: "")
            }

            // My subpages
            composable("collections") { CollectionsScreen(navController) }
            composable("files") { FilesScreen(navController) }
            composable("wallet") { WalletScreen(navController) }
            composable("more_functions") { MoreFunctionsScreen(navController) }
        }
    }
}
