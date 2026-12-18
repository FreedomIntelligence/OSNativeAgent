package org.osnative.agent.systemtools

import org.osnative.agent.ui.ConfirmationPolicy
import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.broker.Backend
import org.osnative.agent.broker.BrokerRequest
import org.osnative.agent.broker.BrokerResult
import org.osnative.agent.storage.ArtifactRecord
import org.osnative.agent.storage.ArtifactStore
import org.osnative.agent.ui.TaskConfirmationWaivers
import org.osnative.agent.storage.SharedStorageAccess
import org.osnative.agent.storage.SharedStorageAccessException
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.time.Duration
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.text.Normalizer

/** Real Android implementations behind the frozen eight-entry compatibility surface. */
class OSDeviceToolExecutor(
    private val context: Context,
    private val artifacts: ArtifactStore,
    private val confirm: (JSONObject) -> Boolean,
) {
    private val contract = OSDeviceToolContract(context)
    private val bindings = SystemToolBindingRegistry(context)

    fun execute(entryTool: String, request: BrokerRequest, actionId: String?): BrokerResult = try {
        when {
            entryTool in OSDeviceToolContract.SCHEMA_TOOL_NAMES -> BrokerResult.success(
                compatibilityEnvelope(contract.schemaTools(entryTool)),
                Backend.OS_NATIVE_SYSTEM_API,
            )
            entryTool == "call_device_tool" -> call(request, actionId)
            else -> BrokerResult.failure(
                "unavailable",
                "UNKNOWN_OS_DEVICE_ENTRY",
                "$entryTool is not in the OS device-tool contract",
                Backend.ADAPTER_POLICY,
            )
        }
    } catch (error: OSSystemAccessException) {
        BrokerResult.failure(error.status, error.code, error.message, error.backend)
    } catch (error: SharedStorageAccessException) {
        BrokerResult.failure(if (error.code == "SHARED_STORAGE_ACCESS_REQUIRED") "user_action_required" else "denied",
            error.code, safe(error), Backend.OS_NATIVE_SYSTEM_API)
    } catch (error: SecurityException) {
        BrokerResult.failure("denied", "ANDROID_PERMISSION_DENIED", safe(error), Backend.OS_NATIVE_SYSTEM_API)
    } catch (error: IllegalArgumentException) {
        BrokerResult.failure("failed", "INVALID_ARGUMENT", safe(error), Backend.OS_NATIVE_SYSTEM_API)
    } catch (error: Exception) {
        BrokerResult.failure("failed", "OS_DEVICE_TOOL_FAILED", safe(error), Backend.OS_NATIVE_SYSTEM_API, true)
    }

    private fun call(request: BrokerRequest, actionId: String?): BrokerResult {
        val toolName = request.arguments.getString("toolName").trim()
        require(toolName.isNotEmpty()) { "toolName must be a non-empty string" }
        val arguments = request.arguments.getJSONObject("arguments")
        val definition = contract.subtool(toolName) ?: return BrokerResult.failure(
            "unavailable",
            "UNKNOWN_DEVICE_TOOL",
            "Use a name returned by an OS get_xxx_tool_schema entry",
            Backend.ADAPTER_POLICY,
        )
        val violations = validate(definition.parameters, arguments)
        require(violations.isEmpty()) { violations.joinToString("; ").take(512) }

        val bound = bindings.execute(
            toolName,
            arguments,
            actionId,
            beforeCall = if (toolName == "send_message") ({
                val number = arguments.getString("phoneNumber").trim().take(200)
                val content = arguments.getString("content").take(4_000)
                // The user already allowed messages to this recipient for the delegated task.
                val waived = !ConfirmationPolicy.confirmsEverydayActions()
                    || TaskConfirmationWaivers.covers(request.sessionId, "send_message", number)
                if (!waived && !confirm(JSONObject().put("title", "Send message?").put("message", "To: $number\n\n${content.take(500)}"))) {
                    throw OSSystemAccessException("denied", "USER_CANCELLED", "The user cancelled the message")
                }
            }) else null,
        )
        val result = if (bound != null) {
            if (bound.noData) NO_DATA else requireNotNull(bound.result)
        } else when (toolName) {
            "create_calendar_event", "search_calendar_event", "modify_calendar_event", "delete_calendar_event" ->
                throw OSSystemAccessException(
                    "unavailable",
                    "CALENDAR_APPFUNCTION_FACADE_REQUIRED",
                    "Calendar system children execute through the host OS facade and the installed Calendar AppFunction provider",
                    Backend.ANDROID_APPFUNCTIONS,
                )
            "search_contact" -> searchContact(arguments)
            "call_phone" -> callPhone(arguments)
            "search_message", "send_message" -> throw IllegalStateException("Messages OS app binding was not resolved")
            "search_file" -> searchFile(arguments)
            "upload_file" -> uploadMedia(request.sessionId, arguments.get("fileInfos"), false)
            "save_file_to_file_manager" -> saveFile(request.sessionId, arguments)
            "search_photo" -> searchPhoto(arguments)
            "upload_photo" -> uploadMedia(request.sessionId, arguments.get("photoInfos"), true)
            "save_photo_to_gallery" -> savePhoto(request.sessionId, arguments)
            else -> throw IllegalStateException("contract dispatcher is incomplete for $toolName")
        }
        val details = if (result === NO_DATA) noDataDetails() else JSONObject()
            .put("code", 0)
            .put("flags", 0)
            .put("result", result)
        return BrokerResult.success(
            compatibilityEnvelope(details),
            bound?.backend ?: backendFor(toolName),
            actionId.takeIf { definition.sideEffect != "none" },
        )
    }

    private fun createCalendarEvent(arguments: JSONObject): JSONObject {
        requirePermission(Manifest.permission.WRITE_CALENDAR, "WRITE_CALENDAR_PERMISSION_REQUIRED")
        val start = parseTime(arguments.getString("dtStart"), HYPHEN_TIME)
        val end = parseTime(arguments.getString("dtEnd"), HYPHEN_TIME)
        require(end >= start) { "dtEnd must not be earlier than dtStart" }
        val calendarId = writableCalendarId()
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calendarId)
            put(CalendarContract.Events.TITLE, arguments.getString("title").take(500))
            put(CalendarContract.Events.DTSTART, start)
            put(CalendarContract.Events.DTEND, end)
            put(CalendarContract.Events.EVENT_TIMEZONE, ZoneId.systemDefault().id)
            arguments.optString("description").takeIf(String::isNotBlank)?.let { put(CalendarContract.Events.DESCRIPTION, it.take(8_000)) }
            arguments.optString("eventLocation", arguments.optString("location")).takeIf(String::isNotBlank)
                ?.let { put(CalendarContract.Events.EVENT_LOCATION, it.take(500)) }
        }
        val uri = context.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
            ?: throw IllegalStateException("Calendar provider did not create the event")
        return JSONObject().put("entityId", ContentUris.parseId(uri).toString())
    }

    private fun searchCalendarEvent(arguments: JSONObject): Any {
        requirePermission(Manifest.permission.READ_CALENDAR, "READ_CALENDAR_PERMISSION_REQUIRED")
        val start = parseTime(arguments.getString("startTime"), COMPACT_TIME)
        val end = parseTime(arguments.getString("endTime"), COMPACT_TIME)
        require(end >= start) { "endTime must not be earlier than startTime" }
        require(Duration.ofMillis(end - start) <= Duration.ofDays(28)) { "calendar query window must not exceed 28 days" }
        val uri = CalendarContract.Instances.CONTENT_URI.buildUpon().also {
            ContentUris.appendId(it, start)
            ContentUris.appendId(it, end)
        }.build()
        val projection = arrayOf(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.CALENDAR_ID,
            CalendarContract.Instances.TITLE,
            CalendarContract.Instances.DESCRIPTION,
            CalendarContract.Instances.EVENT_LOCATION,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.ALL_DAY,
            CalendarContract.Instances.EVENT_TIMEZONE,
        )
        val query = normalized(arguments.optString("title"))
        val items = JSONArray()
        context.contentResolver.query(uri, projection, null, null, "${CalendarContract.Instances.BEGIN} ASC")?.use { cursor ->
            while (cursor.moveToNext() && items.length() < 200) {
                val title = cursor.getString(2).orEmpty()
                val description = cursor.getString(3).orEmpty()
                val location = cursor.getString(4).orEmpty()
                if (query.isNotEmpty() && listOf(title, description, location).none { normalized(it).contains(query) }) continue
                val eventId = cursor.getLong(0).toString()
                items.put(JSONObject()
                    .put("accountId", cursor.getLong(1))
                    .put("entityName", "CalendarEvent")
                    .put("entityId", eventId)
                    .put("instanceId", eventId)
                    .put("title", title)
                    .put("description", description)
                    .put("dtStart", cursor.getLong(5))
                    .put("dtEnd", cursor.getLong(6))
                    .put("eventLocation", location)
                    .put("isAllDay", cursor.getInt(7))
                    .put("timeZone", cursor.getString(8) ?: ZoneId.systemDefault().id))
            }
        }
        return if (items.length() == 0) NO_DATA else JSONObject().put("count", items.length()).put("items", items)
    }

    private fun writableCalendarId(): Long {
        requirePermission(Manifest.permission.READ_CALENDAR, "READ_CALENDAR_PERMISSION_REQUIRED")
        val projection = arrayOf(CalendarContract.Calendars._ID, CalendarContract.Calendars.IS_PRIMARY)
        val selection = "${CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL}>=? AND ${CalendarContract.Calendars.VISIBLE}=1"
        val args = arrayOf(CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR.toString())
        return context.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            projection,
            selection,
            args,
            "${CalendarContract.Calendars.IS_PRIMARY} DESC, ${CalendarContract.Calendars._ID} ASC",
        )?.use { cursor -> if (cursor.moveToFirst()) cursor.getLong(0) else null }
            ?: throw OSSystemAccessException("unavailable", "NO_WRITABLE_CALENDAR", "Android has no visible writable calendar")
    }

    private data class ContactValue(
        val id: String,
        var name: String,
        var company: String = "",
        var jobTitle: String = "",
        var note: String = "",
        val phones: LinkedHashSet<String> = linkedSetOf(),
        val emails: LinkedHashSet<String> = linkedSetOf(),
        val groupIds: LinkedHashSet<String> = linkedSetOf(),
        val searchable: LinkedHashSet<String> = linkedSetOf(),
    )

    private fun searchContact(arguments: JSONObject): Any {
        requirePermission(Manifest.permission.READ_CONTACTS, "READ_CONTACTS_PERMISSION_REQUIRED")
        val query = normalized(arguments.getString("name"))
        val groups = contactGroups()
        val values = linkedMapOf<String, ContactValue>()
        val projection = arrayOf(
            ContactsContract.Data.CONTACT_ID,
            ContactsContract.Data.DISPLAY_NAME_PRIMARY,
            ContactsContract.Data.MIMETYPE,
            ContactsContract.Data.DATA1,
            ContactsContract.Data.DATA2,
            ContactsContract.Data.DATA3,
            ContactsContract.Data.DATA4,
        )
        context.contentResolver.query(ContactsContract.Data.CONTENT_URI, projection, null, null, "${ContactsContract.Data.CONTACT_ID} ASC")?.use { cursor ->
            var rows = 0
            while (cursor.moveToNext() && rows++ < 20_000) {
                val id = cursor.getLong(0).toString()
                val value = values.getOrPut(id) { ContactValue(id, cursor.getString(1).orEmpty()) }
                val mime = cursor.getString(2).orEmpty()
                val data = (3..6).map { cursor.getString(it).orEmpty() }
                value.searchable += data.filter(String::isNotBlank)
                when (mime) {
                    ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE -> if (data[0].isNotBlank()) value.phones += data[0]
                    ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE -> if (data[0].isNotBlank()) value.emails += data[0]
                    ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE -> {
                        value.company = data[0]
                        value.jobTitle = data[3]
                    }
                    ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE -> value.note = data[0]
                    ContactsContract.CommonDataKinds.GroupMembership.CONTENT_ITEM_TYPE -> if (data[0].isNotBlank()) value.groupIds += data[0]
                }
            }
        }
        val items = values.values.asSequence().filter { value ->
            val haystack = buildList {
                add(value.name); add(value.company); add(value.jobTitle); add(value.note)
                addAll(value.searchable); addAll(value.groupIds.mapNotNull(groups::get))
            }
            query.isEmpty() || haystack.any { normalized(it).contains(query) }
        }.take(200).map { value ->
            JSONObject()
                .put("entityName", "Contact")
                .put("entityId", value.id)
                .put("name", value.name)
                .put("englishName", "")
                .put("phoneNumbers", JSONArray(value.phones.toList()))
                .put("emails", JSONArray(value.emails.toList()))
                .put("company", value.company)
                .put("jobTitle", value.jobTitle)
                .put("note", value.note)
                .put("groups", JSONArray(value.groupIds.mapNotNull(groups::get)))
        }.toList()
        return if (items.isEmpty()) NO_DATA else JSONObject().put("count", items.size).put("items", JSONArray(items))
    }

    private fun contactGroups(): Map<String, String> = buildMap {
        context.contentResolver.query(
            ContactsContract.Groups.CONTENT_URI,
            arrayOf(ContactsContract.Groups._ID, ContactsContract.Groups.TITLE),
            null,
            null,
            null,
        )?.use { cursor -> while (cursor.moveToNext()) put(cursor.getLong(0).toString(), cursor.getString(1).orEmpty()) }
    }

    private fun callPhone(arguments: JSONObject): JSONObject {
        requirePermission(Manifest.permission.CALL_PHONE, "CALL_PHONE_PERMISSION_REQUIRED")
        val number = arguments.getString("phoneNumber").trim().take(40)
        require(number.isNotBlank()) { "phoneNumber must not be blank" }
        val slotId = arguments.optInt("slotId", 0)
        require(slotId == 0) { "this build can only use Android's default calling subscription (slotId=0)" }
        if (ConfirmationPolicy.confirmsEverydayActions()
            && !confirm(JSONObject().put("title", "Place phone call?").put("message", "Call $number?"))) {
            throw OSSystemAccessException("denied", "USER_CANCELLED", "The user cancelled the phone call")
        }
        val intent = Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(number)}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(context.packageManager) == null) {
            throw OSSystemAccessException("unavailable", "NO_CALL_HANDLER", "No Android call handler is installed")
        }
        context.startActivity(intent)
        return JSONObject().put("action", "call_phone").put("phoneNumber", number).put("slotId", slotId).put("status", "started")
    }

    private fun searchFile(arguments: JSONObject): JSONObject =
        DocumentFileAccess(context).search(arguments.getString("query"))

    private fun uploadMedia(sessionId: String, raw: Any, photo: Boolean): JSONObject {
        val infos = jsonArray(raw)
        if (!photo) require(infos.length() <= 5) { "upload_file accepts at most 5 items" }
        val count = minOf(5, infos.length())
        val urls = JSONArray()
        val items = JSONArray()
        repeat(count) { index ->
            val info = when (val value = infos.get(index)) {
                is JSONObject -> value
                is String -> JSONObject().put("mediaUri", value)
                else -> JSONObject()
            }
            val mediaUri = info.optString("mediaUri", info.optString("uri"))
            val outcome = runCatching { createArtifactUrl(sessionId, mediaUri, photo, info.optInt("timeout", 20_000)) }
            outcome.onSuccess { item -> urls.put(item.getString("fileUrl")); items.put(item) }
                .onFailure { error -> items.put(JSONObject()
                    .put("mediaUri", mediaUri)
                    .put("errMsg", safe(error))
                    .put("retErrCode", if (error is SecurityException) "-103" else if (error is IllegalArgumentException) "-101" else "-102")
                    .put("status", if (error is SecurityException) "access_denied" else "error")
                    .put("error_code", if (error is SharedStorageAccessException) error.code
                        else if (error is SecurityException) "DOCUMENT_READ_GRANT_REQUIRED" else "FILE_READ_FAILED")
                    .put("next_action", if (error is SharedStorageAccessException) safe(error) else if (error is SecurityException)
                        "Use the source App's normal export/share route, or request system.file.pick for the needed document; retry only after Android grants access. Textual consent alone does not create a URI grant."
                        else JSONObject.NULL)) }
        }
        return JSONObject().put(if (photo) "photoUrls" else "fileUrls", urls).put("items", items)
    }

    private fun createArtifactUrl(sessionId: String, rawUri: String, photo: Boolean, timeout: Int): JSONObject {
        require(rawUri.isNotBlank()) { "mediaUri is required" }
        val uri = Uri.parse(rawUri)
        val existing = if (uri.scheme == "osa-artifact") {
            val handle = uri.host ?: uri.schemeSpecificPart.removePrefix("//")
            artifacts.resolve(sessionId, handle)
        } else null
        val record: ArtifactRecord
        val name: String
        if (existing != null) {
            // A session reference is not a permission grant. Check the live source again.
            if (existing.kind == "uri") {
                val source = Uri.parse(existing.locator)
                if (source.scheme == "file") SharedStorageAccess(context).requireFile(source).inputStream().use { }
                else context.contentResolver.openAssetFileDescriptor(source, "r")?.use { }
                    ?: throw java.io.FileNotFoundException("document bytes are unavailable")
            }
            record = existing
            name = existing.handle
        } else {
            require(uri.scheme in setOf("content", "file")) { "use an observed content://, shared file:// or osa-artifact:// reference" }
            val file = if (uri.scheme == "file") SharedStorageAccess(context).requireFile(uri) else null
            val info = if (file != null) {
                file.inputStream().use { }
                file.name to mimeFor(file.name)
            } else {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { }
                    ?: throw java.io.FileNotFoundException("document bytes are unavailable")
                contentInfo(uri)
            }
            if (photo) {
                val mime = info.second.ifBlank { context.contentResolver.getType(uri).orEmpty() }
                require(mime.startsWith("image/")) { "photoInfos must reference an image" }
                (file?.inputStream() ?: context.contentResolver.openInputStream(uri))?.use { stream ->
                    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeStream(stream, null, options)
                    require(options.outWidth > 0 && options.outHeight > 0) { "photo bytes are not a supported raster image" }
                } ?: throw IllegalArgumentException("photo bytes are unavailable")
            }
            name = info.first
            record = artifacts.registerUri(sessionId, uri, info.second.ifBlank { "application/octet-stream" }, if (photo) "OS photo upload" else "OS file upload")
        }
        val artifactUrl = "osa-artifact://${record.handle}"
        return JSONObject()
            .put("mediaUri", rawUri)
            .put("fileName", name)
            .put("fileUrl", artifactUrl)
            .put("url", artifactUrl)
            .put("expiresIn", ((record.expiresAt - System.currentTimeMillis()) / 1_000).coerceAtLeast(0))
            .put("expiresAt", Instant.ofEpochMilli(record.expiresAt).toString())
            .put("timeout", timeout.coerceIn(1_000, 120_000))
            .put("artifactHandle", record.handle)
            .put("scope", "session")
    }

    private fun saveFile(sessionId: String, arguments: JSONObject): JSONObject {
        require(Build.VERSION.SDK_INT >= 29) { "MediaStore Downloads requires Android 10 or newer" }
        val suffix = arguments.getString("suffix").trim().trimStart('.').lowercase()
        require(suffix.matches(Regex("[a-z0-9]{1,12}"))) { "suffix must contain 1..12 letters or digits" }
        var name = safeFileName(arguments.getString("fileName"))
        if (!name.lowercase().endsWith(".$suffix")) name = "$name.$suffix"
        val source = readSource(sessionId, arguments.getString("url"), MAX_FILE_BYTES)
        val mime = source.mime.ifBlank { mimeFor(name) }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/OS")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("MediaStore did not create the file")
        try {
            context.contentResolver.openOutputStream(uri, "w")?.use { it.write(source.bytes) }
                ?: throw IllegalStateException("MediaStore did not open the file destination")
            context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (error: Exception) {
            context.contentResolver.delete(uri, null, null)
            throw error
        }
        val now = System.currentTimeMillis()
        // MediaStore can disambiguate a duplicate display name. Report its
        // actual destination instead of claiming the requested name was used.
        val savedName = contentInfo(uri).first
        return JSONObject().put("message", "SaveFile success").put("item", JSONObject()
            .put("entityName", "DeviceFile")
            .put("entityId", ContentUris.parseId(uri).toString())
            .put("fileName", savedName)
            .put("path", "${Environment.DIRECTORY_DOWNLOADS}/OS/$savedName")
            .put("uri", uri.toString())
            .put("type", "saved")
            .put("suffix", suffix)
            .put("size", source.bytes.size)
            .put("createdAt", now)
            .put("modifiedAt", now)
            .put("summary", "Saved by OS from a verified byte source")
            .put("readable", true))
    }

    private fun searchPhoto(arguments: JSONObject): Any {
        requirePermission(Manifest.permission.READ_MEDIA_IMAGES, "READ_MEDIA_IMAGES_PERMISSION_REQUIRED")
        if (arguments.optString("tag").isNotBlank()) throw OSSystemAccessException(
            "unavailable", "UNSUPPORTED_PHOTO_FILTER", "MediaStore does not support semantic tag search; use supported metadata filters or inspect authorized photos",
        )
        val query = normalized(arguments.optString("query"))
        val album = normalized(arguments.optString("album"))
        val start = arguments.optString("startTime").takeIf(String::isNotBlank)?.let(::parseFlexibleTime)
        val end = arguments.optString("endTime").takeIf(String::isNotBlank)?.let(::parseFlexibleTime)
        val uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.MIME_TYPE,
            MediaStore.Images.Media.SIZE,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_ADDED,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
        )
        val items = JSONArray()
        context.contentResolver.query(uri, projection, null, null, "${MediaStore.Images.Media.DATE_TAKEN} DESC")?.use { cursor ->
            while (cursor.moveToNext() && items.length() < 500) {
                val name = cursor.getString(1).orEmpty()
                val relative = cursor.getString(6).orEmpty()
                val bucket = cursor.getString(7).orEmpty()
                val taken = cursor.getLong(4).takeIf { it > 0 } ?: cursor.getLong(5) * 1_000
                if (query.isNotEmpty() && listOf(name, relative, bucket).none { normalized(it).contains(query) }) continue
                if (album.isNotEmpty() && !normalized(bucket).contains(album)) continue
                if (start != null && taken < start || end != null && taken > end) continue
                val contentUri = ContentUris.withAppendedId(uri, cursor.getLong(0))
                items.put(JSONObject()
                    .put("entityName", "Photo")
                    .put("entityId", cursor.getLong(0).toString())
                    .put("fileName", name)
                    .put("path", relative + name)
                    .put("uri", contentUri.toString())
                    .put("shootTime", taken)
                    .put("location", "")
                    .put("album", bucket)
                    .put("tags", JSONArray())
                    .put("ocrText", "")
                    .put("description", "")
                    .put("metadata", JSONObject().put("mime", cursor.getString(2)).put("size", cursor.getLong(3))))
            }
        }
        return if (items.length() == 0) NO_DATA else JSONObject().put("count", items.length()).put("items", items)
    }

    private fun savePhoto(sessionId: String, arguments: JSONObject): JSONObject {
        require(Build.VERSION.SDK_INT >= 29) { "MediaStore pending writes require Android 10 or newer" }
        val source = readSource(sessionId, arguments.getString("url"), MAX_PHOTO_BYTES)
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(source.bytes, 0, source.bytes.size, options)
        require(options.outWidth > 0 && options.outHeight > 0) { "url did not yield a supported raster image" }
        var name = safeFileName(arguments.getString("fileName"))
        val mime = source.mime.takeIf { it.startsWith("image/") } ?: mimeFor(name).takeIf { it.startsWith("image/") } ?: "image/jpeg"
        if (!name.contains('.')) name += ".${MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "jpg"}"
        val album = safePathSegment(arguments.optString("album", "Camera"))
        val now = System.currentTimeMillis()
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
            put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/$album")
            put(MediaStore.Images.Media.DATE_TAKEN, now)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("MediaStore did not create the gallery item")
        try {
            context.contentResolver.openOutputStream(uri, "w")?.use { it.write(source.bytes) }
                ?: throw IllegalStateException("MediaStore did not open the gallery destination")
            context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (error: Exception) {
            context.contentResolver.delete(uri, null, null)
            throw error
        }
        return JSONObject()
            .put("entityName", "Photo")
            .put("entityId", ContentUris.parseId(uri).toString())
            .put("fileName", name)
            .put("path", "${Environment.DIRECTORY_PICTURES}/$album/$name")
            .put("uri", uri.toString())
            .put("shootTime", now)
            .put("location", arguments.optString("location"))
            .put("album", album)
            .put("tags", jsonArray(arguments.opt("tags")))
            .put("ocrText", arguments.optString("ocrText"))
            .put("description", arguments.optString("description"))
            .put("metadata", JSONObject().put("mime", mime).put("size", source.bytes.size).put("width", options.outWidth).put("height", options.outHeight))
    }

    private data class SourceBytes(val bytes: ByteArray, val mime: String)

    private fun readSource(sessionId: String, rawUrl: String, maxBytes: Int): SourceBytes {
        val uri = Uri.parse(rawUrl)
        return when (uri.scheme?.lowercase()) {
            "osa-artifact" -> {
                val handle = uri.host ?: uri.schemeSpecificPart.removePrefix("//")
                val record = artifacts.resolve(sessionId, handle)
                SourceBytes(artifacts.read(sessionId, handle, maxBytes), record.mime)
            }
            "content" -> {
                val mime = context.contentResolver.getType(uri).orEmpty()
                val bytes = context.contentResolver.openInputStream(uri)?.use { readBounded(it, maxBytes) }
                    ?: throw IllegalArgumentException("content URL is unavailable")
                SourceBytes(bytes, mime)
            }
            "https" -> downloadHttps(rawUrl, maxBytes)
            "http" -> throw IllegalArgumentException("cleartext HTTP is disabled; use HTTPS or an OS artifact URL")
            "file" -> {
                val file = SharedStorageAccess(context).requireFile(uri)
                SourceBytes(file.inputStream().use { readBounded(it, maxBytes) }, mimeFor(file.name))
            }
            else -> throw IllegalArgumentException("url must use https://, content://, authorized shared file://, or osa-artifact://")
        }
    }

    private fun downloadHttps(rawUrl: String, maxBytes: Int): SourceBytes {
        var current = URL(rawUrl)
        repeat(4) {
            require(current.protocol.equals("https", true)) { "redirects must remain HTTPS" }
            require(current.userInfo == null) { "URL user-info is not allowed" }
            val connection = current.openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("User-Agent", "OS-native-Agent/1.0")
            try {
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location") ?: throw IllegalArgumentException("HTTPS redirect has no Location")
                    current = URL(current, location)
                    return@repeat
                }
                require(code in 200..299) { "HTTPS download failed with status $code" }
                val length = connection.contentLengthLong
                require(length < 0 || length <= maxBytes) { "download exceeds the OS byte limit" }
                val bytes = connection.inputStream.use { readBounded(it, maxBytes) }
                return SourceBytes(bytes, connection.contentType?.substringBefore(';').orEmpty())
            } finally {
                connection.disconnect()
            }
        }
        throw IllegalArgumentException("too many HTTPS redirects")
    }

    private fun readBounded(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val output = ByteArrayOutputStream(minOf(maxBytes, 64 * 1024))
        val buffer = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            total += read
            require(total <= maxBytes) { "source exceeds the OS byte limit" }
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun contentInfo(uri: Uri): Pair<String, String> {
        var name = uri.lastPathSegment ?: "artifact"
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst() && !cursor.isNull(0)) name = cursor.getString(0)
        }
        // This is observed provider metadata, not a requested destination name.
        return name to context.contentResolver.getType(uri).orEmpty()
    }

    private fun requirePermission(permission: String, code: String) {
        if (context.checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) {
            throw OSSystemAccessException("user_action_required", code, "Grant $permission in Android and retry")
        }
    }

    private fun parseTime(value: String, formatter: DateTimeFormatter): Long = runCatching {
        LocalDateTime.parse(value, formatter).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }.getOrElse { throw IllegalArgumentException("invalid time '$value'") }

    private fun parseFlexibleTime(value: String): Long {
        value.toLongOrNull()?.let { return it }
        return runCatching { parseTime(value, COMPACT_TIME) }
            .recoverCatching { parseTime(value, HYPHEN_TIME) }
            .getOrElse { throw IllegalArgumentException("invalid time '$value'") }
    }

    private fun jsonArray(value: Any?): JSONArray = when (value) {
        null, JSONObject.NULL -> JSONArray()
        is JSONArray -> JSONArray(value.toString())
        is String -> runCatching { JSONArray(value) }.getOrNull() ?: JSONArray().put(value)
        is Collection<*> -> JSONArray(value)
        else -> JSONArray().put(value)
    }

    private fun normalized(value: String): String = Normalizer.normalize(value, Normalizer.Form.NFKC)
        .lowercase()
        .replace(Regex("[\\s()（）【】\\[\\]_-]+"), "")

    private fun normalizePhone(value: String): String {
        val compact = value.trim().replace(Regex("[\\s()-]"), "")
        return if (!compact.startsWith("+") && compact.matches(Regex("1\\d{10}"))) "+86$compact" else compact
    }

    private fun safeFileName(value: String): String {
        val name = value.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._()\\-\\u4e00-\\u9fff]"), "_")
            .trim('.', ' ')
            .take(180)
        require(name.isNotBlank() && name !in setOf(".", "..")) { "fileName is invalid" }
        return name
    }

    private fun safePathSegment(value: String): String = safeFileName(value).replace('.', '_').ifBlank { "Camera" }.take(80)

    private fun mimeFor(name: String): String = MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"

    private fun validate(schema: JSONObject, arguments: JSONObject): List<String> {
        val violations = mutableListOf<String>()
        val properties = schema.optJSONObject("properties") ?: JSONObject()
        val required = schema.optJSONArray("required") ?: JSONArray()
        repeat(required.length()) { index ->
            val key = required.getString(index)
            if (!arguments.has(key)) violations += "arguments.$key is required"
        }
        if (!schema.optBoolean("additionalProperties", true)) {
            arguments.keys().forEach { key -> if (!properties.has(key)) violations += "arguments.$key is not allowed" }
        }
        arguments.keys().forEach { key ->
            val rule = properties.optJSONObject(key) ?: return@forEach
            val value = arguments.opt(key)
            when (rule.optString("type")) {
                "object" -> if (value !is JSONObject) violations += "arguments.$key must be an object"
                "array" -> if (value !is JSONArray) violations += "arguments.$key must be an array"
                "string" -> if (value !is String) violations += "arguments.$key must be a string"
                "number" -> if (value !is Number) violations += "arguments.$key must be a number"
                "integer" -> if (value !is Number || value.toDouble() % 1.0 != 0.0) violations += "arguments.$key must be an integer"
                "boolean" -> if (value !is Boolean) violations += "arguments.$key must be a boolean"
            }
            val allowed = rule.optJSONArray("enum")
            if (allowed != null && (0 until allowed.length()).none { sameJsonScalar(allowed.opt(it), value) }) {
                violations += "arguments.$key is not in enum"
            }
        }
        return violations
    }

    private fun sameJsonScalar(left: Any?, right: Any?): Boolean = when {
        left is Number && right is Number -> left.toDouble() == right.toDouble()
        else -> left == right
    }

    private fun compatibilityEnvelope(details: Any): JSONObject {
        val text = when (details) {
            is JSONObject, is JSONArray -> details.toString()
            else -> requireNotNull(JSONObject.wrap(details)).toString()
        }
        return JSONObject()
            .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", text)))
            .put("details", details)
    }

    private fun noDataDetails(): JSONObject = JSONObject().put("errMsg", "no data").put("retErrCode", "-101")

    private fun backendFor(tool: String): Backend = when (tool) {
        "call_phone" -> Backend.OS_NATIVE_INTENT
        else -> Backend.OS_NATIVE_SYSTEM_API
    }

    private fun safe(error: Throwable): String = (error.message ?: error::class.java.simpleName)
        .replace(Regex("(?i)(token|signature|authorization|cookie)=?[^\\s&]*"), "$1=<redacted>")
        .take(512)

    companion object {
        private val NO_DATA = Any()
        private val COMPACT_TIME = DateTimeFormatter.ofPattern("uuuuMMdd HHmmss").withResolverStyle(ResolverStyle.STRICT)
        private val HYPHEN_TIME = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss").withResolverStyle(ResolverStyle.STRICT)
        private const val MAX_FILE_BYTES = 20 * 1024 * 1024
        private const val MAX_PHOTO_BYTES = 12 * 1024 * 1024
    }
}
