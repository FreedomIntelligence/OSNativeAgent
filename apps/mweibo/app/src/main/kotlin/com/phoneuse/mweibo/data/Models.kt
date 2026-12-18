package com.phoneuse.mweibo.data

data class User(
    val id: Int,
    val nickname: String,
    val avatarUrl: String,
    val bio: String,
    val followersCount: Long,
    val followingCount: Int,
    val likesReceivedCount: Long,
    val ipLocation: String,
    val isVerified: Boolean,
    val verifiedType: String = "",
    val avatarColor: String = "#E0E0E0"
)

data class Post(
    val id: Int,
    val userId: Int,
    val content: String,
    val imageUrls: List<String> = emptyList(),
    val videoUrl: String? = null,
    val repostCount: Int = 0,
    val commentCount: Int = 0,
    val likeCount: Int = 0,
    val createdAt: String = "",
    val source: String = "微博 weibo.com",
    val topic: String? = null,
    val category: String = "推荐",
    val isVideo: Boolean = false,
    val videoCategory: String = ""
)

data class Comment(
    val id: Int,
    val postId: Int,
    val userId: Int,
    val content: String,
    val likeCount: Int = 0,
    val createdAt: String = "",
    val ipLocation: String = ""
)

data class HotSearch(
    val rank: Int,
    val title: String,
    val tag: String = "",
    val viewCount: Long = 0
)

data class Topic(
    val id: Int,
    val name: String,
    val discussionCount: Long,
    val readCount: Long,
    val description: String = ""
)

data class Notification(
    val id: Int,
    val type: String,
    val fromUserId: Int,
    val targetId: Int = 0,
    val content: String = "",
    val createdAt: String = ""
)

data class Conversation(
    val userId: Int,
    val messages: List<DirectMessage>
)

data class DirectMessage(
    val id: Int,
    val fromMe: Boolean,
    val content: String,
    val createdAt: String = ""
)

data class FeedItem(
    val id: Int,
    val postId: Int,
    val reason: String? = null
)

data class AppSettings(
    val videoAutoplay: String = "始终自动播放",
    val notificationLikes: Boolean = true,
    val notificationComments: Boolean = true,
    val notificationFollows: Boolean = true
)

data class HotQuestion(
    val id: Int,
    val question: String,
    val answerCount: Int,
    val viewCount: Long
)

data class HotRepost(
    val id: Int,
    val userId: Int,
    val content: String,
    val repostCount: Int,
    val createdAt: String = ""
)

data class VPublish(
    val id: Int,
    val userId: Int,
    val content: String,
    val likeCount: Int = 0,
    val createdAt: String = ""
)

data class TrendItem(
    val id: Int,
    val keyword: String,
    val indexValue: Long,
    val trend: String = "上升",
    val change: String = ""
)

data class WeiboGroup(
    val id: Int,
    val name: String,
    val memberCount: Int,
    val description: String = "",
    val category: String = ""
)

data class UserActivity(
    val id: Int,
    val userId: Int,
    val content: String,
    val createdAt: String = "",
    val type: String = "post"
)

data class SeedData(
    val users: List<User>,
    val posts: List<Post>,
    val comments: List<Comment>,
    val hotSearches: List<HotSearch>,
    val topics: List<Topic>,
    val notifications: List<Notification>,
    val conversations: List<Conversation>,
    val feedItems: List<FeedItem>,
    val settings: AppSettings,
    val hotQuestions: List<HotQuestion> = emptyList(),
    val hotReposts: List<HotRepost> = emptyList(),
    val vPublishes: List<VPublish> = emptyList(),
    val trendItems: List<TrendItem> = emptyList(),
    val groups: List<WeiboGroup> = emptyList(),
    val activities: List<UserActivity> = emptyList()
)
