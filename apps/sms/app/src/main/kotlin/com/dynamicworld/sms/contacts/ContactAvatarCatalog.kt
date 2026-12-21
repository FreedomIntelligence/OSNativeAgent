package com.dynamicworld.sms.contacts

import android.content.Context
import androidx.annotation.DrawableRes
import com.dynamicworld.sms.R

/**
 * Publication-safe portraits for explicitly seeded fictional contacts.
 *
 * The bytes are written into Android ContactsProvider during RESET. Messages
 * subsequently reads only PHOTO_THUMBNAIL_URI, so the App, Android Contacts,
 * Provider readback, and process restart all share the framework-owned photo.
 */
object ContactAvatarCatalog {
    data class Asset(
        val key: String,
        @DrawableRes val drawableRes: Int,
        val label: String,
    )

    private val assets = listOf(
        Asset("maya", R.drawable.contact_avatar_maya_generated, "Fictional contact portrait for Maya Chen"),
        Asset("priya", R.drawable.contact_avatar_priya_generated, "Fictional contact portrait for Priya Shah"),
        Asset("noah", R.drawable.contact_avatar_noah_generated, "Fictional contact portrait for Noah Kim"),
        Asset("lina", R.drawable.contact_avatar_lina_generated, "Fictional contact portrait for Lina Zhao"),
        Asset("elena", R.drawable.contact_avatar_elena_generated, "Fictional contact portrait for Elena Rossi"),
    )
    private val byKey = assets.associateBy(Asset::key)

    fun allAssets(): List<Asset> = assets

    fun bytes(context: Context, key: String?): ByteArray? {
        val asset = byKey[key?.trim()?.lowercase()] ?: return null
        return context.resources.openRawResource(asset.drawableRes).use { it.readBytes() }
    }
}
