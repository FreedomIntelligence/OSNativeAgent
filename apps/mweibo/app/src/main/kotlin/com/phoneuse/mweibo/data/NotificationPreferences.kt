package com.phoneuse.mweibo.data

import android.content.Context

/** The settings screen and background delivery read the same persistent policy. */
class NotificationPreferences(context: Context) {
    private val store = context.getSharedPreferences("notification_preferences", Context.MODE_PRIVATE)
    fun enabled(key: String): Boolean = store.getBoolean(key, true)
    fun set(key: String, value: Boolean) { store.edit().putBoolean(key, value).apply() }
    fun reset() { store.edit().clear().commit() }
}
