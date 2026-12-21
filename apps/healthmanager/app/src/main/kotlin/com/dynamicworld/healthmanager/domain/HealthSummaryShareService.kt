package com.dynamicworld.healthmanager.domain

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.room.withTransaction
import com.dynamicworld.healthmanager.database.*
import java.util.UUID

object HealthSummaryShareService {
    suspend fun prepare(
        context: Context, db: HealthDatabase, summaryHandle: String,
        recipientHandle: String, channel: String, occurredAt: Long,
        source: String, requestedReceiptHandle: String = "",
    ): String {
        val prepared = db.withTransaction {
            require(db.appRuntimeStateDao().get("consent_summary_share")?.value == "true") {
                "Allow summary sharing in Health before opening Messages"
            }
            require(channel == "sms") { "Only Messages sharing is supported" }
            val summary = requireNotNull(db.healthSummaryDao().getByHandle(summaryHandle)) { "Unknown summary" }
            val contact = requireNotNull(db.careContactDao().getByHandle(recipientHandle)) { "Unknown recipient" }
            require(contact.contact_ref.isNotBlank()) { "Recipient has no messaging address" }
            val body = HealthSummarySnapshotService.bodyForSharing(summary)
            val handle = requestedReceiptHandle.ifBlank { "share_receipt_handle_${UUID.randomUUID()}" }
            require(db.shareReceiptDao().getByHandle(handle) == null) { "Receipt already exists" }
            val receipt = ShareReceipt(handle = handle, summary_handle = summaryHandle,
                recipient_handle = recipientHandle, channel = channel, status = "pending", created_at = occurredAt)
            val receiptId = db.shareReceiptDao().insert(receipt)
            db.scopedHandleDao().insert(ScopedHandle(handle, "share_receipt", receiptId))
            db.auditEventDao().insert(AuditEvent(event_type = "health_summary_share_prepared",
                authority = "health.summary.share", object_handle = handle,
                details = "source=$source summary=$summaryHandle recipient=$recipientHandle", result = "pending"))
            val intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(contact.contact_ref)}")).apply {
                setPackage("com.dynamicworld.sms")
                putExtra("sms_body", body)
                putExtra("recipient_name", contact.name)
                putExtra("health_share_receipt_handle", handle)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            receipt.copy(receipt_id = receiptId) to intent
        }
        try {
            context.startActivity(prepared.second)
        } catch (error: Exception) {
            db.withTransaction {
                db.shareReceiptDao().update(prepared.first.copy(status = "failed"))
                db.auditEventDao().insert(AuditEvent(event_type = "health_summary_share_failed",
                    authority = "health.summary.share", object_handle = prepared.first.handle,
                    details = "Messages handoff failed: ${error.javaClass.simpleName}", result = "failed"))
            }
            throw error
        }
        return prepared.first.handle
    }
}
