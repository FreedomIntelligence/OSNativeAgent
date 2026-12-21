package org.osnative.alarm.ui

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.alarm.AlarmContract
import org.osnative.alarm.R
import org.osnative.alarm.data.AlarmRecord
import org.osnative.alarm.domain.AlarmDomainService
import org.osnative.alarm.domain.AlarmEditorTimePolicy
import org.osnative.alarm.domain.AlarmTimeSelection
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

class MainActivity : Activity() {
    private val domain by lazy { AlarmDomainService(applicationContext) }
    private lateinit var listContainer: LinearLayout
    private lateinit var statusText: TextView
    private val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = refresh()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = SURFACE
        window.navigationBarColor = SURFACE
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        buildScreen()
        requestDeliveryAccessIfNeeded()
    }

    override fun onStart() {
        super.onStart()
        contentResolver.registerContentObserver(AlarmContract.STATE_URI, true, observer)
        refresh()
        Thread { domain.recoverPendingSchedules() }.start()
    }

    override fun onStop() {
        contentResolver.unregisterContentObserver(observer)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        refresh()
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
            text = "Alarms"
            textSize = 34f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(INK)
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        }, matchWrap())
        statusText = TextView(this).apply {
            id = R.id.alarm_status
            textSize = 16f
            setTextColor(MUTED)
            setPadding(0, dp(4), 0, dp(22))
        }
        page.addView(statusText, matchWrap())
        listContainer = LinearLayout(this).apply {
            id = R.id.alarm_list
            orientation = LinearLayout.VERTICAL
            contentDescription = "Alarm list"
        }
        page.addView(listContainer, matchWrap())
        scroll.addView(page, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        frame.addView(scroll, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        frame.addView(Button(this).apply {
            id = R.id.alarm_add
            text = "+"
            textSize = 30f
            setTextColor(Color.WHITE)
            contentDescription = "Add alarm"
            background = rounded(PRIMARY, 28f)
            elevation = dp(8).toFloat()
            setOnClickListener {
                requestDeliveryAccessIfNeeded()
                showEditor(null)
            }
        }, FrameLayout.LayoutParams(dp(72), dp(72), Gravity.END or Gravity.BOTTOM).apply {
            setMargins(dp(24), dp(24), dp(24), dp(28))
        })
        setContentView(frame)
    }

    private fun refresh() {
        val records = domain.list()
        listContainer.removeAllViews()
        val active = records.filter { it.alarmState == 1 && it.nextTriggerAt != null && it.schedulingStatus == "scheduled" }
            .minByOrNull { it.nextTriggerAt ?: Long.MAX_VALUE }
        statusText.text = when {
            !hasNotificationAccess() -> "Notifications are off · tap + to grant access"
            !canScheduleExact() -> "Exact alarm access is required"
            records.any { it.schedulingStatus in setOf("pending", "failed") } -> "Alarm scheduling needs attention · open the alarm to retry"
            active != null -> "Next · ${FULL_DATE.format(Instant.ofEpochMilli(active.nextTriggerAt!!).atZone(ZoneId.systemDefault()))}"
            else -> "No alarms scheduled"
        }
        if (records.isEmpty()) {
            listContainer.addView(emptyState(), matchHeight(300))
        } else {
            records.sortedWith(compareBy<AlarmRecord> { it.alarmTime }.thenBy { it.entityId }).forEach { record ->
                listContainer.addView(alarmCard(record), matchWrap().apply { bottomMargin = dp(14) })
            }
        }
    }

    private fun alarmCard(record: AlarmRecord): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(16), dp(14))
            background = rounded(if (record.alarmState == 1) Color.WHITE else DISABLED_CARD, 20f)
            elevation = dp(1).toFloat()
            contentDescription = "${record.alarmTitle}, ${TIME.format(atZone(record.alarmTime))}, ${repeatLabel(record)}, ${if (record.alarmState == 1) "on" else "off"}"
        }
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val copy = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        copy.addView(TextView(this).apply {
            id = R.id.alarm_time
            text = TIME.format(atZone(record.alarmTime))
            textSize = 42f
            setTypeface(typeface, Typeface.NORMAL)
            setTextColor(if (record.alarmState == 1) INK else MUTED)
        }, matchWrap())
        copy.addView(TextView(this).apply {
            id = R.id.alarm_title
            text = record.alarmTitle.ifBlank { "Alarm" }
            textSize = 17f
            setTextColor(if (record.alarmState == 1) INK else MUTED)
            setPadding(0, 0, 0, dp(2))
        }, matchWrap())
        copy.addView(TextView(this).apply {
            text = repeatLabel(record)
            textSize = 14f
            setTextColor(if (record.alarmState == 1) PRIMARY else MUTED)
        }, matchWrap())
        top.addView(copy, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(Switch(this).apply {
            id = R.id.alarm_toggle
            isChecked = record.alarmState == 1
            contentDescription = "Turn ${record.alarmTitle} ${if (isChecked) "off" else "on"}"
            setOnCheckedChangeListener { _, checked ->
                if (checked == (record.alarmState == 1)) return@setOnCheckedChangeListener
                modify(record, JSONObject().put("alarmState", if (checked) 1 else 0))
            }
        }, LinearLayout.LayoutParams(dp(72), dp(52)))
        card.addView(top, matchWrap())

        if (record.deliveryOutcome in setOf("missed", "missed_occurrence")) {
            card.addView(TextView(this).apply {
                text = record.deliveryReason
                textSize = 13f
                setTextColor(DANGER)
                contentDescription = record.deliveryReason
            }, matchWrap())
        }
        if (record.schedulingStatus in setOf("pending", "failed")) {
            card.addView(TextView(this).apply {
                text = if (record.schedulingStatus == "failed") "Not scheduled · ${record.schedulingError}" else "Scheduling pending"
                textSize = 13f
                setTextColor(DANGER)
                setOnClickListener { Thread { domain.recoverPendingSchedules() }.start() }
                contentDescription = "${text}. Tap to retry scheduling"
            }, matchWrap())
        }
        record.nextTriggerAt?.takeIf { record.alarmState == 1 && record.schedulingStatus == "scheduled" }?.let { next ->
            card.addView(TextView(this).apply {
                text = "Next ${FULL_DATE.format(atZone(next))}"
                textSize = 13f
                setTextColor(MUTED)
                setPadding(0, dp(10), 0, 0)
            }, matchWrap())
        }
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(0, dp(10), 0, 0)
        }
        actions.addView(Button(this).apply {
            id = R.id.alarm_edit
            text = "Edit"
            contentDescription = "Edit alarm ${record.alarmTitle}"
            setOnClickListener { showEditor(record) }
        }, LinearLayout.LayoutParams(dp(104), dp(48)))
        actions.addView(Button(this).apply {
            id = R.id.alarm_delete
            text = "Delete"
            contentDescription = "Delete alarm ${record.alarmTitle}"
            setTextColor(DANGER)
            setOnClickListener { confirmDelete(record) }
        }, LinearLayout.LayoutParams(dp(112), dp(48)).apply { leftMargin = dp(8) })
        card.addView(actions, matchWrap())
        return card
    }

    private fun emptyState(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        addView(TextView(this@MainActivity).apply {
            text = "◷"
            textSize = 56f
            gravity = Gravity.CENTER
            setTextColor(PRIMARY)
        }, matchWrap())
        addView(TextView(this@MainActivity).apply {
            text = "No alarms yet"
            textSize = 21f
            gravity = Gravity.CENTER
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(INK)
        }, matchWrap())
        addView(TextView(this@MainActivity).apply {
            text = "Tap + to create an alarm"
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(MUTED)
        }, matchWrap())
    }

    private fun showEditor(existing: AlarmRecord?) {
        val initial = existing?.let { atZone(it.alarmTime) } ?: ZonedDateTime.now().plusHours(1).withSecond(0).withNano(0)
        val initialSelection = AlarmEditorTimePolicy.from24Hour(initial.hour, initial.minute)
        val form = LinearLayout(this).apply {
            id = R.id.alarm_editor
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(8))
            contentDescription = if (existing == null) "New alarm editor" else "Edit alarm editor"
        }

        val timeCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(10))
            background = rounded(Color.WHITE, 22f)
            elevation = dp(1).toFloat()
        }
        val pickerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val period = wheelPicker(
            minimum = 0,
            maximum = 1,
            selected = initialSelection.period,
            values = arrayOf("AM", "PM"),
            description = "AM or PM",
        )
        val hour = wheelPicker(
            minimum = 1,
            maximum = 12,
            selected = initialSelection.hour,
            values = Array(12) { (it + 1).toString().padStart(2, '0') },
            description = "Alarm hour",
        )
        val minute = wheelPicker(
            minimum = 0,
            maximum = 59,
            selected = initialSelection.minute,
            values = Array(60) { it.toString().padStart(2, '0') },
            description = "Alarm minute",
        )
        pickerRow.addView(
            wheelColumn("AM / PM", period, R.id.alarm_period_picker, "AM or PM wheel"),
            LinearLayout.LayoutParams(0, dp(196), 1.05f),
        )
        pickerRow.addView(
            wheelColumn("Hour", hour, R.id.alarm_hour_picker, "Hour wheel"),
            LinearLayout.LayoutParams(0, dp(196), 1f),
        )
        pickerRow.addView(
            wheelColumn("Minute", minute, R.id.alarm_minute_picker, "Minute wheel"),
            LinearLayout.LayoutParams(0, dp(196), 1f),
        )
        timeCard.addView(pickerRow, matchWrap())
        val nextOccurrence = TextView(this).apply {
            id = R.id.alarm_next_occurrence
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(PRIMARY)
            setPadding(0, dp(2), 0, dp(2))
            contentDescription = "Next alarm occurrence"
        }
        timeCard.addView(nextOccurrence, matchWrap())
        form.addView(timeCard, matchWrap())

        fun currentSelection() = AlarmTimeSelection(period.value, hour.value, minute.value)
        fun updateNextOccurrence() {
            val resolved = AlarmEditorTimePolicy.resolveForSave(
                existingAlarmTime = existing?.alarmTime,
                preserveExistingSingle = existing?.daysOfWakeType == 0,
                selection = currentSelection(),
                nowMillis = System.currentTimeMillis(),
            )
            nextOccurrence.text = "Next · ${FULL_DATE.format(atZone(resolved))}"
        }
        val pickerListener = NumberPicker.OnValueChangeListener { _, _, _ -> updateNextOccurrence() }
        period.setOnValueChangedListener(pickerListener)
        hour.setOnValueChangedListener(pickerListener)
        minute.setOnValueChangedListener(pickerListener)
        updateNextOccurrence()

        val settingsCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(2), dp(16), dp(2))
            background = rounded(Color.WHITE, 20f)
            elevation = dp(1).toFloat()
        }
        form.addView(settingsCard, matchWrap().apply { topMargin = dp(14) })

        val repeatOptions = listOf("Once", "Every day", "Custom days")
        val repeat = settingSpinner(
            settingsCard,
            "Repeat",
            repeatOptions,
            when (existing?.daysOfWakeType ?: 0) { 2 -> 1; 3 -> 2; else -> 0 },
            R.id.alarm_repeat,
        )
        val title = EditText(this).apply {
            id = R.id.alarm_title_input
            hint = "Alarm"
            setText(existing?.alarmTitle.orEmpty())
            contentDescription = "Alarm name"
            isSingleLine = true
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            textSize = 16f
            setTextColor(INK)
            setHintTextColor(MUTED)
            background = null
        }
        addSettingRow(settingsCard, "Alarm name", title)
        val dayRow = LinearLayout(this).apply {
            id = R.id.alarm_day_row
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(2), 0, dp(8))
            contentDescription = "Custom repeat weekdays"
        }
        val checkedDays = existing?.daysOfWeek.orEmpty().toSet()
        val dayBoxes = DAY_LABELS.mapIndexed { index, text ->
            CheckBox(this).apply {
                this.text = text
                isChecked = index + 1 in checkedDays
                contentDescription = DAY_NAMES[index]
                buttonTintList = android.content.res.ColorStateList.valueOf(PRIMARY)
            }.also { dayRow.addView(it, LinearLayout.LayoutParams(0, dp(48), 1f)) }
        }
        dayRow.visibility = if (repeat.selectedItemPosition == 2) View.VISIBLE else View.GONE
        repeat.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                dayRow.visibility = if (position == 2) View.VISIBLE else View.GONE
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        settingsCard.addView(dayRow, matchWrap())

        val snoozeDurations = listOf(5, 10, 15, 20, 25, 30)
        val snoozeTotals = listOf(0, 1, 3, 5, 10)
        val ringDurations = listOf(1, 5, 10, 15, 20, 30)
        val snoozeDuration = settingSpinner(
            settingsCard,
            "Snooze interval",
            snoozeDurations.map { "$it min" },
            snoozeDurations.indexOf(existing?.alarmSnoozeDuration?.toInt() ?: 10).coerceAtLeast(0),
            R.id.alarm_snooze_duration,
        )
        val snoozeTotal = settingSpinner(
            settingsCard,
            "Snooze repeats",
            snoozeTotals.map { if (it == 0) "Off" else "$it×" },
            snoozeTotals.indexOf(existing?.alarmSnoozeTotal?.toInt() ?: 3).coerceAtLeast(0),
            R.id.alarm_snooze_total,
        )
        val ringDuration = settingSpinner(
            settingsCard,
            "Ring duration",
            ringDurations.map { "$it min" },
            ringDurations.indexOf(existing?.alarmRingDuration?.toInt() ?: 20).coerceAtLeast(0),
            R.id.alarm_ring_duration,
        )

        val editorError = TextView(this).apply {
            setTextColor(DANGER)
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        form.addView(editorError, matchWrap().apply { topMargin = dp(8) })
        var lastRequest = ""
        var operationId = ""
        val scroll = ScrollView(this).apply {
            isFillViewport = false
            clipToPadding = false
            addView(form)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(if (existing == null) "New alarm" else "Edit alarm")
            .setView(scroll)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Save", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val wakeType = when (repeat.selectedItemPosition) { 1 -> 2; 2 -> 3; else -> 0 }
                val days = dayBoxes.mapIndexedNotNull { index, box -> (index + 1).takeIf { box.isChecked } }
                if (wakeType == 3 && days.isEmpty()) {
                    editorError.text = "Choose at least one weekday"
                    return@setOnClickListener
                }
                val alarmEpoch = AlarmEditorTimePolicy.resolveForSave(
                    existingAlarmTime = existing?.alarmTime,
                    preserveExistingSingle = existing?.daysOfWakeType == 0 && wakeType == 0,
                    selection = currentSelection(),
                    nowMillis = System.currentTimeMillis(),
                )
                val local = atZone(alarmEpoch).toLocalDateTime()
                val patch = JSONObject()
                    .put("alarmTime", COMPACT.format(local))
                    .put("alarmTitle", title.text.toString().trim().ifBlank { "Alarm" })
                    .put("alarmState", 1)
                    .put("alarmSnoozeDuration", snoozeDurations[snoozeDuration.selectedItemPosition])
                    .put("alarmSnoozeTotal", snoozeTotals[snoozeTotal.selectedItemPosition])
                    .put("alarmRingDuration", ringDurations[ringDuration.selectedItemPosition])
                    .put("daysOfWakeType", wakeType)
                    .put("daysOfWeek", JSONArray(days))
                if (lastRequest != patch.toString() || operationId.isBlank()) {
                    lastRequest = patch.toString()
                    operationId = domain.newUiOperationId(if (existing == null) "create" else "modify")
                }
                editorError.text = ""
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = false
                (listOf<View>(period, hour, minute, repeat, title, snoozeDuration, snoozeTotal, ringDuration) + dayBoxes)
                    .forEach { it.isEnabled = false }
                dialog.setCancelable(false)
                runMutation(onSuccess = { dialog.dismiss() }, onFailure = { failure ->
                    editorError.text = failure.message ?: "The alarm was not saved. Try again."
                    dialog.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = true
                    dialog.getButton(AlertDialog.BUTTON_NEGATIVE).isEnabled = true
                    (listOf<View>(period, hour, minute, repeat, title, snoozeDuration, snoozeTotal, ringDuration) + dayBoxes)
                        .forEach { it.isEnabled = true }
                    dialog.setCancelable(true)
                }) {
                    if (existing == null) {
                        domain.create(patch, operationId, "ui")
                    } else {
                        domain.modify(patch.put("entityId", existing.entityId), operationId, "ui")
                            ?: error("alarm not found")
                    }
                }
            }
        }
        dialog.show()
    }

    private fun wheelPicker(
        minimum: Int,
        maximum: Int,
        selected: Int,
        values: Array<String>,
        description: String,
    ): NumberPicker = NumberPicker(this).apply {
        minValue = minimum
        maxValue = maximum
        displayedValues = values
        value = selected.coerceIn(minimum, maximum)
        wrapSelectorWheel = true
        descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        contentDescription = description
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            setTextColor(INK)
            setTextSize(sp(25f))
            setSelectionDividerHeight(dp(2))
        }
    }

    private fun wheelColumn(
        title: String,
        picker: NumberPicker,
        id: Int,
        description: String,
    ): View = LinearLayout(this).apply {
        this.id = id
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        contentDescription = description
        addView(TextView(this@MainActivity).apply {
            text = title
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(MUTED)
        }, matchWrap())
        addView(picker, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
    }

    private fun settingSpinner(
        container: LinearLayout,
        title: String,
        choices: List<String>,
        selected: Int,
        id: Int,
    ): Spinner = Spinner(this).apply {
        this.id = id
        adapter = ArrayAdapter(
            this@MainActivity,
            android.R.layout.simple_spinner_item,
            choices,
        ).also { it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        setSelection(selected.coerceIn(0, choices.lastIndex))
        contentDescription = title
        addSettingRow(container, title, this)
    }

    private fun addSettingRow(container: LinearLayout, title: String, control: View) {
        if (container.childCount > 0) {
            container.addView(View(this).apply { setBackgroundColor(DIVIDER) }, matchHeight(1))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(58)
        }
        row.addView(TextView(this).apply {
            text = title
            textSize = 16f
            setTextColor(INK)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(control, LinearLayout.LayoutParams(dp(168), ViewGroup.LayoutParams.WRAP_CONTENT))
        container.addView(row, matchWrap())
    }

    private fun modify(record: AlarmRecord, patch: JSONObject) {
        patch.put("entityId", record.entityId)
        runMutation {
            domain.modify(patch, domain.newUiOperationId("modify"), "ui") ?: error("alarm not found")
        }
    }

    private fun confirmDelete(record: AlarmRecord) {
        AlertDialog.Builder(this)
            .setTitle("Delete alarm?")
            .setMessage("${TIME.format(atZone(record.alarmTime))} · ${record.alarmTitle}")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                runMutation { domain.delete(listOf(record.entityId), domain.newUiOperationId("delete"), "ui") }
            }
            .show()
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

    private fun requestDeliveryAccessIfNeeded() {
        if (!hasNotificationAccess()) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 701)
        if (!canScheduleExact()) {
            runCatching {
                startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:$packageName")))
            }
        }
    }

    private fun hasNotificationAccess(): Boolean =
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED &&
            getSystemService(android.app.NotificationManager::class.java).areNotificationsEnabled()

    private fun canScheduleExact(): Boolean = getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    private fun repeatLabel(record: AlarmRecord): String = when (record.daysOfWakeType) {
        0 -> "Once · ${DATE.format(atZone(record.alarmTime))}"
        2 -> "Every day"
        3 -> record.daysOfWeek.joinToString(" · ") { DAY_LABELS[it - 1] }
        1 -> "Legal holidays"
        4 -> "Legal workdays"
        else -> "Custom"
    }

    private fun rounded(color: Int, radiusDp: Float): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = dp(radiusDp).toFloat()
    }

    private fun atZone(epochMillis: Long): ZonedDateTime = Instant.ofEpochMilli(epochMillis).atZone(ZoneId.systemDefault())
    private fun matchWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
    private fun matchHeight(value: Int) = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(value))
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
    private fun dp(value: Float): Int = (value * resources.displayMetrics.density).toInt()
    private fun sp(value: Float): Float = value * resources.displayMetrics.scaledDensity

    companion object {
        private val COMPACT = DateTimeFormatter.ofPattern("yyyyMMdd HHmmss")
        private val TIME = DateTimeFormatter.ofPattern("HH:mm")
        private val DATE = DateTimeFormatter.ofPattern("EEE, MMM d")
        private val FULL_DATE = DateTimeFormatter.ofPattern("EEE, MMM d · HH:mm")
        private val DAY_LABELS = listOf("M", "T", "W", "T", "F", "S", "S")
        private val DAY_NAMES = listOf("Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday")
        private val SURFACE = Color.rgb(245, 247, 251)
        private val DISABLED_CARD = Color.rgb(234, 237, 243)
        private val INK = Color.rgb(25, 35, 53)
        private val MUTED = Color.rgb(95, 105, 122)
        private val PRIMARY = Color.rgb(49, 93, 168)
        private val DANGER = Color.rgb(176, 52, 62)
        private val DIVIDER = Color.rgb(228, 232, 239)
    }
}
