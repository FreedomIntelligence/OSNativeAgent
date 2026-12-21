package com.dynamicworld.email.data

import android.content.Context
import androidx.room.*
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "messages")
data class EmailMessage(
    @PrimaryKey val id: String, val threadId: String, val subject: String,
    val fromAddress: String, val toRecipients: String, val ccRecipients: String,
    val bccRecipients: String, val plaintextBody: String, val htmlBody: String,
    val internalDate: Long, val labelIds: String, val resourceVersion: Long,
    val replyToMessageId: String = ""
)
@Entity(tableName = "drafts")
data class EmailDraft(@PrimaryKey val id: String, val messageId: String)
@Entity(tableName = "attachments")
data class EmailAttachment(
    @PrimaryKey val id: String, val filename: String, val mimeType: String,
    val size: Long, val sha256: String, @ColumnInfo(name = "storage_name") val fileName: String
)
@Entity(tableName = "message_attachments", primaryKeys = ["messageId", "attachmentId"])
data class EmailAttachmentLink(val messageId: String, val attachmentId: String, val inline: Boolean)
@Entity(tableName = "operations")
data class EmailOperation(@PrimaryKey val requestId: String, val function: String,
    val argumentHash: String, val actor: String, val resultJson: String, val revision: Long)
@Entity(tableName = "world_events")
data class EmailWorldEvent(@PrimaryKey val eventId: String, val eventHash: String,
    val type: String, val resultJson: String, val revision: Long)
@Entity(tableName = "deliveries")
data class EmailDelivery(@PrimaryKey val id: String, val messageId: String,
    val recipients: String, val transport: String, val status: String,
    val fileName: String, val sha256: String, val timestamp: Long)
@Entity(tableName = "state")
data class EmailState(@PrimaryKey val id: Int = 1, val account: String,
    val revision: Long, val epoch: String)

@Dao
interface EmailDao {
    @Query("SELECT * FROM state WHERE id=1") suspend fun state(): EmailState?
    @Query("SELECT revision FROM state WHERE id=1") fun observeRevision(): Flow<Long>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun state(value: EmailState)
    @Query("SELECT * FROM messages ORDER BY internalDate DESC,id ASC") suspend fun messages(): List<EmailMessage>
    @Query("SELECT * FROM messages WHERE id=:id") suspend fun message(id: String): EmailMessage?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun message(value: EmailMessage)
    @Query("DELETE FROM messages WHERE id=:id") suspend fun deleteMessage(id: String)
    @Query("SELECT * FROM drafts ORDER BY id") suspend fun drafts(): List<EmailDraft>
    @Query("SELECT * FROM drafts WHERE id=:id") suspend fun draft(id: String): EmailDraft?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun draft(value: EmailDraft)
    @Query("DELETE FROM drafts WHERE id=:id") suspend fun deleteDraft(id: String)
    @Query("DELETE FROM drafts WHERE messageId=:id") suspend fun deleteDraftForMessage(id: String)
    @Query("SELECT * FROM attachments ORDER BY id") suspend fun attachments(): List<EmailAttachment>
    @Query("SELECT * FROM attachments WHERE id=:id") suspend fun attachment(id: String): EmailAttachment?
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun attachment(value: EmailAttachment)
    @Query("SELECT * FROM message_attachments ORDER BY messageId,attachmentId") suspend fun links(): List<EmailAttachmentLink>
    @Query("SELECT * FROM message_attachments WHERE messageId=:id ORDER BY attachmentId") suspend fun linksFor(id: String): List<EmailAttachmentLink>
    @Insert(onConflict = OnConflictStrategy.REPLACE) suspend fun link(value: EmailAttachmentLink)
    @Query("DELETE FROM message_attachments WHERE messageId=:id") suspend fun deleteLinks(id: String)
    @Query("DELETE FROM message_attachments WHERE messageId=:messageId AND attachmentId=:attachmentId") suspend fun deleteLink(messageId: String, attachmentId: String)
    @Query("SELECT * FROM operations WHERE requestId=:id") suspend fun operation(id: String): EmailOperation?
    @Query("SELECT * FROM operations ORDER BY revision,requestId") suspend fun operations(): List<EmailOperation>
    @Insert suspend fun operation(value: EmailOperation)
    @Query("SELECT * FROM world_events WHERE eventId=:id") suspend fun worldEvent(id: String): EmailWorldEvent?
    @Query("SELECT * FROM world_events ORDER BY revision,eventId") suspend fun worldEvents(): List<EmailWorldEvent>
    @Insert suspend fun worldEvent(value: EmailWorldEvent)
    @Query("SELECT * FROM deliveries ORDER BY timestamp,id") suspend fun deliveries(): List<EmailDelivery>
    @Insert suspend fun delivery(value: EmailDelivery)
    @Query("DELETE FROM message_attachments") suspend fun clearLinks()
    @Query("DELETE FROM attachments") suspend fun clearAttachments()
    @Query("DELETE FROM attachments WHERE id NOT IN (SELECT attachmentId FROM message_attachments)") suspend fun deleteUnlinkedAttachments()
    @Query("DELETE FROM drafts") suspend fun clearDrafts()
    @Query("DELETE FROM messages") suspend fun clearMessages()
    @Query("DELETE FROM operations") suspend fun clearOperations()
    @Query("DELETE FROM world_events") suspend fun clearWorldEvents()
    @Query("DELETE FROM deliveries") suspend fun clearDeliveries()
}

@Database(entities = [EmailMessage::class, EmailDraft::class, EmailAttachment::class,
    EmailAttachmentLink::class, EmailOperation::class, EmailWorldEvent::class,
    EmailDelivery::class, EmailState::class], version = 1, exportSchema = true)
abstract class EmailDatabase : RoomDatabase() {
    abstract fun dao(): EmailDao
    companion object {
        fun open(context: Context, name: String = "email.db"): EmailDatabase = Room.databaseBuilder(
            context.applicationContext, EmailDatabase::class.java, name).build()
    }
}
