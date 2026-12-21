package org.osnative.notes.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.notes.NoteContract
import org.osnative.notes.R
import org.osnative.notes.data.NoteRecord
import org.osnative.notes.domain.NoteDomainService
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

class MainActivity : Activity() {
    private val domain by lazy { NoteDomainService(applicationContext) }
    private lateinit var searchInput: EditText
    private lateinit var statusText: TextView
    private lateinit var listContainer: LinearLayout
    private var handledCreateIntent = false
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = SURFACE
        window.navigationBarColor = SURFACE
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        buildScreen()
    }

    override fun onStart() {
        super.onStart()
        contentResolver.registerContentObserver(NoteContract.STATE_URI, true, observer)
        refresh()
        handleCreateIntent(intent)
    }

    override fun onStop() {
        contentResolver.unregisterContentObserver(observer)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handledCreateIntent = false
        handleCreateIntent(intent)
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
            text = "Notes"
            textSize = 34f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(INK)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }, matchWrap())
        statusText = TextView(this).apply {
            id = R.id.notes_status
            textSize = 15f
            setTextColor(MUTED)
            setPadding(0, dp(4), 0, dp(16))
        }
        page.addView(statusText, matchWrap())

        searchInput = EditText(this).apply {
            id = R.id.notes_search
            hint = "Search title, text, or tags"
            contentDescription = "Search notes"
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
            bottomMargin = dp(18)
        })

        listContainer = LinearLayout(this).apply {
            id = R.id.notes_list
            orientation = LinearLayout.VERTICAL
            contentDescription = "Notes list"
        }
        page.addView(listContainer, matchWrap())
        scroll.addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        frame.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        frame.addView(Button(this).apply {
            id = R.id.notes_add
            text = "+"
            textSize = 30f
            setTextColor(Color.WHITE)
            contentDescription = "Create note"
            background = rounded(PRIMARY, 28f)
            elevation = dp(8).toFloat()
            setOnClickListener { showEditor(null) }
        }, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.END or Gravity.BOTTOM).apply {
            setMargins(dp(24), dp(24), dp(24), dp(28))
        })
        setContentView(frame)
    }

    private fun refresh() {
        if (!::listContainer.isInitialized) return
        val query = if (::searchInput.isInitialized) searchInput.text.toString() else ""
        val all = domain.list()
        val notes = domain.list(query)
        val pinned = all.count(NoteRecord::pinned)
        statusText.text = when {
            query.isNotBlank() -> notes.size.toString() + " result" + if (notes.size == 1) "" else "s"
            all.isEmpty() -> "Capture ideas, lists, and reminders"
            else -> all.size.toString() + if (all.size == 1) {
                " note · " + pinned + " pinned"
            } else {
                " notes · " + pinned + " pinned"
            }
        }
        listContainer.removeAllViews()
        if (notes.isEmpty()) {
            listContainer.addView(emptyState(query), matchHeight(300))
        } else {
            notes.forEach { note ->
                listContainer.addView(noteCard(note), matchWrap().apply { bottomMargin = dp(14) })
            }
        }
    }

    private fun noteCard(note: NoteRecord): View {
        val card = LinearLayout(this).apply {
            id = R.id.note_card
            orientation = LinearLayout.VERTICAL
            setPadding(dp(19), dp(17), dp(15), dp(13))
            background = rounded(Color.WHITE, 20f, BORDER)
            elevation = dp(1).toFloat()
            isClickable = true
            isFocusable = true
            contentDescription = (if (note.pinned) "Pinned note, " else "Note, ") +
                note.title.ifBlank { "Untitled" } + ", " + note.content.take(120)
            setOnClickListener { showEditor(note) }
        }
        val heading = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            id = R.id.note_title
            text = note.title.ifBlank { "Untitled" }
            textSize = 20f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(INK)
            maxLines = 2
        }
        heading.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        if (note.pinned) {
            heading.addView(TextView(this).apply {
                text = "PINNED"
                textSize = 11f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(PRIMARY)
                gravity = Gravity.CENTER
                background = rounded(PRIMARY_FAINT, 12f)
                setPadding(dp(10), dp(5), dp(10), dp(5))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(10)
            })
        }
        card.addView(heading, matchWrap())
        card.addView(TextView(this).apply {
            id = R.id.note_content
            text = note.content.ifBlank { "No additional text" }
            textSize = 15f
            setTextColor(if (note.content.isBlank()) MUTED else BODY)
            maxLines = 4
            setPadding(0, dp(9), 0, 0)
        }, matchWrap())
        if (note.tags.isNotEmpty()) {
            card.addView(TextView(this).apply {
                text = note.tags.joinToString("  ") { "#$it" }
                textSize = 13f
                setTextColor(PRIMARY)
                maxLines = 2
                setPadding(0, dp(10), 0, 0)
            }, matchWrap())
        }
        card.addView(TextView(this).apply {
            text = "Edited " + TIME.format(Instant.ofEpochMilli(note.modifiedDate).atZone(ZoneId.systemDefault()))
            textSize = 12f
            setTextColor(MUTED)
            setPadding(0, dp(10), 0, 0)
        }, matchWrap())

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(8), 0, 0)
        }
        actions.addView(actionButton(if (note.pinned) "Unpin" else "Pin", R.id.note_pin) {
            runMutation {
                domain.setPinned(note.entityId, !note.pinned, domain.newUiOperationId("pin"))
                    ?: error("note not found")
            }
        }, LinearLayout.LayoutParams(dp(88), dp(46)))
        actions.addView(actionButton("Edit", R.id.note_edit) { showEditor(note) }, LinearLayout.LayoutParams(dp(88), dp(46)))
        actions.addView(actionButton("Delete", R.id.note_delete, DANGER) { confirmDelete(note) }, LinearLayout.LayoutParams(dp(100), dp(46)))
        card.addView(actions, matchWrap())
        return card
    }

    private fun actionButton(text: String, id: Int, color: Int = PRIMARY, action: () -> Unit): Button = Button(this).apply {
        this.id = id
        this.text = text
        textSize = 13f
        setTextColor(color)
        contentDescription = text + " note"
        setOnClickListener { action() }
    }

    private fun emptyState(query: String): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        addView(TextView(this@MainActivity).apply {
            text = if (query.isBlank()) "✎" else "⌕"
            textSize = 54f
            gravity = Gravity.CENTER
            setTextColor(PRIMARY)
        }, matchWrap())
        addView(TextView(this@MainActivity).apply {
            text = if (query.isBlank()) "No notes yet" else "No matching notes"
            textSize = 21f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(INK)
        }, matchWrap())
        addView(TextView(this@MainActivity).apply {
            text = if (query.isBlank()) "Tap + to write your first note" else "Try another word or clear search"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(MUTED)
        }, matchWrap())
    }

    private fun showEditor(existing: NoteRecord?, initialTitle: String = "", initialContent: String = "") {
        val form = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(2), dp(20), dp(8))
        }
        val title = EditText(this).apply {
            hint = "Title"
            contentDescription = "Note title"
            isSingleLine = true
            setText(existing?.title ?: initialTitle)
        }
        val content = EditText(this).apply {
            hint = "Write a note…"
            contentDescription = "Note content"
            gravity = Gravity.TOP or Gravity.START
            minLines = 7
            maxLines = 14
            setText(existing?.content ?: initialContent)
        }
        val tags = EditText(this).apply {
            hint = "work, travel, ideas"
            contentDescription = "Note tags separated by commas"
            isSingleLine = true
            setText(existing?.tags?.joinToString(", ").orEmpty())
        }
        val pinned = CheckBox(this).apply {
            text = "Keep at top"
            contentDescription = "Pin note"
            isChecked = existing?.pinned ?: false
        }
        form.addView(label("Title"), matchWrap())
        form.addView(title, matchWrap())
        form.addView(label("Note"), matchWrap().apply { topMargin = dp(12) })
        form.addView(content, matchWrap())
        form.addView(label("Tags"), matchWrap().apply { topMargin = dp(12) })
        form.addView(tags, matchWrap())
        form.addView(pinned, matchWrap().apply { topMargin = dp(8) })
        val editorError = TextView(this).apply {
            setTextColor(DANGER)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        form.addView(editorError, matchWrap().apply { topMargin = dp(8) })
        var lastRequest = ""
        var operationId = ""

        val scroll = ScrollView(this).apply { addView(form) }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "New note" else "Edit note")
            .setView(scroll)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save", null)
            .create()
        dialog.setOnShowListener {
            dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val cleanTitle = title.text.toString().trim().take(500)
                val cleanContent = content.text.toString().take(64_000)
                val cleanTags = tags.text.toString().split(',').map(String::trim).filter(String::isNotBlank)
                if (cleanTitle.isBlank() && cleanContent.isBlank()) {
                    editorError.text = "Add a title or some text"
                    return@setOnClickListener
                }
                val request = JSONObject().put("title", cleanTitle).put("content", cleanContent)
                    .put("tags", JSONArray(cleanTags)).put("pinned", pinned.isChecked)
                if (lastRequest != request.toString() || operationId.isBlank()) {
                    lastRequest = request.toString()
                    operationId = domain.newUiOperationId(if (existing == null) "create" else "edit")
                }
                val pinValue = pinned.isChecked
                editorError.text = ""
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
                listOf(title, content, tags, pinned).forEach { it.isEnabled = false }
                dialog.setCancelable(false)
                runMutation(onSuccess = { dialog.dismiss() }, onFailure = { failure ->
                    editorError.text = failure.message ?: "The note was not saved. Try again."
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
                    listOf(title, content, tags, pinned).forEach { it.isEnabled = true }
                    dialog.setCancelable(true)
                }) {
                    if (existing == null) {
                        domain.create(
                            request,
                            operationId,
                            "ui",
                        )
                    } else {
                        domain.updateFromUi(
                            existing.entityId, cleanTitle, cleanContent, cleanTags, pinValue,
                            operationId, existing.resourceVersion,
                        ) ?: error("note not found")
                    }
                }
            }
        }
        dialog.show()
    }

    private fun confirmDelete(note: NoteRecord) {
        AlertDialog.Builder(this)
            .setTitle("Delete note?")
            .setMessage(note.title.ifBlank { note.content.take(80).ifBlank { "Untitled" } })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                runMutation {
                    check(domain.deleteFromUi(note.entityId, domain.newUiOperationId("delete"))) { "note not found" }
                }
            }
            .show()
    }

    private fun handleCreateIntent(source: Intent?) {
        if (handledCreateIntent || source?.action != "android.intent.action.CREATE_NOTE") return
        handledCreateIntent = true
        showEditor(
            null,
            source.getStringExtra(Intent.EXTRA_TITLE).orEmpty(),
            source.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty(),
        )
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
        private val TIME = DateTimeFormatter.ofPattern("MMM d, HH:mm")
        private val SURFACE = Color.rgb(245, 247, 244)
        private val INK = Color.rgb(31, 43, 38)
        private val BODY = Color.rgb(57, 68, 63)
        private val MUTED = Color.rgb(100, 111, 106)
        private val PRIMARY = Color.rgb(63, 109, 90)
        private val PRIMARY_FAINT = Color.rgb(228, 240, 234)
        private val BORDER = Color.rgb(220, 226, 222)
        private val DANGER = Color.rgb(178, 55, 62)
    }
}
