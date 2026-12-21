package com.phoneuse.mweibo.ui.navigation

import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.sp
import androidx.navigation.NavType
import androidx.navigation.compose.*
import androidx.navigation.navArgument
import com.phoneuse.mweibo.ui.screens.*
import com.phoneuse.mweibo.ui.theme.WeiboColors

data class BottomTab(val route: String, val label: String, val icon: ImageVector, val selectedIcon: ImageVector)

private val TAB_ROUTES = setOf("home_feed", "video_feed", "discover", "messages", "profile")
private val BOTTOM_TABS = listOf(
    BottomTab("home_feed", "首页", Icons.Outlined.Home, Icons.Filled.Home),
    BottomTab("video_feed", "视频", Icons.Outlined.PlayCircle, Icons.Filled.PlayCircle),
    BottomTab("discover", "发现", Icons.Outlined.Search, Icons.Filled.Search),
    BottomTab("messages", "消息", Icons.Outlined.Email, Icons.Filled.Email),
    BottomTab("profile", "我", Icons.Outlined.Person, Icons.Filled.Person)
)

@Composable
fun AppNavGraph(notificationIntent: android.content.Intent? = null) {
    val navController = rememberNavController()
    LaunchedEffect(notificationIntent) {
        val uri = notificationIntent?.data
        val id = uri?.pathSegments?.singleOrNull()?.toIntOrNull()
        if (uri?.scheme == "mweibo" && uri.host == "post" && id != null && id > 0) {
            navController.navigate("post/$id") { launchSingleTop = true }
        }
    }

    Scaffold(
        bottomBar = {
            val navBackStackEntry by navController.currentBackStackEntryAsState()
            val currentRoute = navBackStackEntry?.destination?.route

            if (currentRoute in TAB_ROUTES) {
                NavigationBar(containerColor = Color.White) {
                    BOTTOM_TABS.forEach { tab ->
                        NavigationBarItem(
                            selected = currentRoute == tab.route,
                            onClick = {
                                if (currentRoute != tab.route) {
                                    navController.navigate(tab.route) {
                                        popUpTo("home_feed") { inclusive = false }
                                        launchSingleTop = true
                                    }
                                }
                            },
                            icon = {
                                Icon(
                                    imageVector = if (currentRoute == tab.route) tab.selectedIcon else tab.icon,
                                    contentDescription = tab.label
                                )
                            },
                            label = { Text(tab.label, fontSize = 11.sp) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = WeiboColors.Primary,
                                selectedTextColor = WeiboColors.Primary,
                                indicatorColor = Color.Transparent
                            )
                        )
                    }
                }
            }
        }
    ) { padding ->
        NavHost(
            navController = navController,
            startDestination = "home_feed",
            modifier = Modifier.padding(padding)
        ) {
            // Tab routes
            composable("home_feed") { HomeFeedScreen(navController) }
            composable("video_feed") { VideoFeedScreen(navController) }
            composable("discover") { DiscoverScreen(navController) }
            composable("messages") { MessagesScreen(navController) }
            composable("profile") { ProfileScreen(navController) }

            // Detail routes
            composable("post/{id}", arguments = listOf(navArgument("id") { type = NavType.IntType })) { entry ->
                PostDetailScreen(navController, entry.arguments?.getInt("id") ?: 0)
            }
            composable("user/{id}", arguments = listOf(navArgument("id") { type = NavType.IntType })) { entry ->
                UserProfileScreen(navController, entry.arguments?.getInt("id") ?: 0)
            }
            composable("search") { SearchScreen(navController) }
            composable("search_results/{query}", arguments = listOf(navArgument("query") { type = NavType.StringType })) { entry ->
                SearchResultsScreen(navController, entry.arguments?.getString("query") ?: "")
            }
            composable("publish") { PublishScreen(navController) }
            composable("repost/{postId}", arguments = listOf(navArgument("postId") { type = NavType.IntType })) { entry ->
                RepostScreen(navController, entry.arguments?.getInt("postId") ?: 0)
            }
            composable("settings") { SettingsScreen(navController) }
            composable("notification_settings") { NotificationSettingsScreen(navController) }
            composable("dm/{userId}", arguments = listOf(navArgument("userId") { type = NavType.IntType })) { entry ->
                DMScreen(navController, entry.arguments?.getInt("userId") ?: 0)
            }
            composable("notifications/{type}", arguments = listOf(navArgument("type") { type = NavType.StringType })) { entry ->
                NotificationsDetailScreen(navController, entry.arguments?.getString("type") ?: "like")
            }
            composable("topic/{name}", arguments = listOf(navArgument("name") { type = NavType.StringType })) { entry ->
                TopicDetailScreen(navController, entry.arguments?.getString("name") ?: "")
            }
            composable("my_collections") { MyCollectionsScreen(navController) }
            composable("my_follows") { MyFollowsScreen(navController) }
            composable("my_likes") { MyLikesScreen(navController) }
            composable("my_posts") { MyPostsScreen(navController) }
            composable("my_comments") { MyCommentsScreen(navController) }
            composable("text_content/{key}", arguments = listOf(navArgument("key") { type = NavType.StringType })) { entry ->
                TextContentScreen(navController, entry.arguments?.getString("key") ?: "")
            }
        }
    }
}
