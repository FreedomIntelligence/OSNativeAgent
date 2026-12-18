package org.osnative.agent.profile

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

data class PersonalProfileField(
    val fieldName: String,
    val value: String,
    val sensitivity: String,
    val source: String,
    val verified: Boolean,
)

/** Loads one canonical profile projection and supports trusted initialization. */
class PersonalProfileRepository(context: Context) {
    private val appContext = context.applicationContext
    @Volatile private var snapshot = loadSnapshot(appContext)

    val fixtureId: String get() = snapshot.fixtureId
    val profileId: String get() = snapshot.profileId

    init {
        PersonalProfileProtection.install(protectedValues(snapshot.byName.values))
    }

    fun fieldNames(): Set<String> = snapshot.byName.keys

    fun select(fieldNames: List<String>): List<PersonalProfileField> {
        val current = snapshot
        return fieldNames.map { name ->
            current.byName[name] ?: throw IllegalArgumentException("profile field is unavailable: $name")
        }
    }

    fun metadata(): JSONObject {
        val current = snapshot
        return JSONObject()
            .put("fixture_id", current.fixtureId)
            .put("profile_id", current.profileId)
            .put("field_count", current.byName.size)
            .put("fields", JSONArray(current.byName.values.map { field -> JSONObject()
                .put("field_name", field.fieldName)
                .put("sensitivity", field.sensitivity)
                .put("source", field.source)
                .put("verified", field.verified)
            }))
            .put("values_included", false)
            .put("direct_model_context", false)
    }

    /** Install evaluator-selected synthetic user state without exposing values. */
    @Synchronized
    fun provisionUserWorld(documentText: String): JSONObject {
        val payload = documentText.toByteArray(Charsets.UTF_8)
        require(payload.isNotEmpty() && payload.size <= MAX_DOCUMENT_BYTES) {
            "user-world document has an invalid size"
        }
        val parsed = parseSnapshot(JSONObject(documentText))
        val file = AtomicFile(File(appContext.filesDir, OVERRIDE_NAME))
        val stream = file.startWrite()
        try {
            stream.write(payload)
            file.finishWrite(stream)
        } catch (error: Exception) {
            file.failWrite(stream)
            throw error
        }
        snapshot = parsed
        PersonalProfileProtection.install(protectedValues(parsed.byName.values))
        return JSONObject()
            .put("ok", true)
            .put("status", "applied")
            .put("fixture_id", parsed.fixtureId)
            .put("profile_id", parsed.profileId)
            .put("field_count", parsed.byName.size)
            .put("document_sha256", sha256(payload))
            .put("values_included", false)
    }

    private data class Snapshot(
        val fixtureId: String,
        val profileId: String,
        val byName: Map<String, PersonalProfileField>,
    )

    companion object {
        private const val ASSET_NAME = "everyday_user_world_v1.json"
        private const val OVERRIDE_NAME = "provisioned_user_world.json"
        private const val PROTOCOL = "osnativeworld.user_world.v1"
        private const val MAX_DOCUMENT_BYTES = 128 * 1024
        private val FIELD_NAME = Regex("^[a-z][a-z0-9_]{0,63}$")
        private val SENSITIVITY = setOf("personal", "sensitive", "restricted")

        /** Restricted values never appear in observations; ordinary details stay readable. */
        private fun protectedValues(fields: Collection<PersonalProfileField>): List<String> =
            fields.filter { it.sensitivity == "restricted" }.map(PersonalProfileField::value)

        private fun loadSnapshot(context: Context): Snapshot {
            val override = AtomicFile(File(context.filesDir, OVERRIDE_NAME))
            val text = if (override.baseFile.isFile) {
                override.openRead().bufferedReader(Charsets.UTF_8).use { it.readText() }
            } else {
                context.assets.open(ASSET_NAME).bufferedReader(Charsets.UTF_8).use { it.readText() }
            }
            return parseSnapshot(JSONObject(text))
        }

        private fun parseSnapshot(document: JSONObject): Snapshot {
            require(document.optString("protocol") == PROTOCOL) {
                "unsupported personal profile fixture protocol"
            }
            val fixtureId = document.getString("fixture_id").bounded("fixture_id", 128)
            val profileId = document.getString("profile_id").bounded("profile_id", 128)
            val protected = document.getJSONObject("protected_profile")
            require(!protected.optBoolean("direct_model_context", true)) {
                "protected profile must not enter direct model context"
            }
            val rawFields = protected.getJSONArray("fields")
            require(rawFields.length() in 1..64) {
                "protected profile must contain 1..64 fields"
            }
            val fields = buildList {
                repeat(rawFields.length()) { index ->
                    val raw = rawFields.getJSONObject(index)
                    val name = raw.getString("field_name").bounded("field_name", 64)
                    require(FIELD_NAME.matches(name)) { "invalid personal profile field name" }
                    val sensitivity = raw.getString("sensitivity")
                    require(sensitivity in SENSITIVITY) { "invalid personal profile sensitivity" }
                    add(PersonalProfileField(
                        fieldName = name,
                        value = raw.getString("value").bounded("profile value", 2_000),
                        sensitivity = sensitivity,
                        source = raw.getString("source").bounded("profile source", 128),
                        verified = raw.getBoolean("verified"),
                    ))
                }
            }
            require(fields.map(PersonalProfileField::fieldName).distinct().size == fields.size) {
                "duplicate personal profile field"
            }
            return Snapshot(fixtureId, profileId, fields.associateBy(PersonalProfileField::fieldName))
        }

        private fun sha256(value: ByteArray): String = MessageDigest
            .getInstance("SHA-256")
            .digest(value)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

        private fun String.bounded(name: String, maximum: Int): String = trim().also {
            require(it.isNotEmpty() && it.length <= maximum) { "$name must contain 1..$maximum characters" }
        }
    }
}
