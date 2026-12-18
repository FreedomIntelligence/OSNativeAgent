package com.phoneuse.mweibo.data

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle

/** SQL fixtures and initialized marker are rolled back at completion. */
class ReliabilityInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = Bundle()
        val databaseName = "reliability-${java.util.UUID.randomUUID()}.db"
        try {
            val helper = WeiboDatabase(targetContext, databaseName)
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                helper.clearAllData()
                val seed = com.google.gson.Gson().fromJson(targetContext.assets.open("seed.json").bufferedReader().use { it.readText() }, SeedData::class.java)
                helper.insertBaseline(seed)
                helper.initPresetData()
                helper.getFollows().forEach { helper.removeFollow(it.userId) }
                helper.initPresetData()
                check(helper.getFollows().isEmpty()) { "user's empty follow list was reinitialized" }
                repeat(2) { helper.addLike("post", 2); helper.addCollection(2); helper.addFollow(2) }
                check(helper.getLikes().count { it.targetType == "post" && it.targetId == 2 } == 1)
                check(helper.getCollections().count { it.postId == 2 } == 1)
                check(helper.getFollows().count { it.userId == 2 } == 1)
                helper.removeLike("post", 2)
                check(helper.effectiveLikeCount("post", 2, 10) == 10)
                helper.addLike("post", 2)
                check(helper.effectiveLikeCount("post", 2, 10) == 11)
                helper.addMessage(1, "only Alice")
                helper.addMessage(2, "only Bob")
                check(helper.conversationMessages(1).last().content == "only Alice")
                check(helper.conversationMessages(2).last().content == "only Bob")
                check(helper.currentConversations().find { it.userId == 1 }!!.messages.last().content == "only Alice")
                val postCount = helper.getUserPosts().size
                val beforeFailureVersion = WorldBus.version.value
                db.execSQL("CREATE TEMP TRIGGER fail_publish BEFORE INSERT ON user_posts BEGIN SELECT RAISE(ABORT, 'injected publish failure'); END")
                try {
                    check(runCatching { helper.addPost("retain this draft", null) }.isFailure)
                    check(helper.getUserPosts().size == postCount)
                    check(WorldBus.version.value == beforeFailureVersion)
                } finally { db.execSQL("DROP TRIGGER fail_publish") }
                helper.addPost("published after retry", "recovery")
                check(helper.getUserPosts().size == postCount + 1)
                check(helper.getUserPosts().first().content == "published after retry")
                check(WorldBus.version.value > beforeFailureVersion)
                val repostCount = helper.getReposts().size
                val beforeInvalidRepost = WorldBus.version.value
                check(runCatching { helper.addRepost(Int.MAX_VALUE, "missing original") }.isFailure)
                check(helper.getReposts().size == repostCount)
                check(WorldBus.version.value == beforeInvalidRepost)
                result.putInt("sql_cases", 7)
            } finally { db.endTransaction(); helper.close(); targetContext.deleteDatabase(databaseName) }
            result.putString("reliability", "passed"); finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putString("reliability", "failed"); result.putString("error", failure.stackTraceToString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }
}
