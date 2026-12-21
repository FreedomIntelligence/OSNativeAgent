package org.osnative.agent.sandbox

import android.app.Service
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Base64
import org.json.JSONObject
import java.security.MessageDigest

/**
 * Same-APK isolated process. It intentionally supports only bounded pure data
 * operations and receives no Android capability broker or runtime credential.
 */
class IsolatedSandboxService : Service() {
    private val messenger = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(message: Message) {
            val reply = Message.obtain(null, MSG_RESULT)
            reply.data = try {
                val operation = message.data.getString("operation").orEmpty()
                val input = message.data.getString("input").orEmpty().take(MAX_CHARS)
                Bundle().apply {
                    putBoolean("ok", true)
                    putString("result", when (operation) {
                        "sha256" -> MessageDigest.getInstance("SHA-256").digest(input.toByteArray())
                            .joinToString("") { "%02x".format(it) }
                        "json_compact" -> JSONObject(input).toString()
                        "base64_encode" -> Base64.encodeToString(input.toByteArray(), Base64.NO_WRAP)
                        "base64_decode" -> Base64.decode(input, Base64.DEFAULT).toString(Charsets.UTF_8).take(MAX_CHARS)
                        "text_stats" -> JSONObject()
                            .put("characters", input.length)
                            .put("lines", if (input.isEmpty()) 0 else input.count { it == '\n' } + 1)
                            .put("words", input.trim().split(Regex("\\s+")).filter(String::isNotEmpty).size)
                            .toString()
                        else -> throw IllegalArgumentException("unsupported isolated operation")
                    })
                }
            } catch (error: Exception) {
                Bundle().apply { putBoolean("ok", false); putString("error", error.message?.take(300) ?: "sandbox failed") }
            }
            runCatching { message.replyTo.send(reply) }
        }
    })

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    companion object {
        const val MSG_RUN = 1
        const val MSG_RESULT = 2
        private const val MAX_CHARS = 256 * 1024
    }
}
