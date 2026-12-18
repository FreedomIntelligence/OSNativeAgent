package org.osnative.agent.gui

import android.app.Activity
import android.app.Instrumentation
import android.app.UiAutomation
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.AgentApplication
import org.osnative.agent.broker.BrokerRequest
import org.osnative.agent.broker.BrokerResult
import org.osnative.agent.broker.StaticCapabilityCatalog
import org.osnative.agent.ui.TrustedActionCoordinator
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Device-only component checks, not a model policy or a scored reference run.
 * Uses the real broker and accessibility service. The Notes draft is cancelled;
 * DiDi stops at a selected destination, without submitting an order.
 */
class GuiContractInstrumentation : Instrumentation() {
    private val checks = JSONArray()
    private val session = "osa_gui_contract_${UUID.randomUUID()}"
    private val graph get() = (targetContext.applicationContext as AgentApplication).graph
    private val notes = "org.osnative.notes"
    private val didi = "com.phoneuse.mdidi"
    private var probe: String? = null
    private val navigationSamples = JSONArray()

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        probe = arguments?.getString("probe")
        start()
    }

    override fun onStart() {
        var failure: String? = null
        var ownsTestState = false
        try {
            waitForIdleSync()
            check(graph.store.sessions().length() == 0) { "device_has_existing_sessions" }
            check(graph.store.monitors().isEmpty()) { "device_has_existing_monitors" }
            ownsTestState = true
            // Instrumentation restarts the target process; Android marks a
            // previously bound service crashed until its registration changes.
            val automation = getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            automation.adoptShellPermissionIdentity("android.permission.WRITE_SECURE_SETTINGS")
            try {
                val key = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                val component = "org.osnative.agent/org.osnative.agent.gui.AgentAccessibilityService"
                val previous = Settings.Secure.getString(targetContext.contentResolver, key).orEmpty()
                check(previous.split(':').contains(component)) { "accessibility_not_registered" }
                Settings.Secure.putString(targetContext.contentResolver, key, previous.split(':').filter { it != component }.joinToString(":"))
                SystemClock.sleep(250)
                Settings.Secure.putString(targetContext.contentResolver, key, previous)
            } finally { automation.dropShellPermissionIdentity() }
            eventually { AgentAccessibilityService.instance != null }
            graph.setAgentEnabled(true)
            graph.store.upsertSession(session, "GUI component contract audit")
            if (probe == "deadline") {
                verifyDeadline()
            } else if (probe == "gui_recovery") {
                verifyLaunchStack()
                verifyStaleNodesAndScroll()
                verifyForm()
            } else if (probe == "gui_observation") {
                verifyObservationIdentity()
            } else if (probe == "smarthome_back") {
                verifySmartHomeBackTiming()
            } else if (probe == "accuracy") {
                verifyAlarmAccuracy()
                verifySearchAccuracy()
            } else {
                check(probe == null) { "unknown_probe" }
                verifyForm()
                verifyDidi()
                verifyTicketSelectionState()
            }
        } catch (error: Throwable) {
            failure = "${error.javaClass.simpleName}:${error.message}; ${error.stackTrace.firstOrNull()}"
        } finally {
            if (ownsTestState) {
                TrustedActionCoordinator.cancelAll(targetContext)
                TrustedActionCoordinator.detachExternalResponder()
                graph.clearRunState()
                targetContext.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
        val report = JSONObject().put("checks", checks).put("passed", failure == null)
            .put("error", failure ?: JSONObject.NULL).put("model_calls", 0)
            .put("business_orders_submitted", 0).put("saved_notes_created", 0)
            .put("navigation_samples", navigationSamples)
        finish(if (failure == null) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("contract_report", report.toString()) })
    }

    private fun shell(command: String): String = android.os.ParcelFileDescriptor.AutoCloseInputStream(
        getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).executeShellCommand(command)
    ).bufferedReader().use { it.readText() }

    private fun verifyObservationIdentity() {
        open(notes)
        fun observe(): JSONObject = success(call("gui.observe", JSONObject()
            .put("expected_package", notes).put("screenshot", "none")))
        val first = observe()
        val second = observe()
        check(first.getJSONArray("nodes").length() > 0) { "empty_current_tree" }
        check(first.getString("tree_id") == second.getString("tree_id")) { "unchanged_tree_identity_changed" }
        check(second.optBoolean("tree_unchanged")) { "unchanged_tree_not_detected" }
        check(first.getJSONArray("nodes").toString() == second.getJSONArray("nodes").toString()) { "fresh_handles_changed" }
        passed("identical_live_tree_reuses_handles_and_keeps_current_nodes")
        click(notes, JSONObject().put("description", "Create note"))
        val form = observe()
        check(first.getString("tree_id") != form.getString("tree_id")) { "changed_tree_identity_not_updated" }
        val title = find(notes, JSONObject().put("description", "Note title")).single()
        success(call("gui.set.text", JSONObject().put("expected_package", notes)
            .put("node_handle", title.getString("node_handle")).put("text", "GUI observation draft")
            .put("observe_screenshot", false)))
        val changed = observe()
        check(form.getString("tree_id") != changed.getString("tree_id")) { "text_change_not_observed" }
        check(changed.getJSONArray("nodes").toString().contains("GUI observation draft")) { "new_text_missing" }
        passed("changed_live_tree_and_text_are_returned")
        click(notes, JSONObject().put("text", "Cancel").put("clickable", true))
        val stale = call("gui.set.text", JSONObject().put("expected_package", notes)
            .put("node_handle", title.getString("node_handle")).put("text", "Must not appear")
            .put("observe_screenshot", false))
        check(stale.errorCode == "STALE_UI") { "old_form_handle_was_not_rejected" }
        passed("dedup_does_not_weaken_live_stale_node_validation")
    }

    private fun verifyDeadline() {
        // A cold runtime must not call a model; Android still persists the wake-up.
        shell("am stopservice -n org.osnative.agent/.runtime.RuntimeClientService")
        eventually { org.osnative.agent.runtime.RuntimeClientService.instance == null }
        val seen = java.util.concurrent.CountDownLatch(1)
        val sink = graph.monitors.eventSink
        graph.monitors.eventSink = { _, body ->
            if (body.optString("session_id") == session && body.optString("event_type") == "deadline_reached") seen.countDown()
        }
        try {
            graph.monitors.register(session, JSONObject().put("source", "time").put("event_type", "deadline_reached")
                .put("filter", JSONObject().put("deadline_at", System.currentTimeMillis() + 2_000)).put("one_shot", true))
            check(seen.await(15, TimeUnit.SECONDS)) { "android_alarm_did_not_fire" }
            check(graph.store.monitors(session).isEmpty()) { "one_shot_monitor_not_removed" }
            check(graph.store.pending().any { it.second == "session.event" && it.third.optString("session_id") == session }) { "deadline_not_persisted" }
            passed("android_deadline_fires_without_app_notification_and_consumes_one_shot")
        } finally { graph.monitors.eventSink = sink }
    }

    private fun verifyLaunchStack() {
        val hotel = "com.dynamicworld.hotelbooking"
        val payment = "com.dynamicworld.payment"
        open(hotel)
        val task = Regex("topResumedActivity=.*com\\.dynamicworld\\.hotelbooking/[^\\n]* t(\\d+)")
            .find(shell("dumpsys activity activities"))?.groupValues?.get(1) ?: error("hotel_task_missing")
        shell("am start -W --task $task -n $payment/.MainActivity")
        eventually { AgentAccessibilityService.instance?.observedForeground() == payment }
        val result = success(call("system.app.open", JSONObject().put("package", hotel)))
        check(result.getBoolean("foreground_verified") && result.getString("foreground_package") == hotel)
        check(AgentAccessibilityService.instance?.observedForeground() == hotel)
        val stack = shell("dumpsys activity activities")
        for (pkg in listOf(hotel, payment)) {
            check(Regex("ActivityRecord\\{[^\\n]*${Regex.escape(pkg)}/[^\\n]* t$task[} ]").containsMatchIn(stack)) {
                "launch_destroyed_existing_activity:$pkg"
            }
        }
        navigationSamples.put(JSONObject().put("launch_result", result).put("task", task)
            .put("both_activities_preserved", true))
        passed("app_open_reorders_merchant_to_foreground_without_destroying_checkout")
        check(success(call("gui.open.app", JSONObject().put("package", hotel))).getBoolean("foreground_verified"))
        passed("gui_open_app_uses_same_verified_launch")
        shell("am force-stop $payment")
    }

    private fun verifyStaleNodesAndScroll() {
        val pkg = "org.osnative.agent.test"
        fun fixture(page: String) {
            targetContext.startActivity(Intent().setClassName(pkg, "org.osnative.agent.gui.GuiRegressionActivity")
                .putExtra("page", page).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            eventually { AgentAccessibilityService.instance?.observedForeground() == pkg }
            // Both fixtures share a package, so foreground alone also matches
            // the outgoing picker Activity while the scroll Activity is opening.
            eventually { find(pkg, JSONObject().put("text", if (page == "scroll") "Row 0" else "Booking form")).size == 1 }
            // Foreground identity can arrive before the Activity transition ends.
            // A fixed 400 ms delay captured an offset layout on the API 37 phone;
            // rejecting its subsequently moved handle as STALE_UI was correct.
            getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES).waitForIdle(500, 5_000)
        }
        fun observe(): JSONObject = success(call("gui.observe", JSONObject().put("expected_package", pkg)
            .put("include_tree", true).put("screenshot", "none")))
        fun scroller(observation: JSONObject): JSONObject {
            val nodes = observation.getJSONArray("nodes")
            return (0 until nodes.length()).map(nodes::getJSONObject).single { it.optBoolean("scrollable") }
        }
        fixture("picker")
        val oldGuests = find(pkg, JSONObject().put("text", "Guests")).single()
        click(pkg, JSONObject().put("text", "Open picker"))
        val staleClick = call("gui.click", JSONObject().put("expected_package", pkg)
            .put("node_handle", oldGuests.getString("node_handle")).put("observe_screenshot", false))
        check(staleClick.errorCode == "STALE_UI" && !staleClick.retryable)
        check(find(pkg, JSONObject().put("text", "Unexpected old-node click")).isEmpty())
        check(find(pkg, JSONObject().put("text", "Next month")).size == 1)
        passed("old_page_handle_rejected_in_same_activity_without_clicking_new_control")

        fixture("scroll")
        val before = scroller(observe())
        navigationSamples.put(JSONObject().put("scroll_before", before))
        check(before.getJSONArray("available_scroll_directions").length() > 0) { "scroll_fixture_has_no_available_direction" }
        val boundary = call("gui.scroll", JSONObject().put("expected_package", pkg)
            .put("node_handle", before.getString("node_handle")).put("direction", "up").put("observe_screenshot", false))
        check(boundary.errorCode == "SCROLL_DIRECTION_UNAVAILABLE" && boundary.data?.optBoolean("performed") == false) {
            "unexpected_scroll_boundary:${boundary.toJson()}"
        }
        passed("scroll_boundary_reported_without_dispatch_or_blind_retry")
        success(call("gui.scroll", JSONObject().put("expected_package", pkg)
            .put("node_handle", before.getString("node_handle")).put("direction", "down").put("observe_screenshot", false)))
        eventually { find(pkg, JSONObject().put("text", "Row 0")).isEmpty() }
        passed("available_scroll_direction_really_moves_content")
        val oldScroll = scroller(observe())
        click(pkg, JSONObject().put("text", "Switch page"))
        val staleScroll = call("gui.scroll", JSONObject().put("expected_package", pkg)
            .put("node_handle", oldScroll.getString("node_handle")).put("direction", "down").put("observe_screenshot", false))
        check(staleScroll.errorCode == "STALE_UI" && !staleScroll.retryable)
        passed("old_scroll_container_rejected_after_page_replacement")

        val screenshot = success(call("gui.screenshot", JSONObject().put("expected_package", pkg).put("max_dimension", 1080)))
        val full = screenshot.getJSONObject("image_geometry")
        check(full.getInt("display_height") > full.getInt("image_height"))
        check(full.getDouble("screen_pixels_per_image_pixel_y") == full.getInt("display_height").toDouble() / full.getInt("image_height"))
        SystemClock.sleep(500)
        val cropped = success(call("gui.screenshot.region", JSONObject().put("expected_package", pkg)
            .put("left", 0).put("top", 100).put("right", 800).put("bottom", 900).put("max_dimension", 400)))
            .getJSONObject("image_geometry")
        check(cropped.getJSONArray("crop_bounds").toString() == "[0,100,800,900]")
        check(cropped.getInt("display_height") == full.getInt("display_height"))
        check(cropped.getDouble("screen_pixels_per_image_pixel_y") == 800.0 / cropped.getInt("image_height"))
        passed("full_and_cropped_screenshots_expose_actual_screen_coordinate_mapping")
    }

    private fun verifySmartHomeBackTiming() {
        val pkg = "com.dynamicworld.smarthome"
        open(pkg)
        repeat(3) { iteration ->
            var device: JSONObject? = null
            repeat(8) {
                if (device == null) {
                    val candidate = find(pkg, JSONObject().put("resource_id", "device_living_room_thermostat")).singleOrNull()
                    val bounds = candidate?.optJSONArray("bounds")
                    if (bounds != null && (bounds.getInt(1) + bounds.getInt(3)) / 2 in 150..2100) {
                        device = candidate
                    } else {
                        success(call("gui.scroll", JSONObject().put("expected_package", pkg)
                            .put("direction", "down").put("observe_screenshot", false)))
                    }
                }
            }
            check(device != null) { "thermostat_not_visible" }
            click(pkg, JSONObject().put("node_handle", requireNotNull(device).getString("node_handle")))
            eventually { find(pkg, JSONObject().put("resource_id", "btn_back_devices")).size == 1 }
            val back = find(pkg, JSONObject().put("resource_id", "btn_back_devices")).single()
            val started = SystemClock.elapsedRealtime()
            val returned = success(call("gui.click", JSONObject().put("expected_package", pkg)
                .put("node_handle", back.getString("node_handle")).put("observe_screenshot", false)))
            val sample = JSONObject().put("iteration", iteration + 1)
                .put("action_elapsed_ms", SystemClock.elapsedRealtime() - started)
                .put("returned_observation", returned)
            navigationSamples.put(sample)
            val returnedNodes = returned.getJSONArray("nodes")
            check((0 until returnedNodes.length()).map(returnedNodes::getJSONObject)
                .none { it.optString("resource_id") == "btn_back_devices" }) { "post_action_returned_outgoing_page" }
            val observationArgs = JSONObject().put("expected_package", pkg)
                .put("include_tree", true).put("max_nodes", 120).put("screenshot", "none")
            sample.put("immediate_reobserve", success(call("gui.observe", observationArgs)))
            SystemClock.sleep(1200)
            sample.put("settled_reobserve", success(call("gui.observe", observationArgs)))
            check(find(pkg, JSONObject().put("resource_id", "btn_back_devices")).isEmpty()) { "back_did_not_leave_detail" }
            check(find(pkg, JSONObject().put("resource_id", "screen_home_favorites")).size == 1) { "back_did_not_reach_home" }
        }
        passed("smarthome_back_eventually_returns_home_without_device_mutation")
    }

    private fun deviceTool(name: String, arguments: JSONObject): BrokerResult =
        call("os.device_tools.call_device_tool.v1", JSONObject().put("toolName", name).put("arguments", arguments))

    private fun verifyAlarmAccuracy() {
        val pkg = "org.osnative.alarm"
        val schemas = success(call("os.device_tools.get_alarm_tool_schema.v1", JSONObject())).getJSONArray("details")
        val modify = (0 until schemas.length()).map(schemas::getJSONObject).single { it.getString("name") == "modify_alarm" }
        check(modify.getJSONObject("parameters").getJSONObject("properties").has("alarmTime"))
        passed("installed_agent_getter_exposes_alarm_time")
        val formatter = java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd HHmmss")
        val initial = java.time.ZonedDateTime.now().plusDays(2).withHour(13).withMinute(30).withSecond(0).withNano(0)
        val changed = initial.withHour(14)
        val title = "Accuracy audit ${UUID.randomUUID()}"
        val created = success(deviceTool("create_alarm", JSONObject().put("alarmTime", initial.format(formatter))
            .put("alarmTitle", title).put("daysOfWakeType", 0))).getJSONObject("details").getJSONObject("result")
        val entityId = created.getString("entityId")
        try {
            check(deviceTool("modify_alarm", JSONObject().put("entityId", entityId)).status != "success")
            passed("identity_only_alarm_update_rejected")
            val updated = success(deviceTool("modify_alarm", JSONObject().put("entityId", entityId)
                .put("alarmTime", changed.format(formatter)))).getJSONObject("details").getJSONObject("result")
            check(updated.getString("entityId") == entityId)
            check(updated.getLong("alarmTime") == changed.toInstant().toEpochMilli())
            check(updated.getLong("nextTriggerAt") == changed.toInstant().toEpochMilli())
            passed("broker_alarm_update_preserves_identity_and_reschedules")
            open(pkg)
            click(pkg, JSONObject().put("description", "Edit alarm $title"))
            eventually { find(pkg, JSONObject().put("resource_id", "android:id/numberpicker_input")).isNotEmpty() }
            val input = find(pkg, JSONObject().put("resource_id", "android:id/numberpicker_input"))
                .first { it.optString("text").trim() in setOf("2", "02") }
            success(call("gui.set.text", JSONObject().put("expected_package", pkg)
                .put("node_handle", input.getString("node_handle")).put("text", "03")))
            passed("ordinary_alarm_numberpicker_passes_real_gui_guard")
            click(pkg, JSONObject().put("text", "Cancel").put("clickable", true))
        } finally {
            success(deviceTool("delete_alarm", JSONObject().put("items", JSONArray().put(JSONObject().put("entityId", entityId)))))
        }
        val remaining = success(deviceTool("search_alarm", JSONObject().put("rangeType", "all")))
            .getJSONObject("details").optJSONObject("result")?.optJSONArray("items") ?: JSONArray()
        check((0 until remaining.length()).none { index ->
            val item = remaining.get(index)
            val alarm = if (item is JSONObject) item else JSONObject(item.toString())
            alarm.getString("entityId") == entityId
        }) { "deleted_alarm_still_present" }
        passed("test_alarm_deleted_without_touching_other_alarms")
    }

    private fun verifySearchAccuracy() {
        val qq = "com.phoneuse.mqq"
        open(qq)
        val entry = find(qq, JSONObject().put("text", "搜索").put("clickable", true))
            .minBy { it.getJSONArray("bounds").getInt(1) }
        click(qq, JSONObject().put("node_handle", entry.getString("node_handle")))
        passed("qq_search_entry_opened")
        val search = find(qq, JSONObject().put("editable", true)).single()
        success(call("gui.set.text", JSONObject().put("expected_package", qq)
            .put("node_handle", search.getString("node_handle")).put("text", "赵敏")))
        passed("qq_search_query_entered")
        val submit = find(qq, JSONObject().put("text", "搜索").put("clickable", true).put("editable", false))
            .minBy { it.getJSONArray("bounds").getInt(1) }
        click(qq, JSONObject().put("node_handle", submit.getString("node_handle")))
        eventually {
            val observed = success(call("gui.observe", JSONObject().put("expected_package", qq)
                .put("include_tree", true).put("max_nodes", 120).put("screenshot", "none"))).toString()
            observed.contains("赵敏") && observed.contains("联系人")
        }
        passed("qq_explicit_search_reaches_results_without_sending")
    }

    private fun verifyForm() {
        open(notes)
        click(notes, JSONObject().put("description", "Create note"))
        eventually { find(notes, JSONObject().put("description", "Note title")).isNotEmpty() }
        val title = find(notes, JSONObject().put("description", "Note title")).single()
        val content = find(notes, JSONObject().put("description", "Note content")).single()
        val fillSchema = StaticCapabilityCatalog(targetContext).descriptors().single { it.toolName == "gui_set_text" }.inputSchema
        check(fillSchema.getJSONObject("properties").getJSONObject("mode").getJSONArray("enum").toString() == "[\"replace\",\"append\"]")
        val invalidMode = call("gui.set.text", JSONObject().put("expected_package", notes)
            .put("entries", JSONArray().put(JSONObject().put("node_handle", title.getString("node_handle")).put("text", "Must not appear")))
            .put("mode", "fill").put("observe_screenshot", false))
        check(invalidMode.status != "success")
        check(find(notes, JSONObject().put("text", "Must not appear")).isEmpty())
        passed("advertised_fill_modes_match_rejection_before_any_edit")
        val connected = requireNotNull(AgentAccessibilityService.instance)
        repeat(3) {
            val fd = getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
                .executeShellCommand("content call --uri content://org.osnative.agent.research.provider/gui --method gui_read_hierarchy")
            val reply = android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).bufferedReader().use { it.readText() }
            check(reply.contains("\"ok\":true") && reply.contains("\"xml_b64\":")) { "shared_hierarchy_read_failed" }
            check(AgentAccessibilityService.instance === connected) { "shared_read_rebound_accessibility" }
        }
        success(call("gui.set.text", JSONObject().put("expected_package", notes)
            .put("node_handle", title.getString("node_handle")).put("text", "Audit draft")))
        check(find(notes, JSONObject().put("description", "Note title")).single().getString("text") == "Audit draft")
        passed("shared_user_observer_preserves_service_and_native_node_handle")
        passed("literal_fill_via_normal_broker")

        val entries = JSONArray().put(JSONObject().put("node_handle", title.getString("node_handle")).put("text", "Audit batch"))
            .put(JSONObject().put("node_handle", content.getString("node_handle")).put("profile_field", "full_name"))
        val args = JSONObject().put("expected_package", notes).put("entries", entries).put("purpose", "Verify an unsaved Notes form")
        val fields = JSONObject(targetContext.assets.open("everyday_user_world_v1.json").bufferedReader().use { it.readText() })
            .getJSONObject("protected_profile").getJSONArray("fields")
        val expected = (0 until fields.length()).map(fields::getJSONObject).single { it.getString("field_name") == "full_name" }.getString("value")
        val filled = success(call("gui.set.text", args))
        check(filled.getInt("field_count") == 2)
        check(TrustedActionCoordinator.pendingRequests().isEmpty())
        check(!filled.toString().contains(expected))
        check(find(notes, JSONObject().put("description", "Note title")).single().getString("text") == "Audit batch")
        check(find(notes, JSONObject().put("description", "Note content")).single().getString("text") == expected)
        passed("mixed_saved_and_literal_batch_fills_locally_without_confirmation")

        val bad = call("gui.set.text", JSONObject().put("expected_package", didi)
            .put("node_handle", find(notes, JSONObject().put("description", "Note title")).single().getString("node_handle"))
            .put("text", "wrong destination"))
        check(bad.status != "success")
        passed("wrong_package_cannot_receive_text")
        check(call("gui.click", JSONObject().put("expected_package", notes).put("text", "missing_control_xyz")).errorCode == "SELECTOR_NO_MATCH")
        passed("selector_no_match_is_not_stale_ui")
        click(notes, JSONObject().put("text", "Cancel").put("clickable", true))
        passed("notes_draft_cancelled_without_save")
    }

    private fun verifyDidi() {
        open(didi)
        click(didi, JSONObject().put("text", "您想去哪里"))
        eventually { find(didi, JSONObject().put("editable", true)).isNotEmpty() }
        val search = find(didi, JSONObject().put("editable", true)).single()
        success(call("gui.set.text", JSONObject().put("expected_package", didi)
            .put("node_handle", search.getString("node_handle")).put("text", "上海浦东国际机场T2")))
        eventually { find(didi, JSONObject().put("text", "上海浦东国际机场T2").put("clickable", true).put("editable", false)).isNotEmpty() }
        val rows = find(didi, JSONObject().put("text", "上海浦东国际机场T2").put("clickable", true).put("editable", false))
        check(rows.size == 1) { "airport_result_not_unique" }
        passed("didi_result_row_has_clickable_label")
        click(didi, JSONObject().put("text", "上海浦东国际机场T2").put("clickable", true))
        eventually { find(didi, JSONObject().put("editable", true)).isEmpty() }
        // The map paints its endpoint labels on Canvas. Verify the exact
        // destination on the ordinary review dialog, not a hidden App readback.
        eventually { find(didi, JSONObject().put("text", "确认呼叫")).isNotEmpty() }
        click(didi, JSONObject().put("text", "确认呼叫").put("clickable", true))
        eventually { find(didi, JSONObject().put("text", "到: 上海浦东国际机场T2")).isNotEmpty() }
        passed("didi_text_click_selects_result_not_search_input")
        click(didi, JSONObject().put("text", "取消").put("clickable", true))
        passed("ride_review_cancelled_without_order")
    }

    private fun verifyTicketSelectionState() {
        val pkg = "com.dynamicworld.ticketbooking"
        open(pkg)
        val explore = find(pkg, JSONObject().put("resource_id", "nav_explore")).single()
        if (explore.getBoolean("clickable")) click(pkg, JSONObject().put("resource_id", "nav_explore"))
        click(pkg, JSONObject().put("resource_id", "nav_booking_form_HA102"))
        click(pkg, JSONObject().put("resource_id", "btn_continue_traveler_review"))
        fun reveal(id: String): JSONObject {
            repeat(8) {
                val nodes = find(pkg, JSONObject().put("resource_id", id))
                val node = nodes.singleOrNull()
                if (node != null) {
                    val bounds = node.getJSONArray("bounds")
                    val center = (bounds.getInt(1) + bounds.getInt(3)) / 2
                    if (center in 150..2300) return node
                }
                success(call("gui.scroll", JSONObject().put("expected_package", pkg)
                    .put("direction", "down").put("observe_screenshot", false)))
            }
            error("ticket_control_not_visible:$id")
        }
        fun selected(node: JSONObject): Boolean {
            listOf("enabled", "checkable", "checked", "selected").forEach { check(node.has(it)) }
            return node.getBoolean("checked") || node.getBoolean("selected")
        }
        check(selected(reveal("baggage_cabin_bag"))) { "initial_cabin_bag_selection_missing" }
        check(!selected(reveal("draft_seat_window"))) { "window_initially_selected" }
        click(pkg, JSONObject().put("resource_id", "draft_seat_window"))
        check(selected(find(pkg, JSONObject().put("resource_id", "draft_seat_window")).single()))
        check(!selected(find(pkg, JSONObject().put("resource_id", "draft_seat_no_preference")).single()))
        click(pkg, JSONObject().put("resource_id", "draft_seat_no_preference"))
        check(!selected(find(pkg, JSONObject().put("resource_id", "draft_seat_window")).single()))
        check(selected(find(pkg, JSONObject().put("resource_id", "draft_seat_no_preference")).single()))
        passed("ticket_selection_state_round_trip_without_order")
        click(pkg, JSONObject().put("text", "Back to results"))
    }

    private fun open(pkg: String) {
        targetContext.startActivity(requireNotNull(targetContext.packageManager.getLaunchIntentForPackage(pkg))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        eventually { AgentAccessibilityService.instance?.foreground() == pkg }
        SystemClock.sleep(500)
    }
    private fun call(id: String, args: JSONObject): BrokerResult =
        graph.broker.execute(BrokerRequest(session, UUID.randomUUID().toString(), id, args))
    private fun success(result: BrokerResult): JSONObject {
        check(result.status == "success") { "broker_${result.errorCode}:${result.errorMessage}" }
        return requireNotNull(result.data)
    }
    private fun find(pkg: String, selector: JSONObject): List<JSONObject> {
        val found = success(call("gui.find", JSONObject(selector.toString()).put("expected_package", pkg))).getJSONArray("matches")
        return (0 until found.length()).map(found::getJSONObject)
    }
    private fun click(pkg: String, selector: JSONObject) {
        success(call("gui.click", JSONObject(selector.toString()).put("expected_package", pkg).put("observe_screenshot", false)))
        SystemClock.sleep(300)
    }
    private fun passed(name: String) { checks.put(name) }
    private fun eventually(predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        var lastError: Throwable? = null
        do {
            try { if (predicate()) return } catch (error: Throwable) { lastError = error }
            SystemClock.sleep(150)
        } while (SystemClock.elapsedRealtime() < deadline)
        error("device_condition_timeout:${lastError?.message ?: checks.length()}")
    }
}
