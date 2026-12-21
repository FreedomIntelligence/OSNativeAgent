package com.phoneuse.mweibo.data

import android.content.Context
import com.google.gson.Gson

object SeedLoader {
    // DMW C2 adaptation (see ADAPTATION.md): SeedLoader no longer keeps an
    // in-memory cache of assets/seed.json. The baseline is persisted into
    // sqlite (seed_* tables) on first access, and every getter reads from the
    // database so RESET/INJECT changes are visible to the UI.
    private fun ensureSeeded(context: Context): WeiboDatabase {
        val db = WeiboDatabase(context)
        if (!db.isSeeded()) {
            val json = context.assets.open("seed.json").bufferedReader().readText()
            val seed = Gson().fromJson(json, SeedData::class.java)
            db.insertBaseline(seed)
        }
        return db
    }

    fun load(context: Context): SeedData = ensureSeeded(context).readSeedData()

    /** RESET entry point used by WorldCommandReceiver: wipe everything and replay the baseline. */
    fun resetToBaseline(context: Context) {
        NotificationPreferences(context).reset()
        val db = WeiboDatabase(context)
        db.clearAllData()
        val json = context.assets.open("seed.json").bufferedReader().readText()
        db.insertBaseline(Gson().fromJson(json, SeedData::class.java))
        db.initPresetData()
    }

    fun getUsers(context: Context): List<User> = load(context).users
    fun getUser(context: Context, id: Int): User? = getUsers(context).find { it.id == id }
    fun getUserByNickname(context: Context, name: String): User? =
        getUsers(context).find { it.nickname == name }

    fun getPosts(context: Context): List<Post> = load(context).posts
    fun getPost(context: Context, id: Int): Post? = getPosts(context).find { it.id == id }
    fun getPostsForUser(context: Context, userId: Int): List<Post> =
        getPosts(context).filter { it.userId == userId }

    fun getPostsByCategory(context: Context, category: String): List<Post> =
        getPosts(context).filter { it.category == category }

    fun getVideoPosts(context: Context): List<Post> =
        getPosts(context).filter { it.isVideo }

    fun getVideoPostsByCategory(context: Context, videoCategory: String): List<Post> =
        getPosts(context).filter { it.isVideo && it.videoCategory == videoCategory }

    fun getFollowedPosts(context: Context, followedUserIds: Set<Int>): List<Post> =
        getPosts(context).filter { it.userId in followedUserIds }

    fun getComments(context: Context): List<Comment> = load(context).comments
    fun getCommentsForPost(context: Context, postId: Int): List<Comment> =
        getComments(context).filter { it.postId == postId }

    fun getHotSearches(context: Context): List<HotSearch> = load(context).hotSearches
    fun getTopics(context: Context): List<Topic> = load(context).topics
    fun getTopic(context: Context, name: String): Topic? =
        getTopics(context).find { it.name.contains(name) || name.contains(it.name) }

    fun getNotifications(context: Context): List<Notification> = load(context).notifications
    fun getNotificationsByType(context: Context, type: String): List<Notification> =
        getNotifications(context).filter { it.type == type }

    fun getConversations(context: Context): List<Conversation> = load(context).conversations
    fun getConversation(context: Context, userId: Int): Conversation? =
        getConversations(context).find { it.userId == userId }

    fun getFeedItems(context: Context): List<FeedItem> = load(context).feedItems
    fun getSettings(context: Context): AppSettings = load(context).settings

    fun getHotQuestions(context: Context): List<HotQuestion> = load(context).hotQuestions
    fun getHotReposts(context: Context): List<HotRepost> = load(context).hotReposts
    fun getVPublishes(context: Context): List<VPublish> = load(context).vPublishes
    fun getTrendItems(context: Context): List<TrendItem> = load(context).trendItems
    fun getGroups(context: Context): List<WeiboGroup> = load(context).groups
    fun getActivities(context: Context): List<UserActivity> = load(context).activities

    fun searchPosts(context: Context, query: String): List<Post> {
        val engine = SearchEngine(context)
        val ids = engine.searchIds(query, "post")
        if (ids.isNotEmpty()) {
            val postMap = getPosts(context).associateBy { it.id }
            return ids.mapNotNull { postMap[it] }
        }
        val q = query.lowercase()
        return getPosts(context).filter {
            it.content.lowercase().contains(q) ||
            (it.topic?.lowercase()?.contains(q) == true)
        }
    }

    fun searchUsers(context: Context, query: String): List<User> {
        val engine = SearchEngine(context)
        val ids = engine.searchIds(query, "user")
        if (ids.isNotEmpty()) {
            val userMap = getUsers(context).associateBy { it.id }
            return ids.mapNotNull { userMap[it] }
        }
        val q = query.lowercase()
        return getUsers(context).filter {
            it.nickname.lowercase().contains(q) ||
            it.bio.lowercase().contains(q)
        }
    }

    fun searchTopics(context: Context, query: String): List<Topic> {
        val q = query.lowercase()
        return getTopics(context).filter {
            it.name.lowercase().contains(q) ||
            it.description.lowercase().contains(q)
        }
    }

    fun formatCount(count: Long): String {
        return when {
            count >= 100000000 -> String.format("%.1f亿", count / 100000000.0)
            count >= 10000 -> String.format("%.1f万", count / 10000.0)
            else -> count.toString()
        }
    }
}
