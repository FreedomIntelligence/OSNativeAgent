package org.osnative.agent.appfunctions

import android.app.appsearch.GenericDocument
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject

/** Bounded conversion at the public API 37 GenericDocument boundary. */
object AppFunctionDocumentCodec {
    fun fromJson(value: JSONObject, id: String, schemaType: String): GenericDocument = build(value, id, schemaType, 0)
    fun toRawJson(document: GenericDocument): JSONObject = toJson(document, null, 0)
    fun toJson(document: GenericDocument, schema: JSONObject?): JSONObject = toJson(document, schema, 0)

    private fun build(value: JSONObject, id: String, schemaType: String, depth: Int): GenericDocument {
        require(depth <= MAX_DEPTH && value.length() <= MAX_PROPERTIES) { "AppFunction arguments exceed bounds" }
        val builder = DocumentBuilder(NAMESPACE, id.take(256), schemaType.take(256))
        value.keys().forEach { name ->
            require(name.length <= 128) { "AppFunction field name is too long" }
            when (val property = value.get(name)) {
                JSONObject.NULL -> Unit
                is String -> builder.setPropertyString(name, property.take(MAX_STRING_CHARS))
                is Boolean -> builder.setPropertyBoolean(name, property)
                is Byte, is Short, is Int, is Long -> builder.setPropertyLong(name, (property as Number).toLong())
                is Number -> builder.setPropertyDouble(name, property.toDouble())
                is JSONObject -> builder.setPropertyDocument(name, build(property, "$id-$name", "$schemaType.$name", depth + 1))
                is JSONArray -> setArray(builder, name, property, id, schemaType, depth)
                else -> throw IllegalArgumentException("Unsupported AppFunction argument type for $name")
            }
        }
        return builder.build()
    }

    private fun setArray(builder: DocumentBuilder, name: String, values: JSONArray, id: String, schemaType: String, depth: Int) {
        require(values.length() <= MAX_ARRAY_ITEMS) { "$name has too many values" }
        if (values.length() == 0) return
        when (values.get(0)) {
            is Boolean -> builder.setPropertyBoolean(name, *BooleanArray(values.length()) { values.getBoolean(it) })
            is Byte, is Short, is Int, is Long -> builder.setPropertyLong(name, *LongArray(values.length()) { values.getLong(it) })
            is Number -> builder.setPropertyDouble(name, *DoubleArray(values.length()) { values.getDouble(it) })
            is String -> builder.setPropertyString(name, *Array(values.length()) { values.getString(it).take(MAX_STRING_CHARS) })
            is JSONObject -> builder.setPropertyDocument(name, *Array(values.length()) { index ->
                build(values.getJSONObject(index), "$id-$name-$index", "$schemaType.$name", depth + 1)
            })
            else -> throw IllegalArgumentException("Unsupported or mixed AppFunction array for $name")
        }
    }

    private fun toJson(document: GenericDocument, schema: JSONObject?, depth: Int): JSONObject {
        require(depth <= MAX_DEPTH) { "AppFunction result exceeds maximum depth" }
        return JSONObject().apply {
            document.propertyNames.sorted().take(MAX_PROPERTIES).forEach { name ->
                put(name, jsonValue(document.getProperty(name), schema?.optJSONObject("properties")?.optJSONObject(name), depth))
            }
        }
    }

    private fun jsonValue(value: Any?, schema: JSONObject?, depth: Int): Any = when (value) {
        null -> JSONObject.NULL
        is Array<*> -> JSONArray().apply {
            value.take(MAX_ARRAY_ITEMS).forEach { item -> put(when (item) {
                is GenericDocument -> toJson(item, itemSchema(schema), depth + 1)
                is ByteArray -> Base64.encodeToString(item, Base64.NO_WRAP)
                null -> JSONObject.NULL
                else -> item
            }) }
        }.let { unwrapScalar(it, schema) }
        is LongArray -> JSONArray().apply { value.take(MAX_ARRAY_ITEMS).forEach(::put) }.let { unwrapScalar(it, schema) }
        is DoubleArray -> JSONArray().apply { value.take(MAX_ARRAY_ITEMS).forEach(::put) }.let { unwrapScalar(it, schema) }
        is BooleanArray -> JSONArray().apply { value.take(MAX_ARRAY_ITEMS).forEach(::put) }.let { unwrapScalar(it, schema) }
        else -> value
    }

    private fun unwrapScalar(value: JSONArray, schema: JSONObject?): Any =
        if (schema?.optString("type") != "array" && value.length() == 1) value.get(0) else value

    private fun itemSchema(schema: JSONObject?): JSONObject? = if (schema?.optString("type") == "array") schema.optJSONObject("items") else schema
    private class DocumentBuilder(namespace: String, id: String, schema: String) : GenericDocument.Builder<DocumentBuilder>(namespace, id, schema)

    private const val NAMESPACE = "osnative-agent"
    private const val MAX_DEPTH = 8
    private const val MAX_PROPERTIES = 128
    private const val MAX_ARRAY_ITEMS = 512
    private const val MAX_STRING_CHARS = 128 * 1024
}
