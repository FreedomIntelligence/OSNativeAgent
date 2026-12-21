package com.phoneuse.mqq.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import com.google.gson.Gson
import org.json.JSONObject

class QQDatabase(context: Context, databaseName: String = DB_NAME) : SQLiteOpenHelper(context, databaseName, null, DB_VERSION) {

    companion object {
        const val DB_NAME = "qq.db"
        // v6 adds durable incoming-message idempotency and conversation versions.
        const val DB_VERSION = 7
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                conversation_id INTEGER NOT NULL,
                conversation_name TEXT NOT NULL,
                content TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_likes (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                target_type TEXT NOT NULL,
                target_id INTEGER NOT NULL,
                target_name TEXT,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_comments (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                target_type TEXT NOT NULL,
                target_id INTEGER NOT NULL,
                content TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_collections (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                target_type TEXT NOT NULL,
                target_id INTEGER NOT NULL,
                content TEXT NOT NULL,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_posts (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                content TEXT NOT NULL,
                topic TEXT,
                location TEXT,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_friends (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                target_id INTEGER NOT NULL,
                target_name TEXT NOT NULL,
                message TEXT,
                status TEXT NOT NULL DEFAULT 'pending',
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS event_log (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                event_type TEXT NOT NULL,
                target_type TEXT,
                target_id INTEGER,
                event_id TEXT,
                result TEXT,
                payload TEXT,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS user_conversations (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                type TEXT NOT NULL DEFAULT 'group',
                avatar_emoji TEXT NOT NULL DEFAULT '👥',
                last_message TEXT NOT NULL DEFAULT '',
                member_ids TEXT NOT NULL DEFAULT '',
                contact_id INTEGER,
                created_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS read_conversations (
                conversation_id INTEGER PRIMARY KEY,
                read_at TEXT NOT NULL
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS world_event_ledger (
                event_id TEXT PRIMARY KEY,
                event_type TEXT NOT NULL,
                target_id INTEGER NOT NULL,
                payload TEXT NOT NULL,
                outcome TEXT NOT NULL,
                reason TEXT,
                created_at TEXT NOT NULL
            )
        """)
        createSeedTables(db)
        db.execSQL("CREATE INDEX IF NOT EXISTS conversation_message_timeline ON user_messages(conversation_id,id)")
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS private_contact_identity ON user_conversations(contact_id) WHERE type='private'")
    }

    // -- Baseline seed tables (added by DMW C2 adaptation, see ADAPTATION.md) --
    private fun createSeedTables(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_contacts (
                id INTEGER PRIMARY KEY,
                nickname TEXT NOT NULL,
                qq_number TEXT NOT NULL,
                signature TEXT NOT NULL DEFAULT '',
                gender TEXT NOT NULL DEFAULT '',
                age INTEGER NOT NULL DEFAULT 0,
                constellation TEXT NOT NULL DEFAULT '',
                location TEXT NOT NULL DEFAULT '',
                online_status TEXT NOT NULL DEFAULT '',
                avatar_emoji TEXT NOT NULL DEFAULT '',
                group_name TEXT NOT NULL DEFAULT '',
                level INTEGER NOT NULL DEFAULT 0
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_groups (
                id INTEGER PRIMARY KEY,
                name TEXT NOT NULL,
                member_count INTEGER NOT NULL DEFAULT 0,
                announcement TEXT NOT NULL DEFAULT '',
                avatar_emoji TEXT NOT NULL DEFAULT '',
                created_date TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_conversations (
                id INTEGER PRIMARY KEY,
                contact_id INTEGER NOT NULL DEFAULT 0,
                group_id INTEGER NOT NULL DEFAULT 0,
                type TEXT NOT NULL,
                name TEXT NOT NULL,
                last_message TEXT NOT NULL DEFAULT '',
                time TEXT NOT NULL DEFAULT '',
                unread INTEGER NOT NULL DEFAULT 0,
                avatar_emoji TEXT NOT NULL DEFAULT '',
                is_muted INTEGER NOT NULL DEFAULT 0,
                is_pinned INTEGER NOT NULL DEFAULT 0,
                resource_version INTEGER NOT NULL DEFAULT 1,
                updated_at TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_messages (
                conversation_id INTEGER NOT NULL,
                id INTEGER NOT NULL,
                sender_id INTEGER NOT NULL DEFAULT 0,
                sender_name TEXT NOT NULL DEFAULT '',
                content TEXT NOT NULL,
                time TEXT NOT NULL DEFAULT '',
                is_self INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL DEFAULT 0,
                PRIMARY KEY (conversation_id, id)
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_qzone_posts (
                id INTEGER PRIMARY KEY,
                user_id INTEGER NOT NULL DEFAULT 0,
                user_name TEXT NOT NULL DEFAULT '',
                content TEXT NOT NULL DEFAULT '',
                image_desc TEXT NOT NULL DEFAULT '',
                time TEXT NOT NULL DEFAULT '',
                like_count INTEGER NOT NULL DEFAULT 0,
                comment_count INTEGER NOT NULL DEFAULT 0,
                share_count INTEGER NOT NULL DEFAULT 0
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_qzone_comments (
                _id INTEGER PRIMARY KEY AUTOINCREMENT,
                id INTEGER NOT NULL DEFAULT 0,
                post_id INTEGER NOT NULL DEFAULT 0,
                user_name TEXT NOT NULL DEFAULT '',
                content TEXT NOT NULL DEFAULT '',
                time TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_friend_groups (
                id INTEGER PRIMARY KEY,
                name TEXT NOT NULL,
                contact_ids TEXT NOT NULL DEFAULT ''
            )
        """)
        db.execSQL("""
            CREATE TABLE IF NOT EXISTS seed_channels (
                id INTEGER PRIMARY KEY,
                name TEXT NOT NULL,
                description TEXT NOT NULL DEFAULT '',
                member_count INTEGER NOT NULL DEFAULT 0,
                avatar_emoji TEXT NOT NULL DEFAULT '',
                category TEXT NOT NULL DEFAULT ''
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
        db.execSQL("DROP TABLE IF EXISTS seed_contacts")
        db.execSQL("DROP TABLE IF EXISTS seed_groups")
        db.execSQL("DROP TABLE IF EXISTS seed_conversations")
        db.execSQL("DROP TABLE IF EXISTS seed_messages")
        db.execSQL("DROP TABLE IF EXISTS seed_qzone_posts")
        db.execSQL("DROP TABLE IF EXISTS seed_qzone_comments")
        db.execSQL("DROP TABLE IF EXISTS seed_friend_groups")
        db.execSQL("DROP TABLE IF EXISTS seed_channels")
        db.execSQL("DROP TABLE IF EXISTS seed_kv")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion == 6) {
            db.execSQL("ALTER TABLE user_conversations ADD COLUMN contact_id INTEGER")
            db.execSQL("ALTER TABLE seed_messages ADD COLUMN created_at INTEGER NOT NULL DEFAULT 0")
            // Historical HH:mm-only records have no reliable epoch. Keep them
            // before new messages rather than inventing a host-clock timestamp.
            db.execSQL("CREATE INDEX conversation_message_timeline ON user_messages(conversation_id,id)")
            db.execSQL("CREATE UNIQUE INDEX private_contact_identity ON user_conversations(contact_id) WHERE type='private'")
            return
        }
        db.execSQL("DROP TABLE IF EXISTS user_messages")
        db.execSQL("DROP TABLE IF EXISTS user_likes")
        db.execSQL("DROP TABLE IF EXISTS user_comments")
        db.execSQL("DROP TABLE IF EXISTS user_collections")
        db.execSQL("DROP TABLE IF EXISTS user_posts")
        db.execSQL("DROP TABLE IF EXISTS user_friends")
        db.execSQL("DROP TABLE IF EXISTS event_log")
        db.execSQL("DROP TABLE IF EXISTS user_conversations")
        db.execSQL("DROP TABLE IF EXISTS read_conversations")
        db.execSQL("DROP TABLE IF EXISTS world_event_ledger")
        dropSeedTables(db)
        onCreate(db)
    }

    // ===== Baseline seed / reset / inject (added by DMW C2 adaptation, see ADAPTATION.md) =====

    fun isSeeded(): Boolean {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT COUNT(*) FROM seed_conversations", null)
        val seeded = cursor.moveToFirst() && cursor.getInt(0) > 0
        cursor.close()
        return seeded
    }

    /** Wipes every user-generated and baseline table (baseline is re-inserted by caller). */
    fun clearAllData() {
        val db = writableDatabase
        listOf(
            "user_messages", "user_likes", "user_comments", "user_collections",
            "user_posts", "user_friends", "event_log", "user_conversations",
            "read_conversations", "world_event_ledger", "seed_contacts", "seed_groups", "seed_conversations",
            "seed_messages", "seed_qzone_posts", "seed_qzone_comments",
            "seed_friend_groups", "seed_channels", "seed_kv"
        ).forEach { db.delete(it, null, null) }
    }

    fun insertBaseline(seed: SeedData) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            seed.contacts.forEach { c ->
                db.insert("seed_contacts", null, ContentValues().apply {
                    put("id", c.id); put("nickname", c.nickname); put("qq_number", c.qqNumber)
                    put("signature", c.signature); put("gender", c.gender); put("age", c.age)
                    put("constellation", c.constellation); put("location", c.location)
                    put("online_status", c.onlineStatus); put("avatar_emoji", c.avatarEmoji)
                    put("group_name", c.groupName); put("level", c.level)
                })
            }
            seed.groups.forEach { g ->
                db.insert("seed_groups", null, ContentValues().apply {
                    put("id", g.id); put("name", g.name); put("member_count", g.memberCount)
                    put("announcement", g.announcement); put("avatar_emoji", g.avatarEmoji)
                    put("created_date", g.createdDate)
                })
            }
            seed.conversations.forEach { c ->
                db.insert("seed_conversations", null, ContentValues().apply {
                    put("id", c.id); put("contact_id", c.contactId); put("group_id", c.groupId)
                    put("type", c.type); put("name", c.name); put("last_message", c.lastMessage)
                    put("time", c.time); put("unread", c.unread); put("avatar_emoji", c.avatarEmoji)
                    put("is_muted", if (c.isMuted) 1 else 0); put("is_pinned", if (c.isPinned) 1 else 0)
                })
            }
            seed.messages.forEach { (convId, msgs) ->
                msgs.forEach { m ->
                    db.insert("seed_messages", null, ContentValues().apply {
                        put("conversation_id", convId.toInt()); put("id", m.id)
                        put("sender_id", m.senderId); put("sender_name", m.senderName)
                        put("content", m.content); put("time", m.time)
                        put("is_self", if (m.isSelf) 1 else 0)
                    })
                }
            }
            seed.qzone_posts.forEach { p ->
                db.insert("seed_qzone_posts", null, ContentValues().apply {
                    put("id", p.id); put("user_id", p.userId); put("user_name", p.userName)
                    put("content", p.content); put("image_desc", p.imageDesc); put("time", p.time)
                    put("like_count", p.likeCount); put("comment_count", p.commentCount)
                    put("share_count", p.shareCount)
                })
            }
            seed.qzone_comments.forEach { cm ->
                db.insert("seed_qzone_comments", null, ContentValues().apply {
                    put("id", cm.id); put("post_id", cm.postId); put("user_name", cm.userName)
                    put("content", cm.content); put("time", cm.time)
                })
            }
            seed.friend_groups.forEach { fg ->
                db.insert("seed_friend_groups", null, ContentValues().apply {
                    put("id", fg.id); put("name", fg.name)
                    put("contact_ids", fg.contactIds.joinToString(","))
                })
            }
            seed.channels.forEach { ch ->
                db.insert("seed_channels", null, ContentValues().apply {
                    put("id", ch.id); put("name", ch.name); put("description", ch.description)
                    put("member_count", ch.memberCount); put("avatar_emoji", ch.avatarEmoji)
                    put("category", ch.category)
                })
            }
            db.insert("seed_kv", null, ContentValues().apply {
                put("key", "current_user"); put("value", Gson().toJson(seed.current_user))
            })
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    fun readSeedData(): SeedData {
        val db = readableDatabase
        val contacts = mutableListOf<Contact>()
        db.rawQuery("SELECT id, nickname, qq_number, signature, gender, age, constellation, location, online_status, avatar_emoji, group_name, level FROM seed_contacts ORDER BY id", null).use { c ->
            while (c.moveToNext()) contacts.add(Contact(c.getInt(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4), c.getInt(5), c.getString(6), c.getString(7), c.getString(8), c.getString(9), c.getString(10), c.getInt(11)))
        }
        val groups = mutableListOf<QQGroup>()
        db.rawQuery("SELECT id, name, member_count, announcement, avatar_emoji, created_date FROM seed_groups ORDER BY id", null).use { c ->
            while (c.moveToNext()) groups.add(QQGroup(c.getInt(0), c.getString(1), c.getInt(2), c.getString(3), c.getString(4), c.getString(5)))
        }
        val conversations = mutableListOf<Conversation>()
        db.rawQuery("SELECT id, contact_id, group_id, type, name, last_message, time, unread, avatar_emoji, is_muted, is_pinned FROM seed_conversations ORDER BY id", null).use { c ->
            while (c.moveToNext()) conversations.add(Conversation(c.getInt(0), c.getInt(1), c.getInt(2), c.getString(3), c.getString(4), c.getString(5), c.getString(6), c.getInt(7), c.getString(8), c.getInt(9) != 0, c.getInt(10) != 0))
        }
        val messages = mutableMapOf<String, MutableList<Message>>()
        db.rawQuery("SELECT conversation_id, id, sender_id, sender_name, content, time, is_self FROM seed_messages ORDER BY conversation_id, id", null).use { c ->
            while (c.moveToNext()) {
                messages.getOrPut(c.getInt(0).toString()) { mutableListOf() }
                    .add(Message(c.getInt(1), c.getInt(2), c.getString(3), c.getString(4), c.getString(5), c.getInt(6) != 0))
            }
        }
        val posts = mutableListOf<QZonePost>()
        db.rawQuery("SELECT id, user_id, user_name, content, image_desc, time, like_count, comment_count, share_count FROM seed_qzone_posts ORDER BY id", null).use { c ->
            while (c.moveToNext()) posts.add(QZonePost(c.getInt(0), c.getInt(1), c.getString(2), c.getString(3), c.getString(4), c.getString(5), c.getInt(6), c.getInt(7), c.getInt(8)))
        }
        val comments = mutableListOf<QZoneComment>()
        db.rawQuery("SELECT id, post_id, user_name, content, time FROM seed_qzone_comments ORDER BY _id", null).use { c ->
            while (c.moveToNext()) comments.add(QZoneComment(c.getInt(0), c.getInt(1), c.getString(2), c.getString(3), c.getString(4)))
        }
        val friendGroups = mutableListOf<FriendGroup>()
        db.rawQuery("SELECT id, name, contact_ids FROM seed_friend_groups ORDER BY id", null).use { c ->
            while (c.moveToNext()) friendGroups.add(FriendGroup(c.getInt(0), c.getString(1),
                c.getString(2).split(",").filter { it.isNotBlank() }.map { it.toInt() }))
        }
        val channels = mutableListOf<Channel>()
        db.rawQuery("SELECT id, name, description, member_count, avatar_emoji, category FROM seed_channels ORDER BY id", null).use { c ->
            while (c.moveToNext()) channels.add(Channel(c.getInt(0), c.getString(1), c.getString(2), c.getInt(3), c.getString(4), c.getString(5)))
        }
        var currentUser: CurrentUser? = null
        db.rawQuery("SELECT value FROM seed_kv WHERE key='current_user'", null).use { c ->
            if (c.moveToFirst()) currentUser = Gson().fromJson(c.getString(0), CurrentUser::class.java)
        }
        return SeedData(contacts, groups, conversations, messages, posts, comments, friendGroups,
            currentUser ?: CurrentUser("", "", "", "", 0, "", "", 0, ""),
            channels)
    }

    fun isConversationMuted(conversationId: Int): Boolean = readableDatabase.rawQuery(
        "SELECT is_muted FROM seed_conversations WHERE id=?",
        arrayOf(conversationId.toString())
    ).use { it.moveToFirst() && it.getInt(0) != 0 }

    fun isGroupMuted(groupId: Int): Boolean = readableDatabase.rawQuery(
        "SELECT is_muted FROM seed_conversations WHERE group_id=? AND type='group' LIMIT 1",
        arrayOf(groupId.toString())
    ).use { it.moveToFirst() && it.getInt(0) != 0 }

    fun setGroupMuted(groupId: Int, muted: Boolean) {
        writableDatabase.execSQL(
            "UPDATE seed_conversations SET is_muted=? WHERE group_id=? AND type='group'",
            arrayOf(if (muted) 1 else 0, groupId)
        )
        WorldBus.bump()
    }

    data class IncomingMessageResult(
        val outcome: String,
        val reason: String? = null,
        val conversationId: Int? = null,
        val messageId: Int? = null,
        val resourceVersion: Int? = null,
        val senderName: String? = null
    )

    private data class LedgerEntry(
        val eventType: String,
        val targetId: Int,
        val payload: String
    )

    private data class ConversationTarget(
        val id: Int,
        val type: String,
        val contactId: Int,
        val resourceVersion: Int
    )

    fun applyIncomingMessageEvent(
        eventId: String,
        conversationId: Int,
        senderId: Int,
        requestedSenderName: String?,
        content: String,
        displayTime: String,
        logicalTs: Long,
        payload: String
    ): IncomingMessageResult {
        val db = writableDatabase
        db.beginTransaction()
        try {
            replayResult(db, eventId, conversationId, payload)?.let { replay ->
                writeWorldAttempt(db, eventId, conversationId, payload, replay.outcome, replay.reason, logicalTs)
                db.setTransactionSuccessful()
                return replay
            }
            val cleanContent = content.trim()
            if (cleanContent.isEmpty()) {
                return rejectNewEvent(db, eventId, conversationId, payload, "empty_content", logicalTs)
                    .also { db.setTransactionSuccessful() }
            }
            if (cleanContent.length > 2000) {
                return rejectNewEvent(db, eventId, conversationId, payload, "content_too_long", logicalTs)
                    .also { db.setTransactionSuccessful() }
            }
            val target = readConversationTarget(db, conversationId)
                ?: return rejectNewEvent(db, eventId, conversationId, payload, "conversation_not_found", logicalTs)
                    .also { db.setTransactionSuccessful() }
            val canonicalSenderName = readContactName(db, senderId)
                ?: return rejectNewEvent(db, eventId, conversationId, payload, "sender_not_found", logicalTs)
                    .also { db.setTransactionSuccessful() }
            if (target.type == "friend" && target.contactId != senderId) {
                return rejectNewEvent(db, eventId, conversationId, payload, "sender_conversation_mismatch", logicalTs)
                    .also { db.setTransactionSuccessful() }
            }
            val suppliedName = requestedSenderName?.trim()?.takeIf { it.isNotEmpty() }
            if (suppliedName != null && suppliedName != canonicalSenderName) {
                return rejectNewEvent(db, eventId, conversationId, payload, "sender_name_mismatch", logicalTs)
                    .also { db.setTransactionSuccessful() }
            }

            val nextId = db.rawQuery(
                "SELECT COALESCE(MAX(id), 0) + 1 FROM seed_messages WHERE conversation_id=?",
                arrayOf(conversationId.toString())
            ).use { cursor -> if (cursor.moveToFirst()) cursor.getInt(0) else 1 }
            db.insertOrThrow("seed_messages", null, ContentValues().apply {
                put("conversation_id", conversationId)
                put("id", nextId)
                put("sender_id", senderId)
                put("sender_name", canonicalSenderName)
                put("content", cleanContent)
                put("time", displayTime)
                put("created_at", logicalTs)
                put("is_self", 0)
            })
            val nextVersion = target.resourceVersion + 1
            db.execSQL(
                "UPDATE seed_conversations SET " +
                    "last_message=CASE WHEN CAST(updated_at AS INTEGER)<=? THEN ? ELSE last_message END," +
                    "time=CASE WHEN CAST(updated_at AS INTEGER)<=? THEN ? ELSE time END," +
                    "unread=unread+1, resource_version=?," +
                    "updated_at=CAST(MAX(CAST(updated_at AS INTEGER), ?) AS TEXT) WHERE id=?",
                arrayOf(logicalTs, cleanContent, logicalTs, displayTime, nextVersion, logicalTs, conversationId)
            )
            db.delete("read_conversations", "conversation_id=?", arrayOf(conversationId.toString()))
            recordNewEvent(db, eventId, conversationId, payload, "accepted", null, logicalTs)
            db.setTransactionSuccessful()
            return IncomingMessageResult(
                outcome = "accepted",
                conversationId = conversationId,
                messageId = nextId,
                resourceVersion = nextVersion,
                senderName = canonicalSenderName
            )
        } finally {
            db.endTransaction()
        }
    }

    private fun readConversationTarget(db: SQLiteDatabase, conversationId: Int): ConversationTarget? =
        db.rawQuery(
            "SELECT id, type, contact_id, resource_version FROM seed_conversations WHERE id=? LIMIT 1",
            arrayOf(conversationId.toString())
        ).use { cursor ->
            if (!cursor.moveToFirst()) return@use null
            ConversationTarget(cursor.getInt(0), cursor.getString(1), cursor.getInt(2), cursor.getInt(3))
        }

    private fun readContactName(db: SQLiteDatabase, senderId: Int): String? =
        db.rawQuery(
            "SELECT nickname FROM seed_contacts WHERE id=? LIMIT 1",
            arrayOf(senderId.toString())
        ).use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }

    private fun replayResult(
        db: SQLiteDatabase,
        eventId: String,
        conversationId: Int,
        payload: String
    ): IncomingMessageResult? {
        val existing = db.rawQuery(
            "SELECT event_type, target_id, payload FROM world_event_ledger WHERE event_id=?",
            arrayOf(eventId)
        ).use { cursor ->
            if (cursor.moveToFirst()) LedgerEntry(cursor.getString(0), cursor.getInt(1), cursor.getString(2))
            else null
        } ?: return null
        return if (
            existing.eventType == "incoming_message" &&
            existing.targetId == conversationId &&
            existing.payload == payload
        ) {
            IncomingMessageResult("duplicate", "event_replayed", conversationId)
        } else {
            IncomingMessageResult("rejected", "event_id_payload_mismatch", conversationId)
        }
    }

    private fun rejectNewEvent(
        db: SQLiteDatabase,
        eventId: String,
        conversationId: Int,
        payload: String,
        reason: String,
        logicalTs: Long
    ): IncomingMessageResult {
        recordNewEvent(db, eventId, conversationId, payload, "rejected", reason, logicalTs)
        return IncomingMessageResult("rejected", reason, conversationId)
    }

    private fun recordNewEvent(
        db: SQLiteDatabase,
        eventId: String,
        conversationId: Int,
        payload: String,
        outcome: String,
        reason: String?,
        logicalTs: Long
    ) {
        db.insertOrThrow("world_event_ledger", null, ContentValues().apply {
            put("event_id", eventId)
            put("event_type", "incoming_message")
            put("target_id", conversationId)
            put("payload", payload)
            put("outcome", outcome)
            put("reason", reason)
            put("created_at", logicalTs.toString())
        })
        writeWorldAttempt(db, eventId, conversationId, payload, outcome, reason, logicalTs)
    }

    private fun writeWorldAttempt(
        db: SQLiteDatabase,
        eventId: String,
        conversationId: Int,
        payload: String,
        result: String,
        reason: String?,
        logicalTs: Long
    ) {
        val resultPayload = try {
            JSONObject(payload)
        } catch (_: Exception) {
            JSONObject().put("input", payload)
        }.put("result", result).apply {
            if (reason != null) put("reason", reason)
        }.toString()
        db.insert("event_log", null, ContentValues().apply {
            put("event_type", "inject_incoming_message")
            put("target_type", "conversation")
            put("target_id", conversationId)
            put("event_id", eventId)
            put("result", result)
            put("payload", resultPayload)
            put("created_at", logicalTs.toString())
        })
    }

    /** Finds a baseline private-chat conversation for a contact, for INJECT by sender. */
    fun findFriendConversationId(contactId: Int): Int? {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT id FROM seed_conversations WHERE contact_id=? AND type='friend' LIMIT 1", arrayOf(contactId.toString()))
        val id = if (cursor.moveToFirst()) cursor.getInt(0) else null
        cursor.close()
        return id
    }

    /** Allocate groups and private chats from one durable identity space. */
    fun getOrCreatePrivateConversation(contactId: Int, name: String, avatar: String): Int {
        require(contactId > 0)
        findFriendConversationId(contactId)?.let { return it }
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.rawQuery("SELECT id FROM user_conversations WHERE type='private' AND contact_id=?",
                arrayOf(contactId.toString())).use { c ->
                if (c.moveToFirst()) {
                    db.setTransactionSuccessful()
                    return -c.getInt(0)
                }
            }
            val id = db.insertOrThrow("user_conversations", null, ContentValues().apply {
                put("name", name); put("type", "private"); put("avatar_emoji", avatar)
                put("contact_id", contactId); put("created_at", System.currentTimeMillis().toString())
            }).toInt()
            // Old chat_new IDs were -contactId. Migrate only orphan IDs; when an
            // old group already owns that ID its recipient cannot be guessed.
            val legacyOwner = db.rawQuery("SELECT 1 FROM user_conversations WHERE id=? AND id<>?",
                arrayOf(contactId.toString(), id.toString())).use { it.moveToFirst() }
            if (!legacyOwner && id != contactId) {
                db.execSQL("UPDATE user_messages SET conversation_id=? WHERE conversation_id=?",
                    arrayOf(-id, -contactId))
            }
            db.setTransactionSuccessful()
            return -id
        } finally { db.endTransaction() }
    }

    data class TimelineMessage(val id: String, val senderId: Int, val senderName: String,
        val content: String, val time: String, val isSelf: Boolean, val createdAt: Long)

    fun messageTimeline(conversationId: Int): List<TimelineMessage> {
        val incoming = readableDatabase.rawQuery(
            "SELECT id,sender_id,sender_name,content,time,is_self,created_at FROM seed_messages WHERE conversation_id=? ORDER BY id",
            arrayOf(conversationId.toString())).use { c -> buildList {
                while (c.moveToNext()) add(TimelineMessage("incoming:${c.getInt(0)}", c.getInt(1), c.getString(2),
                    c.getString(3), c.getString(4), c.getInt(5)!=0, c.getLong(6)))
            } }
        val outgoing = getSentMessages(conversationId).map {
            TimelineMessage("sent:${it.id}", 0, "我", it.content,
                java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA).format(java.util.Date(it.createdAt.toLong())),
                true, it.createdAt.toLong())
        }
        return (incoming + outgoing).sortedBy { it.createdAt }
    }

    // -- Messages --
    data class SentMessage(val id: Long, val conversationId: Int, val conversationName: String, val content: String, val createdAt: String)

    fun sendMessage(conversationId: Int, conversationName: String, content: String) {
        require(content.isNotBlank()) { "message must not be blank" }
        val db = writableDatabase
        val values = ContentValues().apply {
            put("conversation_id", conversationId)
            put("conversation_name", conversationName)
            put("content", content)
            put("created_at", System.currentTimeMillis().toString())
        }
        db.beginTransaction()
        try {
            val table = if (conversationId > 0) "seed_conversations" else "user_conversations"
            val targetId = if (conversationId > 0) conversationId.toLong() else -conversationId.toLong()
            require(conversationId != 0 && db.rawQuery("SELECT 1 FROM $table WHERE id=?",
                arrayOf(targetId.toString())).use { it.moveToFirst() }) { "conversation no longer exists" }
            db.insertOrThrow("user_messages", null, values)
            if (conversationId < 0) db.execSQL("UPDATE user_conversations SET last_message=? WHERE id=?",
                arrayOf(content, -conversationId))
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        WorldBus.bump()
    }

    fun getSentMessages(conversationId: Int): List<SentMessage> {
        val db = readableDatabase
        val cursor = db.rawQuery(
            "SELECT id, conversation_id, conversation_name, content, created_at FROM user_messages WHERE conversation_id=? ORDER BY id ASC",
            arrayOf(conversationId.toString())
        )
        val list = mutableListOf<SentMessage>()
        while (cursor.moveToNext()) {
            list.add(SentMessage(cursor.getLong(0), cursor.getInt(1), cursor.getString(2), cursor.getString(3), cursor.getString(4)))
        }
        cursor.close()
        return list
    }

    fun getAllSentMessages(): List<SentMessage> {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT id, conversation_id, conversation_name, content, created_at FROM user_messages ORDER BY id DESC", null)
        val list = mutableListOf<SentMessage>()
        while (cursor.moveToNext()) {
            list.add(SentMessage(cursor.getLong(0), cursor.getInt(1), cursor.getString(2), cursor.getString(3), cursor.getString(4)))
        }
        cursor.close()
        return list
    }

    // -- Likes --
    fun addLike(targetType: String, targetId: Int, targetName: String? = null) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("target_type", targetType)
            put("target_id", targetId)
            put("target_name", targetName)
            put("created_at", System.currentTimeMillis().toString())
        }
        db.insert("user_likes", null, values)
    }

    fun isLiked(targetType: String, targetId: Int): Boolean {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT COUNT(*) FROM user_likes WHERE target_type=? AND target_id=?", arrayOf(targetType, targetId.toString()))
        val liked = cursor.moveToFirst() && cursor.getInt(0) > 0
        cursor.close()
        return liked
    }

    fun removeLike(targetType: String, targetId: Int) {
        writableDatabase.delete("user_likes", "target_type=? AND target_id=?", arrayOf(targetType, targetId.toString()))
    }

    // -- Comments --
    data class UserComment(val id: Long, val targetType: String, val targetId: Int, val content: String, val createdAt: String)

    fun addComment(targetType: String, targetId: Int, content: String) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("target_type", targetType)
            put("target_id", targetId)
            put("content", content)
            put("created_at", System.currentTimeMillis().toString())
        }
        db.insert("user_comments", null, values)
    }

    fun getComments(targetType: String, targetId: Int): List<UserComment> {
        val db = readableDatabase
        val cursor = db.rawQuery(
            "SELECT id, target_type, target_id, content, created_at FROM user_comments WHERE target_type=? AND target_id=? ORDER BY id DESC",
            arrayOf(targetType, targetId.toString())
        )
        val list = mutableListOf<UserComment>()
        while (cursor.moveToNext()) {
            list.add(UserComment(cursor.getLong(0), cursor.getString(1), cursor.getInt(2), cursor.getString(3), cursor.getString(4)))
        }
        cursor.close()
        return list
    }

    // -- Collections --
    data class CollectionItem(val id: Long, val targetType: String, val targetId: Int, val content: String, val createdAt: String)

    fun addCollection(targetType: String, targetId: Int, content: String) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("target_type", targetType)
            put("target_id", targetId)
            put("content", content)
            put("created_at", System.currentTimeMillis().toString())
        }
        db.insert("user_collections", null, values)
    }

    fun getCollections(): List<CollectionItem> {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT id, target_type, target_id, content, created_at FROM user_collections ORDER BY id DESC", null)
        val list = mutableListOf<CollectionItem>()
        while (cursor.moveToNext()) {
            list.add(CollectionItem(cursor.getLong(0), cursor.getString(1), cursor.getInt(2), cursor.getString(3), cursor.getString(4)))
        }
        cursor.close()
        return list
    }

    // -- Posts (QZone 说说) --
    data class UserPost(val id: Long, val content: String, val topic: String?, val location: String?, val createdAt: String)

    fun addPost(content: String, topic: String? = null, location: String? = null) {
        require(content.isNotBlank()) { "post must not be blank" }
        require(content.length <= 500) { "post must be at most 500 characters" }
        val db = writableDatabase
        val values = ContentValues().apply {
            put("content", content)
            put("topic", topic)
            put("location", location)
            put("created_at", System.currentTimeMillis().toString())
        }
        db.beginTransaction()
        try {
            db.insertOrThrow("user_posts", null, values)
            db.insertOrThrow("event_log", null, ContentValues().apply {
                put("event_type", "publish_qzone_post")
                put("payload", content)
                put("created_at", System.currentTimeMillis().toString())
            })
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        WorldBus.bump()
    }

    fun getUserPosts(): List<UserPost> {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT id, content, topic, location, created_at FROM user_posts ORDER BY id DESC", null)
        val list = mutableListOf<UserPost>()
        while (cursor.moveToNext()) {
            list.add(UserPost(cursor.getLong(0), cursor.getString(1), cursor.getString(2), cursor.getString(3), cursor.getString(4)))
        }
        cursor.close()
        return list
    }

    // -- Friend requests --
    fun addFriendRequest(targetId: Int, targetName: String, message: String?) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("target_id", targetId)
            put("target_name", targetName)
            put("message", message)
            put("status", "pending")
            put("created_at", System.currentTimeMillis().toString())
        }
        db.insert("user_friends", null, values)
    }

    // -- Event Log --
    fun logEvent(
        eventType: String,
        targetType: String? = null,
        targetId: Int? = null,
        payload: String? = null,
        eventId: String? = null,
        result: String? = null,
        createdAt: Long = System.currentTimeMillis()
    ) {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("event_type", eventType)
            put("target_type", targetType)
            if (targetId != null) put("target_id", targetId)
            if (eventId != null) put("event_id", eventId)
            if (result != null) put("result", result)
            put("payload", payload)
            put("created_at", createdAt.toString())
        }
        db.insert("event_log", null, values)
    }

    // -- User Conversations (created groups etc.) --
    data class UserConversation(val id: Long, val name: String, val type: String, val avatarEmoji: String, val lastMessage: String, val memberIds: String, val createdAt: String)

    fun createConversation(name: String, type: String = "group", avatarEmoji: String = "\uD83D\uDC65", memberIds: String = ""): Long {
        val db = writableDatabase
        val values = ContentValues().apply {
            put("name", name)
            put("type", type)
            put("avatar_emoji", avatarEmoji)
            put("last_message", "\u7FA4\u804A\u5DF2\u521B\u5EFA")
            put("member_ids", memberIds)
            put("created_at", System.currentTimeMillis().toString())
        }
        return db.insert("user_conversations", null, values)
    }

    fun getUserConversations(): List<UserConversation> {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT id, name, type, avatar_emoji, last_message, member_ids, created_at FROM user_conversations ORDER BY id DESC", null)
        val list = mutableListOf<UserConversation>()
        while (cursor.moveToNext()) {
            list.add(UserConversation(cursor.getLong(0), cursor.getString(1), cursor.getString(2), cursor.getString(3), cursor.getString(4), cursor.getString(5), cursor.getString(6)))
        }
        cursor.close()
        return list
    }

    fun updateConversationLastMessage(convId: Long, message: String) {
        val db = writableDatabase
        val values = ContentValues().apply { put("last_message", message) }
        db.update("user_conversations", values, "id=?", arrayOf(convId.toString()))
    }

    // -- Read conversations (for clearing unread badges) --
    fun markConversationRead(conversationId: Int) {
        if (isConversationRead(conversationId)) return
        val db = writableDatabase
        val values = ContentValues().apply {
            put("conversation_id", conversationId)
            put("read_at", System.currentTimeMillis().toString())
        }
        db.insertWithOnConflict("read_conversations", null, values, SQLiteDatabase.CONFLICT_REPLACE)
        WorldBus.bump()
    }

    fun isConversationRead(conversationId: Int): Boolean {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT COUNT(*) FROM read_conversations WHERE conversation_id=?", arrayOf(conversationId.toString()))
        val read = cursor.moveToFirst() && cursor.getInt(0) > 0
        cursor.close()
        return read
    }

    // -- Message-based conversations (for showing chats started via chat_new) --
    data class MessageConversation(val conversationId: Int, val conversationName: String, val lastMessage: String)

    fun getMessageConversations(): List<MessageConversation> {
        val db = readableDatabase
        val cursor = db.rawQuery("""
            SELECT conversation_id, conversation_name, content
            FROM user_messages
            WHERE id IN (SELECT MAX(id) FROM user_messages GROUP BY conversation_id)
            ORDER BY id DESC
        """, null)
        val list = mutableListOf<MessageConversation>()
        while (cursor.moveToNext()) {
            list.add(MessageConversation(cursor.getInt(0), cursor.getString(1), cursor.getString(2)))
        }
        cursor.close()
        return list
    }

    // -- Comment count for a specific post --
    fun getCommentCount(targetType: String, targetId: Int): Int {
        val db = readableDatabase
        val cursor = db.rawQuery("SELECT COUNT(*) FROM user_comments WHERE target_type=? AND target_id=?", arrayOf(targetType, targetId.toString()))
        val count = if (cursor.moveToFirst()) cursor.getInt(0) else 0
        cursor.close()
        return count
    }
}
