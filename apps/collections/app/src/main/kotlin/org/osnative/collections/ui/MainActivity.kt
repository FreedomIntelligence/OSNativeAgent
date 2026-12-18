package org.osnative.collections.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.ActivityNotFoundException
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import org.osnative.collections.CollectionContract
import org.osnative.collections.R
import org.osnative.collections.data.CollectionRecord
import org.osnative.collections.domain.CollectionDomainService
import org.osnative.collections.domain.CollectionLinkPolicy
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MainActivity : Activity() {
    private val domain by lazy { CollectionDomainService(applicationContext) }
    private lateinit var searchInput: EditText
    private lateinit var statusText: TextView
    private lateinit var filterContainer: LinearLayout
    private lateinit var listContainer: LinearLayout
    private var selectedType: String? = null
    private var editor: CollectionEditor? = null
    private var pendingPickerType: String? = null
    private val draftUriGrants = mutableSetOf<String>()
    private val documentNames = mutableMapOf<String, String>()
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = SURFACE
        window.navigationBarColor = SURFACE
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        buildScreen()
        pendingPickerType = savedInstanceState?.getString("picker_type")
        savedInstanceState?.getStringArrayList("draft_uri_grants")?.let(draftUriGrants::addAll)
        savedInstanceState?.getBundle("editor")?.let { draft ->
            val itemId = draft.getString("item_id")
            val existing = itemId?.let(domain::get)
            if (itemId == null || existing != null) showEditor(existing, draft)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        editor?.let { outState.putBundle("editor", it.draft()) }
        outState.putString("picker_type", pendingPickerType)
        outState.putStringArrayList("draft_uri_grants", ArrayList(draftUriGrants))
        super.onSaveInstanceState(outState)
    }

    private data class CollectionEditor(
        val existing: CollectionRecord?, val type: Spinner, val title: EditText, val payload: EditText,
        val fileName: TextView, val error: TextView, val dialog: AlertDialog,
        var selectedUri: String, var documentName: String, var operationId: String, var request: String,
        val expectedVersion: Int,
    ) {
        fun draft() = Bundle().apply {
            putString("item_id", existing?.itemId); putInt("type", type.selectedItemPosition)
            putString("title", title.text.toString()); putString("payload", payload.text.toString())
            putString("selected_uri", selectedUri); putString("document_name", documentName)
            putString("operation_id", operationId); putString("request", request)
            putInt("expected_version", expectedVersion)
        }
    }

    override fun onStart() {
        super.onStart()
        contentResolver.registerContentObserver(CollectionContract.STATE_URI, true, observer)
        refresh()
    }

    override fun onStop() {
        contentResolver.unregisterContentObserver(observer)
        super.onStop()
    }

    private fun buildScreen() {
        val frame = FrameLayout(this).apply { setBackgroundColor(SURFACE) }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            clipToPadding = false
            setPadding(0, 0, 0, dp(112))
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(20), dp(24), dp(32))
        }
        page.addView(TextView(this).apply {
            text = "Collections"
            textSize = 34f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(INK)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }, matchWrap())
        statusText = TextView(this).apply {
            id = R.id.collections_status
            textSize = 15f
            setTextColor(MUTED)
            setPadding(0, dp(4), 0, dp(16))
        }
        page.addView(statusText, matchWrap())

        searchInput = EditText(this).apply {
            id = R.id.collections_search
            hint = "Search saved items"
            contentDescription = "Search collections"
            isSingleLine = true
            textSize = 16f
            setPadding(dp(18), 0, dp(18), 0)
            background = rounded(Color.WHITE, 18f, BORDER)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = refresh()
                override fun afterTextChanged(s: Editable?) = Unit
            })
        }
        page.addView(searchInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(56)).apply {
            bottomMargin = dp(12)
        })

        filterContainer = LinearLayout(this).apply {
            id = R.id.collections_filters
            orientation = LinearLayout.HORIZONTAL
            contentDescription = "Collection type filters"
            setPadding(0, 0, dp(4), 0)
        }
        page.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(filterContainer)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(52)).apply {
            bottomMargin = dp(14)
        })

        listContainer = LinearLayout(this).apply {
            id = R.id.collections_list
            orientation = LinearLayout.VERTICAL
            contentDescription = "Collections list"
        }
        page.addView(listContainer, matchWrap())
        scroll.addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        frame.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        frame.addView(Button(this).apply {
            id = R.id.collections_add
            text = "+"
            textSize = 30f
            setTextColor(Color.WHITE)
            contentDescription = "Add collection item"
            background = rounded(PRIMARY, 28f)
            elevation = dp(8).toFloat()
            setOnClickListener { showEditor(null) }
        }, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.END or Gravity.BOTTOM).apply {
            setMargins(dp(24), dp(24), dp(24), dp(28))
        })
        setContentView(frame)
        renderFilters()
    }

    private fun renderFilters() {
        filterContainer.removeAllViews()
        FILTERS.forEach { filter ->
            val selected = selectedType == filter.second
            filterContainer.addView(TextView(this).apply {
                text = filter.first
                textSize = 14f
                setTypeface(typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (selected) Color.WHITE else PRIMARY)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                contentDescription = "Show " + filter.first.lowercase() + " collections"
                background = rounded(if (selected) PRIMARY else PRIMARY_FAINT, 18f)
                setPadding(dp(16), dp(8), dp(16), dp(8))
                setOnClickListener {
                    selectedType = filter.second
                    renderFilters()
                    refresh()
                }
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(40)).apply {
                rightMargin = dp(8)
            })
        }
    }

    private fun refresh() {
        if (!::listContainer.isInitialized) return
        val query = if (::searchInput.isInitialized) searchInput.text.toString() else ""
        val all = domain.list()
        val items = domain.list(query, selectedType)
        statusText.text = when {
            query.isNotBlank() || selectedType != null -> items.size.toString() + " matching item" + if (items.size == 1) "" else "s"
            all.isEmpty() -> "Keep links, text, photos, and files together"
            all.size == 1 -> "1 saved item"
            else -> all.size.toString() + " saved items"
        }
        listContainer.removeAllViews()
        if (items.isEmpty()) {
            listContainer.addView(emptyState(query, selectedType), matchHeight(300))
        } else {
            items.forEach { item ->
                listContainer.addView(collectionCard(item), matchWrap().apply { bottomMargin = dp(14) })
            }
        }
    }

    private fun collectionCard(item: CollectionRecord): View {
        val card = LinearLayout(this).apply {
            id = R.id.collection_card
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(14), dp(12))
            background = rounded(Color.WHITE, 20f, BORDER)
            elevation = dp(1).toFloat()
            contentDescription = typeLabel(item.dataType) + " collection, " + displayTitle(item) + ", " + displayBody(item).take(120)
        }
        val heading = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        heading.addView(TextView(this).apply {
            text = typeLabel(item.dataType).uppercase()
            textSize = 11f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(typeColor(item.dataType))
            gravity = Gravity.CENTER
            background = rounded(typeColorFaint(item.dataType), 12f)
            setPadding(dp(10), dp(5), dp(10), dp(5))
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        heading.addView(TextView(this).apply {
            id = R.id.collection_title
            text = displayTitle(item)
            textSize = 19f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(INK)
            maxLines = 2
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            leftMargin = dp(12)
        })
        card.addView(heading, matchWrap())
        card.addView(TextView(this).apply {
            id = R.id.collection_body
            text = displayBody(item)
            textSize = 15f
            setTextColor(BODY)
            maxLines = 4
            setPadding(0, dp(11), 0, 0)
        }, matchWrap())
        card.addView(TextView(this).apply {
            text = "From " + sourceLabel(item.sourceAppBundleName) + " · " +
                TIME.format(Instant.ofEpochMilli(item.updatedAt).atZone(ZoneId.systemDefault()))
            textSize = 12f
            setTextColor(MUTED)
            maxLines = 2
            setPadding(0, dp(10), 0, 0)
        }, matchWrap())

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(8), 0, 0)
        }
        openTarget(item)?.let {
            actions.addView(actionButton("Open", R.id.collection_open) { openItem(item) }, LinearLayout.LayoutParams(dp(92), dp(46)))
        }
        actions.addView(actionButton("Edit", R.id.collection_edit) { showEditor(item) }, LinearLayout.LayoutParams(dp(92), dp(46)))
        actions.addView(actionButton("Delete", R.id.collection_delete, DANGER) { confirmDelete(item) }, LinearLayout.LayoutParams(dp(104), dp(46)))
        card.addView(actions, matchWrap())
        return card
    }

    private fun actionButton(text: String, id: Int, color: Int = PRIMARY, action: () -> Unit): Button = Button(this).apply {
        this.id = id
        this.text = text
        textSize = 13f
        setTextColor(color)
        contentDescription = text + " collection item"
        setOnClickListener { action() }
    }

    private fun emptyState(query: String, type: String?): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        addView(TextView(this@MainActivity).apply {
            text = if (query.isBlank() && type == null) "◇" else "⌕"
            textSize = 58f
            gravity = Gravity.CENTER
            setTextColor(PRIMARY)
        }, matchWrap())
        addView(TextView(this@MainActivity).apply {
            text = if (query.isBlank() && type == null) "Nothing saved yet" else "No matching items"
            textSize = 21f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(INK)
        }, matchWrap())
        addView(TextView(this@MainActivity).apply {
            text = if (query.isBlank() && type == null) "Tap + to add text, a link, photo, or file" else "Change the filter or clear search"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(MUTED)
        }, matchWrap())
    }

    private fun showEditor(existing: CollectionRecord?, draft: Bundle? = null) {
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(2), dp(20), dp(8))
        }
        val types = listOf("Text", "Link", "Image", "File")
        val typeCodes = listOf("TEXT", "HYPER_LINK", "IMAGE", "FILE")
        val type = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, types)
            setSelection(draft?.getInt("type") ?: typeCodes.indexOf(existing?.dataType).takeIf { it >= 0 } ?: 0)
            contentDescription = "Collection type"
        }
        val title = EditText(this).apply {
            hint = "Optional title"
            contentDescription = "Collection title"
            isSingleLine = true
            setText(draft?.getString("title") ?: existing?.title.orEmpty())
        }
        val payloadLabel = label("Text")
        val payload = EditText(this).apply {
            contentDescription = "Collection content"
            gravity = Gravity.TOP or Gravity.START
            minLines = 3
            maxLines = 8
            setText(draft?.getString("payload") ?: existing?.let { if (it.dataType in setOf("TEXT", "HYPER_LINK")) it.content else "" }.orEmpty())
        }
        val fileName = TextView(this).apply {
            contentDescription = "Selected file"
            setTextColor(BODY)
            setPadding(0, dp(8), 0, dp(8))
        }
        val chooseFile = Button(this).apply {
            id = R.id.collection_choose_file
            setOnClickListener {
                val code = typeCodes[type.selectedItemPosition]
                pendingPickerType = code
                val picker = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    this.type = if (code == "IMAGE") "image/*" else "*/*"
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                }
                runCatching { startActivityForResult(picker, PICK_DOCUMENT) }.onFailure {
                    pendingPickerType = null
                    editor?.error?.text = "The Android file picker could not be opened. Try again."
                }
            }
        }
        val editorError = TextView(this).apply {
            id = R.id.collection_editor_error
            setTextColor(DANGER)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        fun updatePayloadHint(position: Int) {
            val code = typeCodes[position]
            val resource = code in setOf("IMAGE", "FILE")
            payloadLabel.text = if (code == "TEXT") "Text" else if (code == "HYPER_LINK") "Web link" else if (code == "IMAGE") "Photo" else "File"
            payload.visibility = if (resource) View.GONE else View.VISIBLE
            fileName.visibility = if (resource) View.VISIBLE else View.GONE
            chooseFile.visibility = if (resource) View.VISIBLE else View.GONE
            payload.hint = if (code == "TEXT") "Saved text" else "https://example.com"
            payload.contentDescription = payloadLabel.text.toString()
            chooseFile.text = if (code == "IMAGE") "Choose photo" else "Choose file"
            chooseFile.contentDescription = chooseFile.text
            fileName.text = editor?.documentName?.ifBlank { "No file selected" }
                ?: draft?.getString("document_name") ?: existing?.takeIf { it.uri.isNotBlank() }?.let { documentName(Uri.parse(it.uri)) }
                ?: "No file selected"
        }
        type.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) = updatePayloadHint(position)
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        updatePayloadHint(type.selectedItemPosition)
        form.addView(label("Type"), matchWrap())
        form.addView(type, matchWrap())
        form.addView(label("Title"), matchWrap().apply { topMargin = dp(12) })
        form.addView(title, matchWrap())
        form.addView(payloadLabel, matchWrap().apply { topMargin = dp(12) })
        form.addView(payload, matchWrap())
        form.addView(fileName, matchWrap())
        form.addView(chooseFile, matchWrap())
        form.addView(editorError, matchWrap().apply { topMargin = dp(8) })

        val scroll = ScrollView(this).apply { addView(form) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "Save to Collections" else "Edit saved item")
            .setView(scroll)
            .setNegativeButton("Cancel") { _, _ -> releaseUnusedDraftGrants() }
            .setPositiveButton("Save", null)
            .create()
        val state = CollectionEditor(existing, type, title, payload, fileName, editorError, dialog,
            draft?.getString("selected_uri") ?: existing?.uri.orEmpty(),
            draft?.getString("document_name") ?: existing?.takeIf { it.uri.isNotBlank() }?.let { documentName(Uri.parse(it.uri)) }.orEmpty(),
            draft?.getString("operation_id").orEmpty(), draft?.getString("request").orEmpty(),
            draft?.takeIf { it.containsKey("expected_version") }?.getInt("expected_version")
                ?: existing?.resourceVersion ?: 0)
        editor = state
        dialog.setOnDismissListener { if (editor === state) editor = null }
        dialog.setOnCancelListener { releaseUnusedDraftGrants() }
        dialog.setOnShowListener {
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val code = typeCodes[type.selectedItemPosition]
                val value = payload.text.toString().trim()
                val cleanSource = existing?.sourceAppBundleName ?: packageName
                val resource = code in setOf("IMAGE", "FILE")
                val cleanTitle = title.text.toString().trim().take(500).ifBlank {
                    if (resource) state.documentName else ""
                }
                if (!resource && value.isBlank()) {
                    editorError.text = "Enter " + payloadLabel.text.toString().lowercase()
                    return@setOnClickListener
                }
                if (code == "HYPER_LINK" && !CollectionLinkPolicy.isWebLink(value)) {
                    editorError.text = "Enter a valid web link beginning with http:// or https://"
                    return@setOnClickListener
                }
                if (resource && state.selectedUri.isBlank()) {
                    editorError.text = if (code == "IMAGE") "Choose a photo before saving" else "Choose a file before saving"
                    return@setOnClickListener
                }
                val content = if (code in setOf("TEXT", "HYPER_LINK")) value else ""
                val uri = if (resource) state.selectedUri else ""
                val request = JSONObject().put("dataType", code).put("title", cleanTitle).put("content", content)
                    .put("uri", uri).put("sourceAppBundleName", cleanSource).toString()
                if (request != state.request || state.operationId.isBlank()) {
                    state.request = request
                    state.operationId = domain.newUiOperationId(if (existing == null) "add" else "edit")
                }
                editorError.text = ""
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
                listOf(type, title, payload, chooseFile).forEach { it.isEnabled = false }
                dialog.setCancelable(false)
                runMutation(onSuccess = {
                    releaseUnusedDraftGrants()
                    existing?.uri?.let(::releaseUnusedFileAccess)
                    dialog.dismiss()
                }, onFailure = { failure ->
                    android.util.Log.w("Collections", "Collection save failed", failure)
                    editorError.text = when (failure) {
                        is SecurityException, is java.io.IOException ->
                            "This file is no longer accessible. Choose it again before saving."
                        is IllegalArgumentException -> failure.message ?: "Check the item and try saving again."
                        else -> "The item could not be saved. Your changes are still here; try again."
                    }
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
                    listOf(type, title, payload, chooseFile).forEach { it.isEnabled = true }
                    dialog.setCancelable(true)
                }) {
                    if (resource && uri.startsWith("content://")) {
                        contentResolver.openFileDescriptor(Uri.parse(uri), "r")?.use { }
                            ?: error("The selected file is no longer accessible. Choose it again.")
                        if (code == "IMAGE") require(contentResolver.getType(Uri.parse(uri))?.startsWith("image/") == true) {
                            "Choose an image for a photo collection"
                        }
                    }
                    if (existing == null) {
                        domain.add(
                            JSONObject()
                                .put("dataType", code)
                                .put("title", cleanTitle)
                                .put("content", content)
                                .put("uri", uri)
                                .put("sourceAppBundleName", cleanSource),
                            state.operationId,
                            "ui",
                        )
                    } else {
                        domain.updateFromUi(
                            existing.itemId, code, cleanTitle, content, uri, cleanSource,
                            state.operationId, state.expectedVersion,
                        ) ?: error("collection not found")
                    }
                }
            }
        }
        dialog.show()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != PICK_DOCUMENT) return
        val kind = pendingPickerType
        pendingPickerType = null
        if (resultCode != RESULT_OK) return
        val state = editor ?: return
        val uri = data?.data ?: run {
            state.error.text = "Android did not return a file. Choose it again."
            return
        }
        runCatching {
            require(uri.scheme == "content") { "Choose a file from Android's document picker" }
            require(data.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0) { "Read access was not granted. Choose the file again." }
            val hadAccess = contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (!hadAccess) draftUriGrants += uri.toString()
            if (kind == "IMAGE") require(contentResolver.getType(uri)?.startsWith("image/") == true) { "Choose an image" }
            contentResolver.openFileDescriptor(uri, "r")?.use { } ?: error("The selected file could not be read")
            state.selectedUri = uri.toString()
            state.documentName = documentName(uri)
            state.fileName.text = state.documentName
            state.error.text = ""
        }.onFailure {
            if (uri.toString() in draftUriGrants && runCatching { domain.list().none { item -> item.uri == uri.toString() } }.getOrDefault(false)) {
                runCatching { contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                draftUriGrants -= uri.toString()
            }
            android.util.Log.w("Collections", "Document access could not be retained", it)
            state.error.text = "File access could not be kept. Choose the file again."
        }
    }

    private fun releaseUnusedDraftGrants() {
        val used = runCatching { domain.list().map { it.uri }.toSet() }.getOrElse { return }
        draftUriGrants.toList().forEach { raw ->
            if (raw !in used) runCatching {
                contentResolver.releasePersistableUriPermission(Uri.parse(raw), Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            draftUriGrants -= raw
        }
    }

    private fun releaseUnusedFileAccess(raw: String) {
        if (!raw.startsWith("content://")) return
        if (runCatching { domain.list().any { it.uri == raw } }.getOrDefault(true)) return
        runCatching { contentResolver.releasePersistableUriPermission(Uri.parse(raw), Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    private fun documentName(uri: Uri): String = documentNames.getOrPut(uri.toString()) {
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()?.takeIf(String::isNotBlank) ?: "Selected file"
    }

    private fun sourceLabel(source: String): String = when (source) {
        "", "OS" -> "Device"
        packageName -> "Collections"
        else -> runCatching {
            packageManager.getApplicationLabel(packageManager.getApplicationInfo(source, 0)).toString()
        }.getOrDefault("Shared item")
    }

    private fun confirmDelete(item: CollectionRecord) {
        AlertDialog.Builder(this)
            .setTitle("Remove saved item?")
            .setMessage(displayTitle(item))
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Remove") { _, _ ->
                runMutation(onSuccess = { releaseUnusedFileAccess(item.uri) }) {
                    check(domain.deleteFromUi(item.itemId, domain.newUiOperationId("delete"))) { "collection not found" }
                }
            }
            .show()
    }

    private fun openItem(item: CollectionRecord) {
        val raw = openTarget(item) ?: return
        runCatching {
            val uri = Uri.parse(raw).normalizeScheme()
            val intent = Intent(Intent.ACTION_VIEW, uri).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (uri.scheme == "content") {
                    contentResolver.openFileDescriptor(uri, "r")?.use { }
                        ?: error("The saved file is no longer accessible")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    contentResolver.getType(uri)?.let { setDataAndType(uri, it) }
                }
            }
            startActivity(intent)
        }.onFailure {
            val message = if (it is ActivityNotFoundException) "No app can open this item"
                else "This file is no longer accessible. Choose it again from Edit."
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    private fun openTarget(item: CollectionRecord): String? = when {
        item.dataType == "HYPER_LINK" && CollectionLinkPolicy.isWebLink(item.content) -> item.content
        item.uri.startsWith("content://") -> item.uri
        item.uri.startsWith("https://") -> item.uri
        else -> null
    }

    private fun displayTitle(item: CollectionRecord): String = item.title.ifBlank {
        when (item.dataType) {
            "TEXT" -> item.content.lineSequence().firstOrNull().orEmpty().take(60).ifBlank { "Saved text" }
            "HYPER_LINK" -> Uri.parse(item.content).host ?: "Saved link"
            "IMAGE", "FILE" -> documentName(Uri.parse(item.uri))
            else -> "Saved item"
        }
    }

    private fun displayBody(item: CollectionRecord): String = when (item.dataType) {
        "TEXT", "HYPER_LINK" -> item.content
        "IMAGE" -> "Use Open to view this photo"
        "FILE" -> "Use Open to view this file"
        else -> "No preview available"
    }.ifBlank { "No preview available" }

    private fun typeLabel(type: String): String = when (type) {
        "HYPER_LINK" -> "Link"
        "IMAGE" -> "Image"
        "FILE" -> "File"
        "TEXT" -> "Text"
        else -> type.lowercase().replaceFirstChar(Char::uppercase)
    }

    private fun typeColor(type: String): Int = when (type) {
        "HYPER_LINK" -> Color.rgb(42, 94, 159)
        "IMAGE" -> Color.rgb(164, 78, 105)
        "FILE" -> Color.rgb(165, 102, 35)
        else -> PRIMARY
    }

    private fun typeColorFaint(type: String): Int = when (type) {
        "HYPER_LINK" -> Color.rgb(228, 238, 250)
        "IMAGE" -> Color.rgb(248, 230, 236)
        "FILE" -> Color.rgb(249, 237, 220)
        else -> PRIMARY_FAINT
    }

    private fun runMutation(
        onSuccess: () -> Unit = {}, onFailure: ((Throwable) -> Unit)? = null, block: () -> Any?,
    ) {
        Thread {
            runCatching(block).onSuccess {
                runOnUiThread { refresh(); onSuccess() }
            }.onFailure { error ->
                runOnUiThread {
                    if (onFailure != null) onFailure(error)
                    else Toast.makeText(this, error.message ?: error.javaClass.simpleName, Toast.LENGTH_LONG).show()
                    refresh()
                }
            }
        }.start()
    }

    private fun label(value: String): TextView = TextView(this).apply {
        text = value
        textSize = 13f
        setTypeface(typeface, Typeface.BOLD)
        setTextColor(MUTED)
    }

    private fun rounded(color: Int, radiusDp: Float, stroke: Int? = null): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
        stroke?.let { setStroke(dp(1), it) }
    }

    private fun matchWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    private fun matchHeight(value: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(value))
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val PICK_DOCUMENT = 710
        private val FILTERS = listOf(
            "All" to null,
            "Text" to "TEXT",
            "Links" to "HYPER_LINK",
            "Images" to "IMAGE",
            "Files" to "FILE",
        )
        private val TIME = DateTimeFormatter.ofPattern("MMM d, HH:mm")
        private val SURFACE = Color.rgb(247, 245, 250)
        private val INK = Color.rgb(41, 35, 49)
        private val BODY = Color.rgb(68, 61, 78)
        private val MUTED = Color.rgb(108, 100, 117)
        private val PRIMARY = Color.rgb(115, 90, 156)
        private val PRIMARY_FAINT = Color.rgb(237, 231, 246)
        private val BORDER = Color.rgb(225, 220, 231)
        private val DANGER = Color.rgb(178, 55, 62)
    }
}
