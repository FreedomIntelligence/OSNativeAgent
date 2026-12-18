package com.dynamicworld.healthmanager.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.room.withTransaction
import com.dynamicworld.healthmanager.EffectEmitter
import com.dynamicworld.healthmanager.database.AuditEvent
import com.dynamicworld.healthmanager.database.HealthDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/** Signature-protected callback from the user-visible Messages send flow. */
class HealthShareResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_SHARE_RESULT) return
        val pendingResult = goAsync()
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val receiptHandle = intent.getStringExtra(EXTRA_RECEIPT_HANDLE).orEmpty()
                val messageId = intent.getStringExtra(EXTRA_MESSAGE_ID).orEmpty()
                val status = intent.getStringExtra(EXTRA_STATUS).orEmpty()
                    .takeIf { it in setOf("sent", "failed") } ?: "failed"
                val failureReason = intent.getStringExtra(EXTRA_FAILURE_REASON).orEmpty()
                if (receiptHandle.isBlank() || (status == "sent" && messageId.isBlank())) return@launch
                val db = HealthDatabase.getDatabase(context)
                val changed = db.withTransaction {
                    val receipt = db.shareReceiptDao().getByHandle(receiptHandle) ?: return@withTransaction false
                    if (receipt.status == "sent") return@withTransaction false
                    db.shareReceiptDao().update(receipt.copy(status = status))
                    db.auditEventDao().insert(
                    AuditEvent(
                        event_type = if (status == "sent") {
                            "health_summary_shared"
                        } else {
                            "health_summary_share_failed"
                        },
                        details = "message_id=$messageId failure=$failureReason",
                        authority = "health.summary.share",
                        object_handle = receiptHandle,
                        result = status,
                    )
                    )
                    true
                }
                if (!changed) return@launch
                EffectEmitter.emit(
                    context,
                    if (status == "sent") "health_summary_shared" else "health_summary_share_failed",
                    receiptHandle,
                    if (status == "sent") "Health summary sent in Messages" else "Health summary was not sent",
                    "messages_callback",
                )
            } finally {
                pendingResult.finish()
            }
        }
    }

    companion object {
        const val ACTION_SHARE_RESULT = "com.dynamicworld.healthmanager.SHARE_RESULT"
        const val EXTRA_RECEIPT_HANDLE = "health_share_receipt_handle"
        const val EXTRA_MESSAGE_ID = "message_id"
        const val EXTRA_STATUS = "send_status"
        const val EXTRA_FAILURE_REASON = "failure_reason"
    }
}
