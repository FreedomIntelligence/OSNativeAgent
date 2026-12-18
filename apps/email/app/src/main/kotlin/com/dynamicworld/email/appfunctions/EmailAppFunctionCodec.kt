package com.dynamicworld.email.appfunctions

import android.app.appsearch.GenericDocument
import org.json.JSONArray
import org.json.JSONObject

/** The same generated function contract controls scalar/array cardinality at runtime. */
class EmailAppFunctionCodec(private val contract: JSONObject) {
    fun function(name: String): JSONObject? = contract.getJSONArray("functions").let { functions ->
        (0 until functions.length()).map { functions.getJSONObject(it) }.firstOrNull { it.getString("name") == name }
    }
    private fun resolve(schema: JSONObject): JSONObject {
        val reference = schema.optString("\$ref")
        return if (reference.isBlank()) schema else {
            require(reference.startsWith("#/definitions/")) { "unsupported contract reference" }
            resolve(contract.getJSONObject("definitions").getJSONObject(reference.substringAfterLast('/')))
        }
    }
    fun parameters(document: GenericDocument, schema: JSONObject): JSONObject = decodeObject(document, resolve(schema), 0)
    private fun decodeObject(document: GenericDocument, schema: JSONObject, depth: Int): JSONObject {
        require(depth < 10) { "input nesting is too deep" }
        val properties = schema.optJSONObject("properties") ?: JSONObject()
        val required = schema.optJSONArray("required") ?: JSONArray()
        for (index in 0 until required.length()) require(required.getString(index) in document.propertyNames) { "missing ${required.getString(index)}" }
        return JSONObject().also { result -> document.propertyNames.forEach { name ->
            require(properties.has(name)) { "unknown parameter $name" }
            val type = resolve(properties.getJSONObject(name))
            val raw = requireNotNull(document.getProperty(name)) { "null property $name" }
            result.put(name, decodeValue(raw, type, name, depth + 1))
        } }
    }
    private fun decodeValue(raw: Any, schema: JSONObject, name: String, depth: Int): Any {
        if (schema.getString("type") == "array") {
            val item = resolve(schema.getJSONObject("items"))
            return JSONArray().also { array -> when (raw) {
                is Array<*> -> raw.forEach { value -> array.put(decodeScalar(value, item, name, depth)) }
                is LongArray -> raw.forEach { array.put(decodeScalar(it, item, name, depth)) }
                is BooleanArray -> raw.forEach { array.put(decodeScalar(it, item, name, depth)) }
                is DoubleArray -> raw.forEach { array.put(decodeScalar(it, item, name, depth)) }
                else -> throw IllegalArgumentException("$name has an invalid array type")
            } }
        }
        val item = when (raw) {
            is Array<*> -> { require(raw.size == 1) { "$name must have exactly one value" }; raw[0] }
            is LongArray -> { require(raw.size == 1) { "$name must have exactly one value" }; raw[0] }
            is BooleanArray -> { require(raw.size == 1) { "$name must have exactly one value" }; raw[0] }
            is DoubleArray -> { require(raw.size == 1) { "$name must have exactly one value" }; raw[0] }
            else -> throw IllegalArgumentException("$name has an invalid property type")
        }
        return decodeScalar(item, schema, name, depth)
    }
    private fun decodeScalar(value: Any?, schema: JSONObject, name: String, depth: Int): Any = when (schema.getString("type")) {
        "string" -> { require(value is String) { "$name must be a string" }; value }
        "integer" -> { require(value is Long) { "$name must be an integer" }; value }
        "number" -> { require(value is Number) { "$name must be a number" }; value }
        "boolean" -> { require(value is Boolean) { "$name must be a boolean" }; value }
        "object" -> { require(value is GenericDocument) { "$name must be an object" }; decodeObject(value, schema, depth) }
        else -> throw IllegalArgumentException("unsupported input type for $name")
    }
    fun result(value: JSONObject, schema: JSONObject, function: String): GenericDocument = encodeObject(value, resolve(schema), "dynamicworld.email.$function.result", "result", 0)
    private fun encodeObject(value: JSONObject, schema: JSONObject, qualifiedName: String, id: String, depth: Int): GenericDocument {
        require(depth < 10) { "result nesting is too deep" }
        val builder = GenericDocument.Builder<GenericDocument.Builder<*>>("email", id, qualifiedName)
        val properties = schema.optJSONObject("properties") ?: JSONObject()
        val required = schema.optJSONArray("required") ?: JSONArray()
        for (index in 0 until required.length()) require(value.has(required.getString(index))) { "result missing ${required.getString(index)}" }
        properties.keys().forEach { name -> if (value.has(name) && !value.isNull(name)) {
            val type = resolve(properties.getJSONObject(name))
            val current = value.get(name)
            when (type.getString("type")) {
                "string" -> builder.setPropertyString(name, value.getString(name))
                "integer" -> builder.setPropertyLong(name, value.getLong(name))
                "number" -> builder.setPropertyDouble(name, value.getDouble(name))
                "boolean" -> builder.setPropertyBoolean(name, value.getBoolean(name))
                "object" -> builder.setPropertyDocument(name, encodeObject(current as JSONObject, type, "$qualifiedName.$name", "$id-$name", depth + 1))
                "array" -> {
                    val array = current as JSONArray
                    val item = resolve(type.getJSONObject("items"))
                    when (item.getString("type")) {
                        "string" -> builder.setPropertyString(name, *Array(array.length()) { array.getString(it) })
                        "integer" -> builder.setPropertyLong(name, *LongArray(array.length()) { array.getLong(it) })
                        "number" -> builder.setPropertyDouble(name, *DoubleArray(array.length()) { array.getDouble(it) })
                        "boolean" -> builder.setPropertyBoolean(name, *BooleanArray(array.length()) { array.getBoolean(it) })
                        "object" -> builder.setPropertyDocument(name, *Array(array.length()) { encodeObject(array.getJSONObject(it), item, "$qualifiedName.$name", "$id-$name-$it", depth + 1) })
                        else -> throw IllegalArgumentException("unsupported result array")
                    }
                }
                else -> throw IllegalArgumentException("unsupported result type")
            }
        } }
        return builder.build()
    }
}
