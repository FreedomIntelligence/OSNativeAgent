package com.phoneuse.mqq.data

import android.content.Context

/** App preferences are distinct from Android permission and per-conversation mute. */
class NotificationPreferences(context: Context, name: String = "message_notifications") {
    private val preferences = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    var enabled: Boolean
        get() = preferences.getBoolean("enabled", true)
        set(value) { check(preferences.edit().putBoolean("enabled", value).commit()) }
    var preview: Boolean
        get() = preferences.getBoolean("preview", true)
        set(value) { check(preferences.edit().putBoolean("preview", value).commit()) }
    var doNotDisturb: Boolean
        get() = preferences.getBoolean("do_not_disturb", false)
        set(value) { check(preferences.edit().putBoolean("do_not_disturb", value).commit()) }
    fun allows(muted: Boolean): Boolean = enabled && !doNotDisturb && !muted
    fun title(sender: String): String = if (preview) sender else "QQ"
    fun body(content: String): String = if (preview) content else "你收到一条新消息"
    fun reset() { check(preferences.edit().clear().commit()) }
}
