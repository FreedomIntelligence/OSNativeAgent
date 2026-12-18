package org.osnative.agent.runtime

import org.json.JSONObject
import org.osnative.agent.core.JsonSupport
import java.security.MessageDigest
import java.util.UUID

data class WireFrame(
    val messageId: String,
    val connectionId: String,
    val sequence: Long,
    val type: String,
    val body: JSONObject,
)

object WireProtocol {
    const val PROTOCOL = "osa-runtime/1"
    const val MAX_FRAME_BYTES = 512 * 1024

    fun encode(
        credential: String,
        connectionId: String,
        sequence: Long,
        type: String,
        body: JSONObject,
        messageId: String = "msg_${UUID.randomUUID()}",
    ): String {
        val unsigned = JSONObject()
            .put("protocol", PROTOCOL)
            .put("message_id", messageId)
            .put("connection_id", connectionId)
            .put("seq", sequence)
            .put("type", type)
            .put("body", body)
        val canonical = JsonSupport.canonical(unsigned)
        val encoded = JSONObject(unsigned.toString()).put("auth", JsonSupport.hmacBase64Url(credential, canonical)).toString()
        require(encoded.toByteArray().size <= MAX_FRAME_BYTES) { "frame exceeds transport limit" }
        return encoded
    }

    fun decode(
        encoded: String,
        credential: String,
        expectedConnectionId: String,
        lastSequence: Long,
    ): WireFrame {
        require(encoded.toByteArray().size <= MAX_FRAME_BYTES) { "frame exceeds transport limit" }
        val value = JSONObject(encoded)
        require(value.getString("protocol") == PROTOCOL) { "unsupported protocol" }
        val connectionId = value.getString("connection_id")
        require(connectionId == expectedConnectionId) { "wrong connection" }
        val sequence = value.getLong("seq")
        require(sequence > lastSequence) { "replayed or out-of-order frame" }
        val unsigned = JSONObject()
            .put("protocol", value.getString("protocol"))
            .put("message_id", value.getString("message_id"))
            .put("connection_id", connectionId)
            .put("seq", sequence)
            .put("type", value.getString("type"))
            .put("body", value.getJSONObject("body"))
        val expected = JsonSupport.hmacBase64Url(credential, JsonSupport.canonical(unsigned)).toByteArray()
        require(MessageDigest.isEqual(expected, value.getString("auth").toByteArray())) { "invalid frame authentication" }
        return WireFrame(
            value.getString("message_id"), connectionId, sequence, value.getString("type"),
            value.getJSONObject("body"),
        )
    }
}
