package com.phoneuse.mdidi.appfunctions

import android.app.appsearch.GenericDocument
import org.json.JSONArray
import org.json.JSONObject

/** The Ride response schemas contain only document arrays. Nullable scalars
 * are absent in GenericDocument; availability flags preserve unknown vs zero. */
internal object RideAppFunctionCodec {
    fun scalarString(document: GenericDocument, name: String, maximum: Int, required: Boolean): String {
        if (name !in document.propertyNames) {
            require(!required) { "missing $name" }
            return ""
        }
        val values = document.getProperty(name)
        require(values is Array<*> && values.size == 1 && values[0] is String) { "$name must be one string" }
        return (values[0] as String).trim().also {
            require(it.length <= maximum && (!required || it.isNotEmpty())) { "$name is invalid" }
        }
    }

    fun encode(value: JSONObject, schema: String, id: String = "result", depth: Int = 0): GenericDocument {
        require(depth <= 6) { "result nesting is too deep" }
        val builder = GenericDocument.Builder<GenericDocument.Builder<*>>("didi", id.take(200), schema.take(200))
        value.keys().forEach { name ->
            when (val item = value.get(name)) {
                JSONObject.NULL -> Unit
                is String -> builder.setPropertyString(name, item.take(16_000))
                is Boolean -> builder.setPropertyBoolean(name, item)
                is Byte, is Short, is Int, is Long -> builder.setPropertyLong(name, (item as Number).toLong())
                is Number -> builder.setPropertyDouble(name, item.toDouble())
                is JSONObject -> builder.setPropertyDocument(name, encode(item, "$schema.$name", "$id-$name", depth + 1))
                is JSONArray -> setArray(builder, name, item, schema, id, depth)
                else -> throw IllegalArgumentException("unsupported result property $name")
            }
        }
        return builder.build()
    }

    private fun setArray(
        builder: GenericDocument.Builder<*>,
        name: String,
        values: JSONArray,
        schema: String,
        id: String,
        depth: Int,
    ) {
        if (values.length() == 0) {
            require(name in setOf("content", "items")) { "empty array has no declared document item type: $name" }
            // Current result arrays are TextContent/EstimateItem documents. Keep
            // a typed empty array so a valid empty collection is not unknown.
            builder.setPropertyDocument(name, *emptyArray<GenericDocument>())
            return
        }
        when (values.get(0)) {
            is String -> builder.setPropertyString(name, *Array(values.length()) { values.getString(it).take(16_000) })
            is Boolean -> builder.setPropertyBoolean(name, *BooleanArray(values.length()) { values.getBoolean(it) })
            is Byte, is Short, is Int, is Long -> builder.setPropertyLong(name, *LongArray(values.length()) { values.getLong(it) })
            is Number -> builder.setPropertyDouble(name, *DoubleArray(values.length()) { values.getDouble(it) })
            is JSONObject -> builder.setPropertyDocument(
                name,
                *Array(values.length()) { encode(values.getJSONObject(it), "$schema.$name", "$id-$name-$it", depth + 1) },
            )
            else -> throw IllegalArgumentException("unsupported result array $name")
        }
    }

}
