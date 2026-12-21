package com.phoneuse.mweibo.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.gson.Gson
import com.google.gson.reflect.TypeToken
import org.json.JSONObject

class WeiboDatabase(context: Context, databaseName: String = DB_NAME) : SQLiteOpenHelper(context, databaseName, null, DB_VERSION) {

    companion object {
        const val DB_NAME = "weibo.db"
        // v3 adds strict/idempotent post and hot-search world events.
        const val DB_VERSION = 4
        private val PRESET_POST_LIKES = setOf(1, 4, 8, 14, 18)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_likes (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                target_type TEXT NOT NULL,
                target_id INTEGER NOT NULL,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_collections (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                post_id INTEGER NOT NULL,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_comments (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                post_id INTEGER NOT NULL,
                content TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_follows (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                user_id INTEGER NOT NULL,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_posts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                content TEXT NOT NULL,
                topic TEXT,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_reposts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                original_post_id INTEGER NOT NULL,
                content TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                to_user_id INTEGER NOT NULL,
                content TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS event_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                event_type TEXT NOT NULL,
                target_type TEXT,
                target_id INTEGER,
                target_key TEXT,
                event_id TEXT,
                result TEXT,
                payload TEXT,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS world_event_ledger (
                event_id TEXT PRIMARY KEY,
                event_type TEXT NOT NULL,
                target_key TEXT NOT NULL,
                payload TEXT NOT NULL,
                outcome TEXT NOT NULL,
                reason TEXT,
                created_at TEXT NOT NULL
            )
        """)
        createSeedTables(db)
        createRelationIndexes(db)
    }

    // -- Baseline seed tables (added by DMW C2 adaptation, see ADAPTATION.md) --
    private fun createSeedTables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_users (
                id INTEGER PRIMARY KEY,
                nickname TEXT NOT NULL,
                avatar_url TEXT NOT NULL DEFAULT '',
                bio TEXT NOT NULL DEFAULT '',
                followers_count INTEGER NOT NULL DEFAULT 0,
                following_count INTEGER NOT NULL DEFAULT 0,
                likes_received_count INTEGER NOT NULL DEFAULT 0,
                ip_location TEXT NOT NULL DEFAULT '',
                is_verified INTEGER NOT NULL DEFAULT 0,
                verified_type TEXT NOT NULL DEFAULT '',
                avatar_color TEXT NOT NULL DEFAULT '#E0E0E0'
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_posts (
                id INTEGER PRIMARY KEY,
                user_id INTEGER NOT NULL DEFAULT 0,
                content TEXT NOT NULL DEFAULT '',
                image_urls TEXT NOT NULL DEFAULT '[]',
                video_url TEXT,
                repost_count INTEGER NOT NULL DEFAULT 0,
                comment_count INTEGER NOT NULL DEFAULT 0,
                like_count INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL DEFAULT '',
                source TEXT NOT NULL DEFAULT '微博 weibo.com',
                topic TEXT,
                category TEXT NOT NULL DEFAULT '推荐',
                is_video INTEGER NOT NULL DEFAULT 0,
                video_category TEXT NOT NULL DEFAULT '',
                resource_version INTEGER NOT NULL DEFAULT 1,
                updated_at TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_comments (
                _id INTEGER PRIMARY KEY AUTOINCREMENT,
                id INTEGER NOT NULL DEFAULT 0,
                post_id INTEGER NOT NULL DEFAULT 0,
                user_id INTEGER NOT NULL DEFAULT 0,
                content TEXT NOT NULL DEFAULT '',
                like_count INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL DEFAULT '',
                ip_location TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_hot_searches (
                rank INTEGER PRIMARY KEY,
                entry_id TEXT NOT NULL UNIQUE,
                title TEXT NOT NULL,
                tag TEXT NOT NULL DEFAULT '',
                view_count INTEGER NOT NULL DEFAULT 0,
                resource_version INTEGER NOT NULL DEFAULT 1,
                updated_at TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_topics (
                id INTEGER PRIMARY KEY,
                name TEXT NOT NULL,
                discussion_count INTEGER NOT NULL DEFAULT 0,
                read_count INTEGER NOT NULL DEFAULT 0,
                description TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_notifications (
                id INTEGER PRIMARY KEY,
                type TEXT NOT NULL,
                from_user_id INTEGER NOT NULL DEFAULT 0,
                target_id INTEGER NOT NULL DEFAULT 0,
                content TEXT NOT NULL DEFAULT '',
                created_at TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_conversations (
                user_id INTEGER PRIMARY KEY
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_dm_messages (
                user_id INTEGER NOT NULL,
                id INTEGER NOT NULL,
                from_me INTEGER NOT NULL DEFAULT 0,
                content TEXT NOT NULL DEFAULT '',
                created_at TEXT NOT NULL DEFAULT '',
                PRIMARY KEY (user_id, id)
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_feed_items (
                id INTEGER PRIMARY KEY,
                post_id INTEGER NOT NULL,
                reason TEXT
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_hot_questions (
                id INTEGER PRIMARY KEY,
                question TEXT NOT NULL,
                answer_count INTEGER NOT NULL DEFAULT 0,
                view_count INTEGER NOT NULL DEFAULT 0
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_hot_reposts (
                id INTEGER PRIMARY KEY,
                user_id INTEGER NOT NULL DEFAULT 0,
                content TEXT NOT NULL DEFAULT '',
                repost_count INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_v_publishes (
                id INTEGER PRIMARY KEY,
                user_id INTEGER NOT NULL DEFAULT 0,
                content TEXT NOT NULL DEFAULT '',
                like_count INTEGER NOT NULL DEFAULT 0,
                created_at TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_trend_items (
                id INTEGER PRIMARY KEY,
                keyword TEXT NOT NULL,
                index_value INTEGER NOT NULL DEFAULT 0,
                trend TEXT NOT NULL DEFAULT '上升',
                change TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_groups (
                id INTEGER PRIMARY KEY,
                name TEXT NOT NULL,
                member_count INTEGER NOT NULL DEFAULT 0,
                description TEXT NOT NULL DEFAULT '',
                category TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_activities (
                id INTEGER PRIMARY KEY,
                user_id INTEGER NOT NULL DEFAULT 0,
                content TEXT NOT NULL DEFAULT '',
                created_at TEXT NOT NULL DEFAULT '',
                type TEXT NOT NULL DEFAULT 'post'
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_kv (
                key TEXT PRIMARY KEY,
                value TEXT NOT NULL
            )
        """)
    }

    private fun dropSeedTables(db: SQLiteDatabase) {
        db.execSQL("DROP TABLE IF EXISTS seed_users")
        db.execSQL("DROP TABLE IF EXISTS seed_posts")
        db.execSQL("DROP TABLE IF EXISTS seed_comments")
        db.execSQL("DROP TABLE IF EXISTS seed_hot_searches")
        db.execSQL("DROP TABLE IF EXISTS seed_topics")
        db.execSQL("DROP TABLE IF EXISTS seed_notifications")
        db.execSQL("DROP TABLE IF EXISTS seed_conversations")
        db.execSQL("DROP TABLE IF EXISTS seed_dm_messages")
        db.execSQL("DROP TABLE IF EXISTS seed_feed_items")
        db.execSQL("DROP TABLE IF EXISTS seed_hot_questions")
        db.execSQL("DROP TABLE IF EXISTS seed_hot_reposts")
        db.execSQL("DROP TABLE IF EXISTS seed_v_publishes")
        db.execSQL("DROP TABLE IF EXISTS seed_trend_items")
        db.execSQL("DROP TABLE IF EXISTS seed_groups")
        db.execSQL("DROP TABLE IF EXISTS seed_activities")
        db.execSQL("DROP TABLE IF EXISTS seed_kv")
    }

    private fun createRelationIndexes(db: SQLiteDatabase) {
        db.execSQL("CREATE INDEX IF NOT EXISTS recipient_message_timeline ON user_messages(to_user_id,id)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS one_like_per_target ON user_likes(target_type,target_id)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS one_collection_per_post ON user_collections(post_id)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS one_follow_per_user ON user_follows(user_id)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion == 3) {
            // Preserve messages, posts and world state. Existing duplicate
            // relations represent one user action, not multiple likes/follows.
            db.execSQL("DELETE FROM user_likes WHERE id NOT IN (SELECT MIN(id) FROM user_likes GROUP BY target_type,target_id)")
            db.execSQL("DELETE FROM user_collections WHERE id NOT IN (SELECT MIN(id) FROM user_collections GROUP BY post_id)")
            db.execSQL("DELETE FROM user_follows WHERE id NOT IN (SELECT MIN(id) FROM user_follows GROUP BY user_id)")
            createRelationIndexes(db)
            db.execSQL("INSERT OR IGNORE INTO seed_kv(key,value) VALUES('preset_initialized','true')")
            return
        }
        db.execSQL("DROP TABLE IF EXISTS user_likes")
        db.execSQL("DROP TABLE IF EXISTS user_collections")
        db.execSQL("DROP TABLE IF EXISTS user_comments")
        db.execSQL("DROP TABLE IF EXISTS user_follows")
        db.execSQL("DROP TABLE IF EXISTS user_posts")
        db.execSQL("DROP TABLE IF EXISTS user_reposts")
        db.execSQL("DROP TABLE IF EXISTS user_messages")
        db.execSQL("DROP TABLE IF EXISTS event_log")
        db.execSQL("DROP TABLE IF EXISTS world_event_ledger")
        dropSeedTables(db)
        onCreate(db)
    }

    // ── user_likes ──
    fun addLike(targetType: String, targetId: Int) {
        val values = ContentValues().apply {
            put("target_type", targetType)
            put("target_id", targetId)
            put("created_at", System.currentTimeMillis().toString())
        }
        writableDatabase.insertWithOnConflict("user_likes", null, values, SQLiteDatabase.CONFLICT_IGNORE)
        WorldBus.bump()
    }

    fun removeLike(targetType: String, targetId: Int) {
        writableDatabase.delete("user_likes", "target_type=? AND target_id=?",
            arrayOf(targetType, targetId.toString()))
        WorldBus.bump()
    }

    fun isLiked(targetType: String, targetId: Int): Boolean {
        val cursor = readableDatabase.rawQuery(
            "SELECT id FROM user_likes WHERE target_type=? AND target_id=? LIMIT 1",
            arrayOf(targetType, targetId.toString()))
        val exists = cursor.moveToFirst()
        cursor.close()
        return exists
    }

    data class LikeRecord(val id: Long, val targetType: String, val targetId: Int, val createdAt: String)
    fun getLikes(): List<LikeRecord> {
        val cursor = readableDatabase.rawQuery("SELECT id, target_type, target_id, created_at FROM user_likes ORDER BY id DESC", null)
        val list = mutableListOf<LikeRecord>()
        while (cursor.moveToNext()) {
            list.add(LikeRecord(cursor.getLong(0), cursor.getString(1), cursor.getInt(2), cursor.getString(3)))
        }
        cursor.close()
        return list
    }

    // ── user_collections ──
    fun addCollection(postId: Int) {
        val values = ContentValues().apply {
            put("post_id", postId)
            put("created_at", System.currentTimeMillis().toString())
        }
        writableDatabase.insertWithOnConflict("user_collections", null, values, SQLiteDatabase.CONFLICT_IGNORE)
        WorldBus.bump()
    }

    fun removeCollection(postId: Int) {
        writableDatabase.delete("user_collections", "post_id=?", arrayOf(postId.toString()))
        WorldBus.bump()
    }

    fun isCollected(postId: Int): Boolean {
        val cursor = readableDatabase.rawQuery(
            "SELECT id FROM user_collections WHERE post_id=? LIMIT 1", arrayOf(postId.toString()))
        val exists = cursor.moveToFirst()
        cursor.close()
        return exists
    }

    data class CollectionRecord(val id: Long, val postId: Int, val createdAt: String)
    fun getCollections(): List<CollectionRecord> {
        val cursor = readableDatabase.rawQuery("SELECT id, post_id, created_at FROM user_collections ORDER BY id DESC", null)
        val list = mutableListOf<CollectionRecord>()
        while (cursor.moveToNext()) {
            list.add(CollectionRecord(cursor.getLong(0), cursor.getInt(1), cursor.getString(2)))
        }
        cursor.close()
        return list
    }

    // ── user_comments ──
    fun addComment(postId: Int, content: String) {
        val values = ContentValues().apply {
            put("post_id", postId)
            put("content", content)
            put("created_at", System.currentTimeMillis().toString())
        }
        writableDatabase.insertOrThrow("user_comments", null, values)
        WorldBus.bump()
    }

    data class UserComment(val id: Long, val postId: Int, val content: String, val createdAt: String)
    fun getUserComments(): List<UserComment> {
        val cursor = readableDatabase.rawQuery("SELECT id, post_id, content, created_at FROM user_comments ORDER BY id DESC", null)
        val list = mutableListOf<UserComment>()
        while (cursor.moveToNext()) {
            list.add(UserComment(cursor.getLong(0), cursor.getInt(1), cursor.getString(2), cursor.getString(3)))
        }
        cursor.close()
        return list
    }

    // ── user_follows ──
    fun addFollow(userId: Int) {
        val values = ContentValues().apply {
            put("user_id", userId)
            put("created_at", System.currentTimeMillis().toString())
        }
        writableDatabase.insertWithOnConflict("user_follows", null, values, SQLiteDatabase.CONFLICT_IGNORE)
        WorldBus.bump()
    }

    fun removeFollow(userId: Int) {
        writableDatabase.delete("user_follows", "user_id=?", arrayOf(userId.toString()))
        WorldBus.bump()
    }

    fun isFollowed(userId: Int): Boolean {
        val cursor = readableDatabase.rawQuery(
            "SELECT id FROM user_follows WHERE user_id=? LIMIT 1", arrayOf(userId.toString()))
        val exists = cursor.moveToFirst()
        cursor.close()
        return exists
    }

    data class FollowRecord(val id: Long, val userId: Int, val createdAt: String)
    fun getFollows(): List<FollowRecord> {
        val cursor = readableDatabase.rawQuery("SELECT id, user_id, created_at FROM user_follows ORDER BY id DESC", null)
        val list = mutableListOf<FollowRecord>()
        while (cursor.moveToNext()) {
            list.add(FollowRecord(cursor.getLong(0), cursor.getInt(1), cursor.getString(2)))
        }
        cursor.close()
        return list
    }

    // ── user_posts ──
    fun addPost(content: String, topic: String?) {
        require(content.isNotBlank()) { "Post content is empty" }
        val values = ContentValues().apply {
            put("content", content)
            put("topic", topic)
            put("created_at", System.currentTimeMillis().toString())
        }
        writableDatabase.insertOrThrow("user_posts", null, values)
        WorldBus.bump()
    }

    data class UserPost(val id: Long, val content: String, val topic: String?, val createdAt: String)
    fun getUserPosts(): List<UserPost> {
        val cursor = readableDatabase.rawQuery("SELECT id, content, topic, created_at FROM user_posts ORDER BY id DESC", null)
        val list = mutableListOf<UserPost>()
        while (cursor.moveToNext()) {
            list.add(UserPost(cursor.getLong(0), cursor.getString(1), cursor.getString(2), cursor.getString(3)))
        }
        cursor.close()
        return list
    }

    // ── user_reposts ──
    fun addRepost(originalPostId: Int, content: String) {
        val values = ContentValues().apply {
            put("original_post_id", originalPostId)
            put("content", content)
            put("created_at", System.currentTimeMillis().toString())
        }
        val db = writableDatabase
        db.beginTransaction()
        try {
            val exists = db.rawQuery("SELECT 1 FROM seed_posts WHERE id=?", arrayOf(originalPostId.toString())).use { it.moveToFirst() }
            check(exists) { "Original post is no longer available" }
            db.insertOrThrow("user_reposts", null, values)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        WorldBus.bump()
    }

    data class RepostRecord(val id: Long, val originalPostId: Int, val content: String, val createdAt: String)
    fun getReposts(): List<RepostRecord> {
        val cursor = readableDatabase.rawQuery("SELECT id, original_post_id, content, created_at FROM user_reposts ORDER BY id DESC", null)
        val list = mutableListOf<RepostRecord>()
        while (cursor.moveToNext()) {
            list.add(RepostRecord(cursor.getLong(0), cursor.getInt(1), cursor.getString(2), cursor.getString(3)))
        }
        cursor.close()
        return list
    }

    // ── user_messages ──
    fun addMessage(toUserId: Int, content: String) {
        val values = ContentValues().apply {
            put("to_user_id", toUserId)
            put("content", content)
            put("created_at", System.currentTimeMillis().toString())
        }
        require(toUserId > 0 && content.isNotBlank())
        writableDatabase.insertOrThrow("user_messages", null, values)
        WorldBus.bump()
    }

    data class MessageRecord(val id: Long, val toUserId: Int, val content: String, val createdAt: String)
    fun getMessages(): List<MessageRecord> {
        val cursor = readableDatabase.rawQuery("SELECT id, to_user_id, content, created_at FROM user_messages ORDER BY id DESC", null)
        val list = mutableListOf<MessageRecord>()
        while (cursor.moveToNext()) {
            list.add(MessageRecord(cursor.getLong(0), cursor.getInt(1), cursor.getString(2), cursor.getString(3)))
        }
        cursor.close()
        return list
    }

    fun conversationMessages(userId: Int): List<DirectMessage> {
        val baseline = readableDatabase.rawQuery("SELECT id,from_me,content,created_at FROM seed_dm_messages WHERE user_id=? ORDER BY id",
            arrayOf(userId.toString())).use { c -> buildList {
                while (c.moveToNext()) add(DirectMessage(c.getInt(0), c.getInt(1)!=0, c.getString(2), c.getString(3)))
            } }
        val sent = readableDatabase.rawQuery("SELECT id,content,created_at FROM user_messages WHERE to_user_id=? ORDER BY id",
            arrayOf(userId.toString())).use { c -> buildList {
                val formatter = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.CHINA)
                while (c.moveToNext()) add(DirectMessage(-c.getInt(0), true, c.getString(1), formatter.format(java.util.Date(c.getString(2).toLong()))))
            } }
        return baseline + sent
    }

    fun currentConversations(): List<Conversation> {
        val recipients = readableDatabase.rawQuery("SELECT user_id FROM seed_conversations UNION SELECT to_user_id FROM user_messages", null)
            .use { c -> buildList { while (c.moveToNext()) add(c.getInt(0)) } }
        return recipients.map { Conversation(it, conversationMessages(it)) }
    }

    // ── event_log ──
    fun logEvent(
        eventType: String,
        targetType: String?,
        targetId: Int?,
        payload: String?,
        targetKey: String? = null,
        eventId: String? = null,
        result: String? = null,
        createdAt: Long = System.currentTimeMillis()
    ) {
        val values = ContentValues().apply {
            put("event_type", eventType)
            put("target_type", targetType)
            put("target_id", targetId)
            put("target_key", targetKey)
            put("event_id", eventId)
            put("result", result)
            put("payload", payload)
            put("created_at", createdAt.toString())
        }
        writableDatabase.insert("event_log", null, values)
    }

    fun getEvents(eventType: String? = null): List<EventRecord> {
        val sql = if (eventType != null)
            "SELECT id, event_type, target_type, target_id, payload, created_at FROM event_log WHERE event_type=? ORDER BY id DESC"
        else
            "SELECT id, event_type, target_type, target_id, payload, created_at FROM event_log ORDER BY id DESC"
        val cursor = if (eventType != null) readableDatabase.rawQuery(sql, arrayOf(eventType))
        else readableDatabase.rawQuery(sql, null)
        val list = mutableListOf<EventRecord>()
        while (cursor.moveToNext()) {
            list.add(EventRecord(cursor.getLong(0), cursor.getString(1), cursor.getString(2),
                cursor.getInt(3), cursor.getString(4), cursor.getString(5)))
        }
        cursor.close()
        return list
    }

    data class EventRecord(val id: Long, val eventType: String, val targetType: String?,
                           val targetId: Int, val payload: String?, val createdAt: String)

    // One initialization marker, not "no follows": choosing to unfollow
    // everyone must survive activity recreation and process restarts.
    fun initPresetData() {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val initialized = db.rawQuery("SELECT 1 FROM seed_kv WHERE key='preset_initialized'", null).use { it.moveToFirst() }
            if (!initialized) {
                listOf(1, 5, 8, 12, 15).forEach { addFollow(it) }
                PRESET_POST_LIKES.forEach { addLike("post", it) }
                listOf(7, 10, 24).forEach { addCollection(it) }
                db.execSQL("INSERT OR REPLACE INTO seed_kv(key,value) VALUES('preset_initialized','true')")
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /** Seed totals already include preset self likes; subsequent state is a
     * relation, so removing and restoring one like changes the count once. */
    fun effectiveLikeCount(type: String, id: Int, baseline: Int): Int =
        (baseline - (if (type == "post" && id in PRESET_POST_LIKES) 1 else 0) +
            (if (isLiked(type, id)) 1 else 0)).coerceAtLeast(0)

    fun effectiveCommentCount(postId: Int, baseline: Int): Int = baseline + readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM user_comments WHERE post_id=?", arrayOf(postId.toString())).use { it.moveToFirst(); it.getInt(0) }

    fun effectiveRepostCount(postId: Int, baseline: Int): Int = baseline + readableDatabase.rawQuery(
        "SELECT COUNT(*) FROM user_reposts WHERE original_post_id=?", arrayOf(postId.toString())).use { it.moveToFirst(); it.getInt(0) }

    fun getCommentsForPost(postId: Int): List<UserComment> {
        val cursor = readableDatabase.rawQuery(
            "SELECT id, post_id, content, created_at FROM user_comments WHERE post_id=? ORDER BY id DESC",
            arrayOf(postId.toString()))
        val list = mutableListOf<UserComment>()
        while (cursor.moveToNext()) {
            list.add(UserComment(cursor.getLong(0), cursor.getInt(1), cursor.getString(2), cursor.getString(3)))
        }
        cursor.close()
        return list
    }

    // ===== Baseline seed / reset / inject (added by DMW C2 adaptation, see ADAPTATION.md) =====

    fun isSeeded(): Boolean {
        val cursor = readableDatabase.rawQuery("SELECT COUNT(*) FROM seed_posts", null)
        val seeded = cursor.moveToFirst() && cursor.getInt(0) > 0
        cursor.close()
        return seeded
    }

    /** Wipes every user-generated and baseline table (baseline is re-inserted by caller). */
    fun clearAllData() {
        val db = writableDatabase
        listOf(
            "user_likes", "user_collections", "user_comments", "user_follows",
            "user_posts", "user_reposts", "user_messages", "event_log", "world_event_ledger",
            "seed_users", "seed_posts", "seed_comments", "seed_hot_searches",
            "seed_topics", "seed_notifications", "seed_conversations",
            "seed_dm_messages", "seed_feed_items", "seed_hot_questions",
            "seed_hot_reposts", "seed_v_publishes", "seed_trend_items",
            "seed_groups", "seed_activities", "seed_kv"
        ).forEach { db.delete(it, null, null) }
    }

    fun insertBaseline(seed: SeedData) {
        val gson = Gson()
        val db = writableDatabase
        db.beginTransaction()
        try {
            seed.users.forEach { u ->
                db.insert("seed_users", null, ContentValues().apply {
                    put("id", u.id); put("nickname", u.nickname); put("avatar_url", u.avatarUrl)
                    put("bio", u.bio); put("followers_count", u.followersCount)
                    put("following_count", u.followingCount)
                    put("likes_received_count", u.likesReceivedCount)
                    put("ip_location", u.ipLocation)
                    put("is_verified", if (u.isVerified) 1 else 0)
                    put("verified_type", u.verifiedType); put("avatar_color", u.avatarColor)
                })
            }
            seed.posts.forEach { p ->
                db.insert("seed_posts", null, ContentValues().apply {
                    put("id", p.id); put("user_id", p.userId); put("content", p.content)
                    put("image_urls", gson.toJson(p.imageUrls)); put("video_url", p.videoUrl)
                    put("repost_count", p.repostCount); put("comment_count", p.commentCount)
                    put("like_count", p.likeCount); put("created_at", p.createdAt)
                    put("source", p.source); put("topic", p.topic); put("category", p.category)
                    put("is_video", if (p.isVideo) 1 else 0); put("video_category", p.videoCategory)
                    put("resource_version", 1); put("updated_at", "")
                })
            }
            seed.comments.forEach { c ->
                db.insert("seed_comments", null, ContentValues().apply {
                    put("id", c.id); put("post_id", c.postId); put("user_id", c.userId)
                    put("content", c.content); put("like_count", c.likeCount)
                    put("created_at", c.createdAt); put("ip_location", c.ipLocation)
                })
            }
            seed.hotSearches.forEach { h ->
                db.insert("seed_hot_searches", null, ContentValues().apply {
                    put("rank", h.rank); put("entry_id", "seed-hot-${h.rank}"); put("title", h.title)
                    put("tag", h.tag); put("view_count", h.viewCount)
                    put("resource_version", 1); put("updated_at", "")
                })
            }
            seed.topics.forEach { t ->
                db.insert("seed_topics", null, ContentValues().apply {
                    put("id", t.id); put("name", t.name)
                    put("discussion_count", t.discussionCount); put("read_count", t.readCount)
                    put("description", t.description)
                })
            }
            seed.notifications.forEach { n ->
                db.insert("seed_notifications", null, ContentValues().apply {
                    put("id", n.id); put("type", n.type); put("from_user_id", n.fromUserId)
                    put("target_id", n.targetId); put("content", n.content)
                    put("created_at", n.createdAt)
                })
            }
            seed.conversations.forEach { conv ->
                db.insert("seed_conversations", null, ContentValues().apply {
                    put("user_id", conv.userId)
                })
                conv.messages.forEach { m ->
                    db.insert("seed_dm_messages", null, ContentValues().apply {
                        put("user_id", conv.userId); put("id", m.id)
                        put("from_me", if (m.fromMe) 1 else 0)
                        put("content", m.content); put("created_at", m.createdAt)
                    })
                }
            }
            seed.feedItems.forEach { f ->
                db.insert("seed_feed_items", null, ContentValues().apply {
                    put("id", f.id); put("post_id", f.postId); put("reason", f.reason)
                })
            }
            seed.hotQuestions.forEach { q ->
                db.insert("seed_hot_questions", null, ContentValues().apply {
                    put("id", q.id); put("question", q.question)
                    put("answer_count", q.answerCount); put("view_count", q.viewCount)
                })
            }
            seed.hotReposts.forEach { r ->
                db.insert("seed_hot_reposts", null, ContentValues().apply {
                    put("id", r.id); put("user_id", r.userId); put("content", r.content)
                    put("repost_count", r.repostCount); put("created_at", r.createdAt)
                })
            }
            seed.vPublishes.forEach { v ->
                db.insert("seed_v_publishes", null, ContentValues().apply {
                    put("id", v.id); put("user_id", v.userId); put("content", v.content)
                    put("like_count", v.likeCount); put("created_at", v.createdAt)
                })
            }
            seed.trendItems.forEach { t ->
                db.insert("seed_trend_items", null, ContentValues().apply {
                    put("id", t.id); put("keyword", t.keyword)
                    put("index_value", t.indexValue); put("trend", t.trend)
                    put("change", t.change)
                })
            }
            seed.groups.forEach { g ->
                db.insert("seed_groups", null, ContentValues().apply {
                    put("id", g.id); put("name", g.name); put("member_count", g.memberCount)
                    put("description", g.description); put("category", g.category)
                })
            }
            seed.activities.forEach { a ->
                db.insert("seed_activities", null, ContentValues().apply {
                    put("id", a.id); put("user_id", a.userId); put("content", a.content)
                    put("created_at", a.createdAt); put("type", a.type)
                })
            }
            db.insert("seed_kv", null, ContentValues().apply {
                put("key", "settings"); put("value", gson.toJson(seed.settings))
            })
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun readSeedData(): SeedData {
        val gson = Gson()
        val stringListType = object : TypeToken<List<String>>() {}.type
        val db = readableDatabase
        val users = mutableListOf<User>()
        db.rawQuery("SELECT id, nickname, avatar_url, bio, followers_count, following_count, likes_received_count, ip_location, is_verified, verified_type, avatar_color FROM seed_users ORDER BY id", null).use { c ->
            while (c.moveToNext()) users.add(User(c.getInt(0), c.getString(1), c.getString(2), c.getString(3),
                c.getLong(4), c.getInt(5), c.getLong(6), c.getString(7), c.getInt(8) != 0, c.getString(9), c.getString(10)))
        }
        val posts = mutableListOf<Post>()
        db.rawQuery("SELECT id, user_id, content, image_urls, video_url, repost_count, comment_count, like_count, created_at, source, topic, category, is_video, video_category FROM seed_posts ORDER BY id", null).use { c ->
            while (c.moveToNext()) posts.add(Post(c.getInt(0), c.getInt(1), c.getString(2),
                gson.fromJson(c.getString(3), stringListType), c.getString(4),
                c.getInt(5), c.getInt(6), c.getInt(7), c.getString(8), c.getString(9),
                c.getString(10), c.getString(11), c.getInt(12) != 0, c.getString(13)))
        }
        val comments = mutableListOf<Comment>()
        db.rawQuery("SELECT id, post_id, user_id, content, like_count, created_at, ip_location FROM seed_comments ORDER BY _id", null).use { c ->
            while (c.moveToNext()) comments.add(Comment(c.getInt(0), c.getInt(1), c.getInt(2), c.getString(3),
                c.getInt(4), c.getString(5), c.getString(6)))
        }
        val hotSearches = mutableListOf<HotSearch>()
        db.rawQuery("SELECT rank, title, tag, view_count FROM seed_hot_searches ORDER BY rank", null).use { c ->
            while (c.moveToNext()) hotSearches.add(HotSearch(c.getInt(0), c.getString(1), c.getString(2), c.getLong(3)))
        }
        val topics = mutableListOf<Topic>()
        db.rawQuery("SELECT id, name, discussion_count, read_count, description FROM seed_topics ORDER BY id", null).use { c ->
            while (c.moveToNext()) topics.add(Topic(c.getInt(0), c.getString(1), c.getLong(2), c.getLong(3), c.getString(4)))
        }
        val notifications = mutableListOf<Notification>()
        db.rawQuery("SELECT id, type, from_user_id, target_id, content, created_at FROM seed_notifications ORDER BY id", null).use { c ->
            while (c.moveToNext()) notifications.add(Notification(c.getInt(0), c.getString(1), c.getInt(2), c.getInt(3), c.getString(4), c.getString(5)))
        }
        val conversations = mutableListOf<Conversation>()
        db.rawQuery("SELECT user_id FROM seed_conversations ORDER BY user_id", null).use { c ->
            while (c.moveToNext()) {
                val userId = c.getInt(0)
                val messages = mutableListOf<DirectMessage>()
                db.rawQuery("SELECT id, from_me, content, created_at FROM seed_dm_messages WHERE user_id=? ORDER BY id",
                    arrayOf(userId.toString())).use { mc ->
                    while (mc.moveToNext()) messages.add(DirectMessage(mc.getInt(0), mc.getInt(1) != 0, mc.getString(2), mc.getString(3)))
                }
                conversations.add(Conversation(userId, messages))
            }
        }
        val feedItems = mutableListOf<FeedItem>()
        db.rawQuery("SELECT id, post_id, reason FROM seed_feed_items ORDER BY id", null).use { c ->
            while (c.moveToNext()) feedItems.add(FeedItem(c.getInt(0), c.getInt(1), c.getString(2)))
        }
        val hotQuestions = mutableListOf<HotQuestion>()
        db.rawQuery("SELECT id, question, answer_count, view_count FROM seed_hot_questions ORDER BY id", null).use { c ->
            while (c.moveToNext()) hotQuestions.add(HotQuestion(c.getInt(0), c.getString(1), c.getInt(2), c.getLong(3)))
        }
        val hotReposts = mutableListOf<HotRepost>()
        db.rawQuery("SELECT id, user_id, content, repost_count, created_at FROM seed_hot_reposts ORDER BY id", null).use { c ->
            while (c.moveToNext()) hotReposts.add(HotRepost(c.getInt(0), c.getInt(1), c.getString(2), c.getInt(3), c.getString(4)))
        }
        val vPublishes = mutableListOf<VPublish>()
        db.rawQuery("SELECT id, user_id, content, like_count, created_at FROM seed_v_publishes ORDER BY id", null).use { c ->
            while (c.moveToNext()) vPublishes.add(VPublish(c.getInt(0), c.getInt(1), c.getString(2), c.getInt(3), c.getString(4)))
        }
        val trendItems = mutableListOf<TrendItem>()
        db.rawQuery("SELECT id, keyword, index_value, trend, change FROM seed_trend_items ORDER BY id", null).use { c ->
            while (c.moveToNext()) trendItems.add(TrendItem(c.getInt(0), c.getString(1), c.getLong(2), c.getString(3), c.getString(4)))
        }
        val groups = mutableListOf<WeiboGroup>()
        db.rawQuery("SELECT id, name, member_count, description, category FROM seed_groups ORDER BY id", null).use { c ->
            while (c.moveToNext()) groups.add(WeiboGroup(c.getInt(0), c.getString(1), c.getInt(2), c.getString(3), c.getString(4)))
        }
        val activities = mutableListOf<UserActivity>()
        db.rawQuery("SELECT id, user_id, content, created_at, type FROM seed_activities ORDER BY id", null).use { c ->
            while (c.moveToNext()) activities.add(UserActivity(c.getInt(0), c.getInt(1), c.getString(2), c.getString(3), c.getString(4)))
        }
        var settings: AppSettings? = null
        db.rawQuery("SELECT value FROM seed_kv WHERE key='settings'", null).use { c ->
            if (c.moveToFirst()) settings = gson.fromJson(c.getString(0), AppSettings::class.java)
        }
        return SeedData(users, posts, comments, hotSearches, topics, notifications, conversations,
            feedItems, settings ?: AppSettings(), hotQuestions, hotReposts, vPublishes, trendItems,
            groups, activities)
    }

    data class WorldEventResult(
        val outcome: String,
        val reason: String? = null,
        val targetKey: String? = null,
        val resourceVersion: Int? = null,
        val notificationTitle: String? = null
    )

    private data class LedgerEntry(
        val eventType: String,
        val targetKey: String,
        val payload: String
    )

    fun applyNewPostEvent(
        eventId: String,
        postId: Int,
        userId: Int,
        content: String,
        topic: String?,
        createdAt: String,
        logicalTs: Long,
        payload: String
    ): WorldEventResult {
        val targetKey = postId.toString()
        val db = writableDatabase
        db.beginTransaction()
        try {
            replayResult(db, eventId, "post", targetKey, payload)?.let { replay ->
                writeWorldAttempt(db, "post", eventId, targetKey, payload, replay.outcome, replay.reason, logicalTs)
                db.setTransactionSuccessful()
                return replay
            }
            val cleanContent = content.trim()
            val cleanTopic = topic?.trim()?.takeIf { it.isNotEmpty() }
            if (postId <= 0) return rejectNewEvent(db, "post", eventId, targetKey, payload, "invalid_post_id", logicalTs)
                .also { db.setTransactionSuccessful() }
            if (cleanContent.isEmpty()) return rejectNewEvent(db, "post", eventId, targetKey, payload, "empty_content", logicalTs)
                .also { db.setTransactionSuccessful() }
            if (cleanContent.length > 2000) return rejectNewEvent(db, "post", eventId, targetKey, payload, "content_too_long", logicalTs)
                .also { db.setTransactionSuccessful() }
            if ((cleanTopic?.length ?: 0) > 100) return rejectNewEvent(db, "post", eventId, targetKey, payload, "topic_too_long", logicalTs)
                .also { db.setTransactionSuccessful() }
            val author = db.rawQuery("SELECT nickname FROM seed_users WHERE id=? LIMIT 1", arrayOf(userId.toString())).use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: return rejectNewEvent(db, "post", eventId, targetKey, payload, "author_not_found", logicalTs)
                .also { db.setTransactionSuccessful() }
            val postExists = db.rawQuery("SELECT 1 FROM seed_posts WHERE id=? LIMIT 1", arrayOf(postId.toString())).use { it.moveToFirst() }
            if (postExists) return rejectNewEvent(db, "post", eventId, targetKey, payload, "post_id_exists", logicalTs)
                .also { db.setTransactionSuccessful() }

            db.insertOrThrow("seed_posts", null, ContentValues().apply {
                put("id", postId); put("user_id", userId); put("content", cleanContent)
                put("image_urls", "[]"); put("created_at", createdAt)
                put("source", "微博 weibo.com"); put("topic", cleanTopic); put("category", "推荐")
                put("resource_version", 1); put("updated_at", logicalTs.toString())
            })
            val feedId = db.rawQuery("SELECT COALESCE(MIN(id), 1) - 1 FROM seed_feed_items", null).use { c ->
                if (c.moveToFirst()) c.getInt(0) else 0
            }
            db.insertOrThrow("seed_feed_items", null, ContentValues().apply {
                put("id", feedId); put("post_id", postId); put("reason", "world_event")
            })
            recordNewEvent(db, "post", eventId, targetKey, payload, "accepted", null, logicalTs)
            db.setTransactionSuccessful()
            return WorldEventResult("accepted", targetKey = targetKey, resourceVersion = 1, notificationTitle = author)
        } finally {
            db.endTransaction()
        }
    }

    fun applyHotSearchEvent(
        eventId: String,
        hotSearchId: String,
        title: String,
        tag: String,
        viewCount: Long,
        logicalTs: Long,
        payload: String
    ): WorldEventResult {
        val targetKey = hotSearchId.trim()
        val db = writableDatabase
        db.beginTransaction()
        try {
            replayResult(db, eventId, "hot_search", targetKey, payload)?.let { replay ->
                writeWorldAttempt(db, "hot_search", eventId, targetKey, payload, replay.outcome, replay.reason, logicalTs)
                db.setTransactionSuccessful()
                return replay
            }
            val cleanTitle = title.trim()
            val cleanTag = tag.trim()
            if (targetKey.isEmpty() || targetKey.length > 100) return rejectNewEvent(db, "hot_search", eventId, targetKey, payload, "invalid_hot_search_id", logicalTs)
                .also { db.setTransactionSuccessful() }
            if (cleanTitle.isEmpty()) return rejectNewEvent(db, "hot_search", eventId, targetKey, payload, "empty_title", logicalTs)
                .also { db.setTransactionSuccessful() }
            if (cleanTitle.length > 100) return rejectNewEvent(db, "hot_search", eventId, targetKey, payload, "title_too_long", logicalTs)
                .also { db.setTransactionSuccessful() }
            if (cleanTag !in setOf("", "新", "热", "沸", "爆")) return rejectNewEvent(db, "hot_search", eventId, targetKey, payload, "invalid_tag", logicalTs)
                .also { db.setTransactionSuccessful() }
            if (viewCount < 0) return rejectNewEvent(db, "hot_search", eventId, targetKey, payload, "invalid_view_count", logicalTs)
                .also { db.setTransactionSuccessful() }
            val duplicateEntry = db.rawQuery(
                "SELECT CASE WHEN entry_id=? THEN 'id' WHEN title=? THEN 'title' END FROM seed_hot_searches WHERE entry_id=? OR title=? LIMIT 1",
                arrayOf(targetKey, cleanTitle, targetKey, cleanTitle)
            ).use { c -> if (c.moveToFirst()) c.getString(0) else null }
            if (duplicateEntry != null) return rejectNewEvent(
                db, "hot_search", eventId, targetKey, payload,
                if (duplicateEntry == "id") "hot_search_id_exists" else "title_already_ranked", logicalTs
            ).also { db.setTransactionSuccessful() }

            data class HotRow(
                val entryId: String,
                val title: String,
                val tag: String,
                val viewCount: Long,
                val resourceVersion: Int
            )
            val rows = mutableListOf<HotRow>()
            db.rawQuery(
                "SELECT entry_id, title, tag, view_count, resource_version FROM seed_hot_searches ORDER BY rank",
                null
            ).use { c ->
                while (c.moveToNext()) rows.add(HotRow(c.getString(0), c.getString(1), c.getString(2), c.getLong(3), c.getInt(4)))
            }
            val capacity = rows.size
            if (capacity == 0) return rejectNewEvent(db, "hot_search", eventId, targetKey, payload, "empty_hot_search_baseline", logicalTs)
                .also { db.setTransactionSuccessful() }
            db.delete("seed_hot_searches", null, null)
            rows.take(capacity - 1).forEachIndexed { index, row ->
                db.insertOrThrow("seed_hot_searches", null, ContentValues().apply {
                    put("rank", index + 2); put("entry_id", row.entryId); put("title", row.title)
                    put("tag", row.tag); put("view_count", row.viewCount)
                    put("resource_version", row.resourceVersion + 1); put("updated_at", logicalTs.toString())
                })
            }
            db.insertOrThrow("seed_hot_searches", null, ContentValues().apply {
                put("rank", 1); put("entry_id", targetKey); put("title", cleanTitle)
                put("tag", cleanTag); put("view_count", viewCount)
                put("resource_version", 1); put("updated_at", logicalTs.toString())
            })
            recordNewEvent(db, "hot_search", eventId, targetKey, payload, "accepted", null, logicalTs)
            db.setTransactionSuccessful()
            return WorldEventResult("accepted", targetKey = targetKey, resourceVersion = 1, notificationTitle = "微博热搜")
        } finally {
            db.endTransaction()
        }
    }

    private fun replayResult(
        db: SQLiteDatabase,
        eventId: String,
        eventType: String,
        targetKey: String,
        payload: String
    ): WorldEventResult? {
        val existing = db.rawQuery(
            "SELECT event_type, target_key, payload FROM world_event_ledger WHERE event_id=?",
            arrayOf(eventId)
        ).use { c ->
            if (c.moveToFirst()) LedgerEntry(c.getString(0), c.getString(1), c.getString(2)) else null
        } ?: return null
        return if (existing.eventType == eventType && existing.targetKey == targetKey && existing.payload == payload) {
            WorldEventResult("duplicate", "event_replayed", targetKey)
        } else {
            WorldEventResult("rejected", "event_id_payload_mismatch", targetKey)
        }
    }

    private fun rejectNewEvent(
        db: SQLiteDatabase,
        eventType: String,
        eventId: String,
        targetKey: String,
        payload: String,
        reason: String,
        logicalTs: Long
    ): WorldEventResult {
        recordNewEvent(db, eventType, eventId, targetKey, payload, "rejected", reason, logicalTs)
        return WorldEventResult("rejected", reason, targetKey)
    }

    private fun recordNewEvent(
        db: SQLiteDatabase,
        eventType: String,
        eventId: String,
        targetKey: String,
        payload: String,
        outcome: String,
        reason: String?,
        logicalTs: Long
    ) {
        db.insertOrThrow("world_event_ledger", null, ContentValues().apply {
            put("event_id", eventId); put("event_type", eventType); put("target_key", targetKey)
            put("payload", payload); put("outcome", outcome); put("reason", reason)
            put("created_at", logicalTs.toString())
        })
        writeWorldAttempt(db, eventType, eventId, targetKey, payload, outcome, reason, logicalTs)
    }

    private fun writeWorldAttempt(
        db: SQLiteDatabase,
        eventType: String,
        eventId: String,
        targetKey: String,
        payload: String,
        outcome: String,
        reason: String?,
        logicalTs: Long
    ) {
        val resultPayload = try {
            JSONObject(payload)
        } catch (_: Exception) {
            JSONObject().put("input", payload)
        }.put("result", outcome).apply {
            if (reason != null) put("reason", reason)
        }.toString()
        val numericTarget = if (eventType == "post") targetKey.toIntOrNull() else null
        db.insertOrThrow("event_log", null, ContentValues().apply {
            put("event_type", if (eventType == "post") "inject_new_post" else "inject_hot_search")
            put("target_type", eventType); put("target_id", numericTarget); put("target_key", targetKey)
            put("event_id", eventId); put("result", outcome); put("payload", resultPayload)
            put("created_at", logicalTs.toString())
        })
    }
}
