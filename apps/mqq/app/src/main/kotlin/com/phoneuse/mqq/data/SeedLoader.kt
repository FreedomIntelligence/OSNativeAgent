package com.phoneuse.mqq.data

import android.content.Context
import com.google.gson.Gson

data class SeedData(
    val contacts: List<Contact>,
    val groups: List<QQGroup>,
    val conversations: List<Conversation>,
    val messages: Map<String, List<Message>>,
    val qzone_posts: List<QZonePost>,
    val qzone_comments: List<QZoneComment>,
    val friend_groups: List<FriendGroup>,
    val current_user: CurrentUser,
    val channels: List<Channel>
)

object SeedLoader {
    // DMW C2 adaptation (see ADAPTATION.md): SeedLoader no longer keeps an
    // in-memory cache of assets/seed.json. The baseline is persisted into
    // sqlite (seed_* tables) on first access, and every getter reads from the
    // database so RESET/INJECT changes are visible to the UI.
    private fun ensureSeeded(context: Context): QQDatabase {
        val db = QQDatabase(context)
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
        val db = QQDatabase(context)
        db.clearAllData()
        val json = context.assets.open("seed.json").bufferedReader().readText()
        db.insertBaseline(Gson().fromJson(json, SeedData::class.java))
    }

    fun getContacts(context: Context) = load(context).contacts
    fun getContact(context: Context, id: Int) = getContacts(context).find { it.id == id }
    fun getGroups(context: Context) = load(context).groups
    fun getGroup(context: Context, id: Int) = getGroups(context).find { it.id == id }
    fun getConversations(context: Context) = load(context).conversations
    fun getMessages(context: Context, conversationId: Int) = load(context).messages[conversationId.toString()] ?: emptyList()
    fun getQZonePosts(context: Context) = load(context).qzone_posts
    fun getQZonePost(context: Context, id: Int) = getQZonePosts(context).find { it.id == id }
    fun getQZoneComments(context: Context, postId: Int) = load(context).qzone_comments.filter { it.postId == postId }
    fun getFriendGroups(context: Context) = load(context).friend_groups
    fun getCurrentUser(context: Context) = load(context).current_user
    fun getChannels(context: Context) = load(context).channels

    fun searchContacts(context: Context, query: String): List<Contact> {
        val engine = try { SearchEngine(context) } catch (_: Exception) { null }
        if (engine != null) {
            val ids = engine.searchIds(query, "contact")
            if (ids.isNotEmpty()) {
                val current = getContacts(context).associateBy { it.id }
                val contacts = ids.mapNotNull { current[it] }
                if (contacts.isNotEmpty()) return contacts
            }
        }
        val q = query.lowercase()
        return getContacts(context).filter {
            it.nickname.lowercase().contains(q) || it.qqNumber.contains(q)
        }
    }

    fun searchGroups(context: Context, query: String): List<QQGroup> {
        val engine = try { SearchEngine(context) } catch (_: Exception) { null }
        if (engine != null) {
            val ids = engine.searchIds(query, "group")
            if (ids.isNotEmpty()) {
                val current = getGroups(context).associateBy { it.id }
                val groups = ids.mapNotNull { current[it] }
                if (groups.isNotEmpty()) return groups
            }
        }
        val q = query.lowercase()
        return getGroups(context).filter { it.name.lowercase().contains(q) }
    }

    fun searchQZonePosts(context: Context, query: String): List<QZonePost> {
        val engine = try { SearchEngine(context) } catch (_: Exception) { null }
        if (engine != null) {
            val ids = engine.searchIds(query, "qzone_post")
            if (ids.isNotEmpty()) {
                val current = getQZonePosts(context).associateBy { it.id }
                val posts = ids.mapNotNull { current[it] }
                if (posts.isNotEmpty()) return posts
            }
        }
        val q = query.lowercase()
        return getQZonePosts(context).filter {
            it.content.lowercase().contains(q) || it.userName.lowercase().contains(q)
        }
    }
}
