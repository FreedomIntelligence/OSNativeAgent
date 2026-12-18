package com.dynamicworld.fooddelivery.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class FoodSavedAddress(
    val id: String,
    val label: String,
    val address: String,
    val notes: String,
)

/** App-owned address book shared by the product UI and benchmark RESET boundary. */
class FoodAddressStore(context: Context) {
    private val preferences = context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)

    fun list(): List<FoodSavedAddress> = runCatching {
        val array = JSONArray(preferences.getString(KEY_ADDRESSES, "[]"))
        (0 until array.length()).mapNotNull { index ->
            val value = array.optJSONObject(index) ?: return@mapNotNull null
            val address = value.optString("address").trim()
            if (address.isBlank()) return@mapNotNull null
            FoodSavedAddress(
                id = value.optString("id").ifBlank { "address_$index" },
                label = value.optString("label").ifBlank { "Saved address" },
                address = address,
                notes = value.optString("notes").trim(),
            )
        }
    }.getOrDefault(emptyList())

    fun save(label: String, address: String, notes: String): FoodSavedAddress {
        val normalized = address.trim()
        val current = list().toMutableList()
        val existing = current.indexOfFirst { it.address.equals(normalized, ignoreCase = true) }
        val saved = FoodSavedAddress(
            id = if (existing >= 0) current[existing].id else "address_${System.currentTimeMillis()}",
            label = label.trim(),
            address = normalized,
            notes = notes.trim(),
        )
        if (existing >= 0) current[existing] = saved else current.add(0, saved)
        write(current)
        return saved
    }

    fun replaceAll(addresses: List<FoodSavedAddress>) {
        write(addresses)
        preferences.edit().remove(KEY_LAST_SELECTED).apply()
    }

    fun delete(id: String) = write(list().filterNot { it.id == id })

    fun select(address: String) {
        preferences.edit().putString(KEY_LAST_SELECTED, address.trim()).apply()
    }

    fun lastSelected(): String = preferences.getString(KEY_LAST_SELECTED, "").orEmpty()

    private fun write(addresses: List<FoodSavedAddress>) {
        val array = JSONArray()
        addresses.forEach { item ->
            array.put(
                JSONObject()
                    .put("id", item.id)
                    .put("label", item.label)
                    .put("address", item.address)
                    .put("notes", item.notes),
            )
        }
        preferences.edit().putString(KEY_ADDRESSES, array.toString()).apply()
    }

    companion object {
        const val PREFERENCES = "food_addresses"
        private const val KEY_ADDRESSES = "addresses_json"
        private const val KEY_LAST_SELECTED = "last_selected"
    }
}
