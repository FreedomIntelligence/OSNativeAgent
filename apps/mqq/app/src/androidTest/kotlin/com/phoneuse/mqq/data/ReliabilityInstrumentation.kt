package com.phoneuse.mqq.data

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle

/** SQL fixtures use a private database deleted in finally; preferences are restored. */
class ReliabilityInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = Bundle()
        val databaseName = "reliability-${java.util.UUID.randomUUID()}.db"
        try {
            val helper = QQDatabase(targetContext, databaseName)
            val db = helper.writableDatabase
            try {
                helper.clearAllData()
                val seed = com.google.gson.Gson().fromJson(targetContext.assets.open("seed.json").bufferedReader().use { it.readText() }, SeedData::class.java)
                helper.insertBaseline(seed)
                db.execSQL("DELETE FROM sqlite_sequence WHERE name='user_conversations'")
                repeat(3) { helper.createConversation("Identity test group ${it + 1}") }
                val contact = seed.contacts.first { it.id == 3 }
                check(helper.findFriendConversationId(contact.id) == null)
                val privateId = helper.getOrCreatePrivateConversation(contact.id, contact.nickname, contact.avatarEmoji)
                check(privateId != -3) { "private chat collided with group 3" }
                check(privateId == helper.getOrCreatePrivateConversation(contact.id, contact.nickname, contact.avatarEmoji))
                helper.sendMessage(privateId, contact.nickname, "private message")
                helper.sendMessage(-3, "Identity test group 3", "group message")
                check(helper.getSentMessages(privateId).single().content == "private message")
                check(helper.getSentMessages(-3).single().content == "group message")
                val conversation = seed.conversations.first { it.type == "friend" }
                val sender = seed.contacts.first { it.id == conversation.contactId }
                val now = System.currentTimeMillis()
                fun receive(id: String, content: String, timestamp: Long) {
                    val accepted = helper.applyIncomingMessageEvent(id, conversation.id, sender.id, sender.nickname,
                        content, "10:00", timestamp, "{\"id\":\"$id\"}")
                    check(accepted.outcome == "accepted")
                }
                receive("timeline-before", "A incoming", now - 100)
                helper.sendMessage(conversation.id, conversation.name, "my reply")
                receive("timeline-after", "B incoming", System.currentTimeMillis() + 100)
                check(helper.messageTimeline(conversation.id).takeLast(3).map { it.content } ==
                    listOf("A incoming", "my reply", "B incoming"))
                // Late delivery belongs in history; it must not rewind the
                // canonical list preview or its most recent occurrence time.
                receive("timeline-late", "older incoming", now - 500)
                val projected = helper.readSeedData().conversations.first { it.id == conversation.id }
                check(projected.lastMessage == "B incoming")
                check(helper.messageTimeline(conversation.id).last().content == "B incoming")
                val versionBeforePost = WorldBus.version.value
                val eventCount = db.rawQuery("SELECT COUNT(*) FROM event_log", null).use { it.moveToFirst(); it.getInt(0) }
                db.execSQL("""CREATE TEMP TRIGGER fail_post BEFORE INSERT ON user_posts
                    BEGIN SELECT RAISE(ABORT, 'injected post failure'); END""")
                check(runCatching { helper.addPost("retry this post") }.isFailure)
                check(helper.getUserPosts().isEmpty() && WorldBus.version.value == versionBeforePost)
                db.execSQL("DROP TRIGGER fail_post")
                db.execSQL("""CREATE TEMP TRIGGER fail_publish_receipt BEFORE INSERT ON event_log
                    WHEN NEW.event_type='publish_qzone_post'
                    BEGIN SELECT RAISE(ABORT, 'injected receipt failure'); END""")
                check(runCatching { helper.addPost("retry this post") }.isFailure)
                check(helper.getUserPosts().isEmpty() && WorldBus.version.value == versionBeforePost)
                check(db.rawQuery("SELECT COUNT(*) FROM event_log", null).use { it.moveToFirst(); it.getInt(0) } == eventCount)
                db.execSQL("DROP TRIGGER fail_publish_receipt")
                helper.addPost("retry this post")
                check(helper.getUserPosts().single().content == "retry this post")
                check(db.rawQuery("SELECT COUNT(*) FROM event_log WHERE event_type='publish_qzone_post'", null)
                    .use { it.moveToFirst(); it.getInt(0) } == 1)
                check(runCatching { helper.addPost(" ") }.isFailure)
                check(runCatching { helper.addPost("x".repeat(501)) }.isFailure)
                check(helper.getUserPosts().size == 1)
                val sentBeforeFailure = helper.getSentMessages(conversation.id)
                val versionBeforeSend = WorldBus.version.value
                db.execSQL("""CREATE TEMP TRIGGER fail_message BEFORE INSERT ON user_messages
                    WHEN NEW.content='retry this message'
                    BEGIN SELECT RAISE(ABORT, 'injected message failure'); END""")
                check(runCatching { helper.sendMessage(conversation.id, conversation.name, "retry this message") }.isFailure)
                check(helper.getSentMessages(conversation.id) == sentBeforeFailure)
                check(WorldBus.version.value == versionBeforeSend)
                db.execSQL("DROP TRIGGER fail_message")
                helper.sendMessage(conversation.id, conversation.name, "retry this message")
                check(helper.getSentMessages(conversation.id).count { it.content == "retry this message" } == 1)
                val versionBeforeInvalid = WorldBus.version.value
                check(runCatching { helper.sendMessage(0, "Unknown", "orphan message") }.isFailure)
                check(runCatching { helper.sendMessage(Int.MIN_VALUE, "Unknown", "orphan message") }.isFailure)
                check(runCatching { helper.sendMessage(conversation.id, conversation.name, " ") }.isFailure)
                check(helper.getSentMessages(0).isEmpty() && helper.getSentMessages(Int.MIN_VALUE).isEmpty())
                check(WorldBus.version.value == versionBeforeInvalid)
                result.putInt("sql_cases", 9)
            } finally { helper.close(); targetContext.deleteDatabase(databaseName) }
            val preferenceName = "reliability-${java.util.UUID.randomUUID()}"
            val preferences = NotificationPreferences(targetContext, preferenceName)
            val original = Triple(preferences.enabled, preferences.preview, preferences.doNotDisturb)
            try {
                preferences.enabled = false
                check(!NotificationPreferences(targetContext, preferenceName).allows(false))
                preferences.enabled = true; preferences.preview = false
                check(NotificationPreferences(targetContext, preferenceName).body("secret") == "你收到一条新消息")
                preferences.doNotDisturb = true
                check(!NotificationPreferences(targetContext, preferenceName).allows(false))
                preferences.doNotDisturb = false
                check(!preferences.allows(true) && preferences.allows(false))
            } finally { preferences.enabled = original.first; preferences.preview = original.second; preferences.doNotDisturb = original.third; targetContext.deleteSharedPreferences(preferenceName) }
            result.putString("reliability", "passed")
            finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putString("reliability", "failed"); result.putString("error", failure.stackTraceToString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }
}
