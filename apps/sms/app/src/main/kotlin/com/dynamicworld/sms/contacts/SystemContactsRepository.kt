package com.dynamicworld.sms.contacts

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.ContactsContract
import android.telephony.PhoneNumberUtils
import android.util.Log
import androidx.core.content.ContextCompat

data class SystemContact(
    val contactId: Long,
    val lookupKey: String,
    val displayName: String,
    val phone: String,
    val photoThumbnailUri: String = "",
) {
    val contactUri: Uri
        get() = ContactsContract.Contacts.getLookupUri(contactId, lookupKey)
            ?: ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, contactId)

    fun matches(address: String): Boolean = phoneAddressesMatch(phone, address)
}

data class BenchmarkContactSeed(
    val displayName: String,
    val phone: String,
    val photoBytes: ByteArray? = null,
)

/**
 * The Android ContactsProvider is the single source of truth for people.
 *
 * Messages intentionally does not keep an App-private address book. Episode
 * setup writes tagged RawContacts through the framework provider, while UI
 * reads and user-created contacts use the same provider visible to every App.
 */
class SystemContactsRepository(context: Context) {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver

    fun canRead(): Boolean = ContextCompat.checkSelfPermission(
        appContext,
        Manifest.permission.READ_CONTACTS,
    ) == PackageManager.PERMISSION_GRANTED

    fun canWrite(): Boolean = ContextCompat.checkSelfPermission(
        appContext,
        Manifest.permission.WRITE_CONTACTS,
    ) == PackageManager.PERMISSION_GRANTED

    fun listContacts(): List<SystemContact> {
        if (!canRead()) return emptyList()
        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.Contacts.PHOTO_THUMBNAIL_URI,
        )
        return try {
            val rows = mutableListOf<SystemContact>()
            resolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                projection,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY} COLLATE NOCASE ASC",
            )?.use { cursor ->
                val contactId = cursor.getColumnIndexOrThrow(
                    ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                )
                val lookupKey = cursor.getColumnIndexOrThrow(
                    ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY,
                )
                val displayName = cursor.getColumnIndexOrThrow(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME_PRIMARY,
                )
                val number = cursor.getColumnIndexOrThrow(
                    ContactsContract.CommonDataKinds.Phone.NUMBER,
                )
                val photoThumbnailUri = cursor.getColumnIndex(
                    ContactsContract.Contacts.PHOTO_THUMBNAIL_URI,
                )
                while (cursor.moveToNext()) {
                    val phone = cursor.getString(number).orEmpty().trim()
                    if (phone.isBlank()) continue
                    rows += SystemContact(
                        contactId = cursor.getLong(contactId),
                        lookupKey = cursor.getString(lookupKey).orEmpty(),
                        displayName = cursor.getString(displayName).orEmpty().ifBlank { phone },
                        phone = phone,
                        photoThumbnailUri = if (photoThumbnailUri >= 0) {
                            cursor.getString(photoThumbnailUri).orEmpty()
                        } else "",
                    )
                }
            }
            rows.distinctBy { contact ->
                "${contact.contactId}:${normalizePhoneAddress(contact.phone)}"
            }
        } catch (error: Exception) {
            Log.e(TAG, "Unable to read system contacts", error)
            emptyList()
        }
    }

    fun findByPhone(phone: String): SystemContact? =
        listContacts().firstOrNull { it.matches(phone) }

    fun findPhoneByName(name: String): String? {
        val requested = name.trim()
        if (requested.isBlank()) return null
        return listContacts().firstOrNull {
            it.displayName.equals(requested, ignoreCase = true)
        }?.phone
    }

    /** User-visible "Add contact" action; the contact remains episode-scoped. */
    fun createContact(displayName: String, phone: String): Boolean {
        if (!canWrite()) return false
        val cleanName = displayName.trim()
        val cleanPhone = phone.trim()
        if (cleanName.isBlank() || cleanPhone.isBlank()) return false
        if (findByPhone(cleanPhone) != null) return true
        return try {
            resolver.applyBatch(
                ContactsContract.AUTHORITY,
                contactInsertOperations(
                    cleanName,
                    cleanPhone,
                    sourceId = "${BENCHMARK_SOURCE_PREFIX}user:${normalizePhoneAddress(cleanPhone)}",
                    disableAggregation = false,
                    photoBytes = null,
                ),
            )
            true
        } catch (error: Exception) {
            Log.e(TAG, "Unable to create system contact", error)
            false
        }
    }

    /**
     * Replace only contacts owned by DynamicWorld. This includes contacts
     * created through Messages during the previous episode; unrelated device
     * accounts and contacts remain untouched.
     */
    fun replaceBenchmarkContacts(contacts: List<BenchmarkContactSeed>) {
        check(canWrite()) { "WRITE_CONTACTS is required before Messages RESET" }
        resolver.delete(
            ContactsContract.RawContacts.CONTENT_URI,
            "${ContactsContract.RawContacts.SOURCE_ID} LIKE ?",
            arrayOf("$BENCHMARK_SOURCE_PREFIX%"),
        )
        contacts.forEach { contact ->
            val cleanName = contact.displayName.trim()
            val cleanPhone = contact.phone.trim()
            if (cleanName.isBlank() || cleanPhone.isBlank()) return@forEach
            resolver.applyBatch(
                ContactsContract.AUTHORITY,
                contactInsertOperations(
                    displayName = cleanName,
                    phone = cleanPhone,
                    sourceId = "$BENCHMARK_SOURCE_PREFIX${normalizePhoneAddress(cleanPhone)}",
                    // Episode fixtures represent distinct people even when
                    // display names are identical. Android's heuristic
                    // aggregation would otherwise merge two seeded people
                    // into one contact with two phone rows.
                    disableAggregation = true,
                    photoBytes = contact.photoBytes,
                ),
            )
        }
    }

    fun observe(onChanged: () -> Unit): AutoCloseable {
        val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                onChanged()
            }

            override fun onChange(selfChange: Boolean, uri: Uri?) {
                onChanged()
            }
        }
        return try {
            resolver.registerContentObserver(
                ContactsContract.Contacts.CONTENT_URI,
                true,
                observer,
            )
            AutoCloseable { resolver.unregisterContentObserver(observer) }
        } catch (error: SecurityException) {
            Log.w(TAG, "Contacts observer is waiting for READ_CONTACTS", error)
            AutoCloseable { }
        }
    }

    private fun contactInsertOperations(
        displayName: String,
        phone: String,
        sourceId: String?,
        disableAggregation: Boolean,
        photoBytes: ByteArray?,
    ): ArrayList<ContentProviderOperation> {
        val operations = arrayListOf(
            ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
            .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null)
            .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null)
            .apply {
                if (sourceId != null) {
                    withValue(ContactsContract.RawContacts.SOURCE_ID, sourceId)
                }
                if (disableAggregation) {
                    withValue(
                        ContactsContract.RawContacts.AGGREGATION_MODE,
                        ContactsContract.RawContacts.AGGREGATION_MODE_DISABLED,
                    )
                }
            }
            .build(),
        ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
            .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
            .withValue(
                ContactsContract.Data.MIMETYPE,
                ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE,
            )
            .withValue(
                ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME,
                displayName,
            )
            .build(),
        ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
            .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
            .withValue(
                ContactsContract.Data.MIMETYPE,
                ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE,
            )
            .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, phone)
            .withValue(
                ContactsContract.CommonDataKinds.Phone.TYPE,
                ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE,
            )
            .build(),
        )
        if (photoBytes != null && photoBytes.isNotEmpty()) {
            operations += ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
                .withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(
                    ContactsContract.Data.MIMETYPE,
                    ContactsContract.CommonDataKinds.Photo.CONTENT_ITEM_TYPE,
                )
                .withValue(ContactsContract.CommonDataKinds.Photo.PHOTO, photoBytes)
                .build()
        }
        return operations
    }

    companion object {
        private const val TAG = "SystemContacts"
        private const val BENCHMARK_SOURCE_PREFIX = "dynamicworld:"
    }
}

fun normalizePhoneAddress(value: String): String = value.trim().filter { it.isDigit() || it == '+' }

fun phoneAddressesMatch(left: String, right: String): Boolean {
    val leftTrimmed = left.trim()
    val rightTrimmed = right.trim()
    if (leftTrimmed.equals(rightTrimmed, ignoreCase = true)) return true
    if (leftTrimmed.isBlank() || rightTrimmed.isBlank()) return false
    return PhoneNumberUtils.compare(leftTrimmed, rightTrimmed)
}
