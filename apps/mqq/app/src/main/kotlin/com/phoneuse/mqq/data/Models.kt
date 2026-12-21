package com.phoneuse.mqq.data

data class Contact(
    val id: Int,
    val nickname: String,
    val qqNumber: String,
    val signature: String,
    val gender: String,
    val age: Int,
    val constellation: String,
    val location: String,
    val onlineStatus: String,
    val avatarEmoji: String,
    val groupName: String,
    val level: Int = 0
)

data class QQGroup(
    val id: Int,
    val name: String,
    val memberCount: Int,
    val announcement: String,
    val avatarEmoji: String,
    val createdDate: String = ""
)

data class Conversation(
    val id: Int,
    val contactId: Int = 0,
    val groupId: Int = 0,
    val type: String,
    val name: String,
    val lastMessage: String,
    val time: String,
    val unread: Int,
    val avatarEmoji: String,
    val isMuted: Boolean = false,
    val isPinned: Boolean = false
)

data class Message(
    val id: Int,
    val senderId: Int,
    val senderName: String,
    val content: String,
    val time: String,
    val isSelf: Boolean
)

data class QZonePost(
    val id: Int,
    val userId: Int,
    val userName: String,
    val content: String,
    val imageDesc: String,
    val time: String,
    val likeCount: Int,
    val commentCount: Int,
    val shareCount: Int
)

data class QZoneComment(
    val id: Int,
    val postId: Int,
    val userName: String,
    val content: String,
    val time: String
)

data class FriendGroup(
    val id: Int,
    val name: String,
    val contactIds: List<Int>
)

data class CurrentUser(
    val nickname: String,
    val qqNumber: String,
    val signature: String,
    val gender: String,
    val age: Int,
    val constellation: String,
    val location: String,
    val level: Int,
    val avatarEmoji: String,
    val visitorCount: Int = 1020
)

data class Channel(
    val id: Int,
    val name: String,
    val description: String,
    val memberCount: Int,
    val avatarEmoji: String,
    val category: String
)
