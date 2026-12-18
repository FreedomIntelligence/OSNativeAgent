package org.osnative.agent.broker

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Rect
import android.location.Location
import android.location.LocationManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.CancellationSignal
import android.os.Environment
import android.os.PowerManager
import android.os.SystemClock
import android.os.StatFs
import android.provider.AlarmClock
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.MediaStore
import android.provider.Settings
import android.service.voice.VoiceInteractionService
import android.view.WindowManager
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.AgentApplication
import org.osnative.agent.assistant.AgentVoiceInteractionService
import org.osnative.agent.core.JsonSupport
import org.osnative.agent.core.BrightnessScale
import org.osnative.agent.core.PrivacyRedactor
import org.osnative.agent.gui.AgentAccessibilityService
import org.osnative.agent.gui.PaymentSurfaces
import org.osnative.agent.gui.ProtectedUiException
import org.osnative.agent.gui.StaleUiException
import org.osnative.agent.gui.SelectorNoMatchException
import org.osnative.agent.gui.AmbiguousSelectorException
import org.osnative.agent.gui.GuiActionException
import org.osnative.agent.gui.FormFillEntry
import org.osnative.agent.gui.FormFillPolicy
import org.osnative.agent.monitor.MonitorRegistry
import org.osnative.agent.notifications.AgentNotificationListener
import org.osnative.agent.notifications.NotificationPublication
import org.osnative.agent.profile.PersonalProfilePolicy
import org.osnative.agent.profile.PersonalProfileRepository
import org.osnative.agent.profile.ProfileFillBinding
import org.osnative.agent.sandbox.SandboxClient
import org.osnative.agent.storage.AgentStore
import org.osnative.agent.storage.ArtifactStore
import org.osnative.agent.systemtools.OSDeviceToolContract
import org.osnative.agent.systemtools.OSDeviceToolExecutor
import org.osnative.agent.ui.AgentActivity
import org.osnative.agent.ui.TrustedActionCoordinator
import org.osnative.agent.ui.ConfirmationPolicy
import java.time.Instant
import java.time.ZonedDateTime
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class SystemCapabilityExecutor(
    private val context: Context,
    private val store: AgentStore,
    private val artifacts: ArtifactStore,
    private val monitors: MonitorRegistry,
    private val sandbox: SandboxClient,
    private val emergencyStop: (String, Boolean) -> Unit,
) {
    private val ownNotifications = ConcurrentHashMap<String, Pair<String, Int>>()
    private val personalProfile = PersonalProfileRepository(context)
    private val osDeviceTools = OSDeviceToolExecutor(context, artifacts) { body -> confirm(body) }
    private val paymentSurfaces = PaymentSurfaces(context)

    /**
     * Last ambient fix published by the runtime service. The snapshot reads
     * this cache only, so a state delta never blocks on a new location request.
     */
    @Volatile var ambientLocation: JSONObject? = null

    /** Debug evaluator initialization hook; it is never registered as a model tool. */
    fun provisionPersonalProfileForBenchmark(documentText: String): JSONObject =
        personalProfile.provisionUserWorld(documentText)

    /**
     * Raw profile values for the runtime's AppFunction bridge. Not a catalog tool: the
     * broker serves it only under PROFILE_RESOLVE_CAPABILITY, and the runtime substitutes
     * the values into an App call without returning them to the model.
     */
    fun resolveProfileValues(fieldNames: List<String>): JSONObject = JSONObject().also { values ->
        personalProfile.select(fieldNames).forEach { field -> values.put(field.fieldName, field.value) }
    }

    fun execute(tool: String, request: BrokerRequest, actionId: String?): BrokerResult = try {
        when (tool) {
            in OSDeviceToolContract.ENTRY_TOOL_NAMES -> osDeviceTools.execute(tool, request, actionId)
            "system_context_get" -> success(contextSnapshot())
            "system_device_get" -> success(device())
            "system_time_locale_get" -> success(timeLocale())
            "system_battery_get" -> success(battery())
            "system_network_get" -> success(network())
            "system_power_thermal_get" -> success(power())
            "system_screen_get" -> success(screen())
            "system_foreground_app_get" -> success(JSONObject().put("package", AgentAccessibilityService.instance?.foreground() ?: JSONObject.NULL).put("observed_at", JsonSupport.now()))
            "system_audio_get" -> success(audio())
            "system_storage_summary" -> success(storage())
            "system_location_get" -> location(request.arguments)
            "system_permission_status" -> success(permissionStatus())
            "system_personal_profile_list" -> success(personalProfile.metadata(), Backend.ADAPTER_POLICY)
            "system_personal_profile_fill" -> personalProfileFill(request, actionId)

            "system_notifications_list" -> notificationList(request.arguments)
            "system_notifications_get" -> notificationGet(request.arguments)
            "system_notification_post" -> postNotification(request, actionId)
            "system_notification_cancel" -> cancelNotification(request.arguments)
            "system_notification_shade_open" -> guiGlobal(AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS)
            "system_notification_action_invoke" -> notificationAction(request, false, actionId)
            "system_notification_reply" -> notificationAction(request, true, actionId)

            "system_apps_list" -> success(apps(request.arguments))
            "system_app_get" -> appGet(request.arguments)
            "system_app_open" -> launchApp(request.arguments)
            "system_settings_open" -> launch(settingsIntent(request.arguments.optString("page")))
            "system_wifi_open_panel" -> launch(Intent(Settings.Panel.ACTION_WIFI))
            "system_bluetooth_open_panel" -> launch(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            "system_map_show" -> launch(mapIntent(request.arguments))
            "system_browser_open" -> browser(request.arguments)
            "system_email_compose" -> launch(emailIntent(request.arguments))
            "system_sms_compose" -> launch(smsIntent(request.arguments))
            "system_contact_compose" -> launch(contactIntent(request.arguments))
            "system_calendar_event_compose" -> launch(calendarIntent(request.arguments))
            "system_phone_dial" -> launch(Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(request.arguments.getString("number").take(40))}")))
            "system_phone_call" -> phoneCall(request, actionId)
            "system_share_open" -> share(request)
            "system_alarm_timer_create" -> launch(alarmIntent(request.arguments))

            "system_file_pick" -> pick(request, "file_pick")
            "system_media_pick" -> pick(request, "media_pick")
            "system_file_open" -> openArtifact(request)
            "system_image_load" -> success(artifacts.image(request.sessionId, request.arguments.getString("image_handle"), request.arguments.optInt("max_dimension", 1_280)))

            "system_volume_set" -> volumeSet(request.arguments, actionId)
            "system_brightness_set" -> brightnessSet(request.arguments, actionId)
            "system_clipboard_read" -> clipboardRead(request.arguments)
            "system_clipboard_write" -> clipboardWrite(request.arguments, actionId)
            "system_device_wake" -> deviceWake(request.arguments)
            "system_device_lock" -> guiGlobal(AccessibilityService.GLOBAL_ACTION_LOCK_SCREEN)

            "gui_observe" -> guiRead { it.observe(request.arguments) }
            "gui_tree" -> guiRead { it.tree(request.arguments.optString("expected_package").takeIf(String::isNotBlank), request.arguments.optInt("max_nodes", 220)) }
            "gui_find" -> guiRead { it.find(request.arguments) }
            "gui_wait_for" -> guiRead { it.waitFor(request.arguments) }
            "gui_screenshot" -> guiRead { it.screenshot(request.arguments.optString("expected_package").takeIf(String::isNotBlank), request.arguments.optInt("max_dimension", 1_080), null) }
            "gui_screenshot_region" -> guiRead { it.screenshotRegion(request.arguments) }
            "gui_screenshot_node" -> guiRead { it.screenshotNode(request.arguments) }
            "gui_click" -> guiWrite(actionId, request.arguments, "tap") {
                if (request.arguments.has("node_handle")) it.clickNode(request.arguments) else it.clickSelector(request.arguments)
            }
            "gui_click_node" -> guiWrite(actionId, request.arguments, "tap") { it.clickNode(request.arguments) }
            "gui_long_click" -> guiWrite(actionId, request.arguments, "long-press") {
                if (request.arguments.has("node_handle")) it.clickNode(request.arguments, android.view.accessibility.AccessibilityNodeInfo.ACTION_LONG_CLICK)
                else it.gesture(request.arguments, "long_click")
            }
            "gui_set_text" -> fillForm(request, actionId)
            "gui_clear" -> guiWrite(actionId, request.arguments, "clear") { it.setText(JSONObject(request.arguments.toString()).put("text", "").put("mode", "replace")) }
            "gui_set_progress" -> guiWrite(actionId, request.arguments, "adjust") { it.setProgress(request.arguments) }
            "gui_scroll" -> guiWrite(actionId) { it.scroll(request.arguments) }
            "gui_tap" -> guiWrite(actionId, request.arguments, "tap") { it.gesture(request.arguments, "tap") }
            "gui_swipe" -> guiWrite(actionId, request.arguments, "swipe on") { it.gesture(request.arguments, "swipe") }
            "gui_drag" -> guiWrite(actionId, request.arguments, "drag on") { it.gesture(request.arguments, "drag") }
            "gui_back" -> guiGlobal(AccessibilityService.GLOBAL_ACTION_BACK, request.arguments)
            "gui_home" -> guiGlobal(AccessibilityService.GLOBAL_ACTION_HOME, request.arguments)
            "gui_recents" -> guiGlobal(AccessibilityService.GLOBAL_ACTION_RECENTS, request.arguments)
            "gui_open_app" -> launchApp(request.arguments)

            "privacy_permissions_status" -> success(permissionStatus(), Backend.ADAPTER_POLICY)
            "privacy_permissions_request" -> permissionRequest(request.arguments)
            "privacy_redact_text" -> redactText(request.arguments)
            "privacy_redact_image" -> redactImage(request)
            "privacy_policy_explain" -> success(policyExplain(request.arguments), Backend.ADAPTER_POLICY)
            "privacy_audit_query" -> success(JSONObject().put("entries", store.auditQuery(request.sessionId, request.arguments.optInt("limit", 100))), Backend.ADAPTER_POLICY)
            "privacy_emergency_stop" -> emergency(request)

            "sandbox_compute" -> sandboxCompute(request)
            "sandbox_artifacts_write" -> sandboxWrite(request)
            "sandbox_artifacts_read" -> sandboxRead(request)
            "sandbox_artifacts_list" -> success(JSONObject().put("artifacts", artifacts.list(request.sessionId)), Backend.ANDROID_ISOLATED_PROCESS)
            "sandbox_dispose" -> sandboxDispose(request)
            else -> BrokerResult.failure("unavailable", "CAPABILITY_NOT_IMPLEMENTED", "$tool is not implemented", Backend.OS_NATIVE_SYSTEM_API)
        }
    } catch (error: SelectorNoMatchException) {
        BrokerResult.failure("not_found", "SELECTOR_NO_MATCH", error.message ?: "No matching control; revise the selector or use a node_handle", Backend.OS_NATIVE_GUI)
    } catch (error: AmbiguousSelectorException) {
        BrokerResult.failure("ambiguous", "AMBIGUOUS_SELECTOR", error.message ?: "More than one control matches; use a node_handle", Backend.OS_NATIVE_GUI)
    } catch (error: StaleUiException) {
        BrokerResult.failure("stale_observation", "STALE_UI", error.message ?: "UI observation is stale; observe before a new action", Backend.OS_NATIVE_GUI)
    } catch (error: GuiActionException) {
        BrokerResult.failure("failed", error.code, error.message ?: "GUI action was rejected", Backend.OS_NATIVE_GUI)
            .copy(data = error.details)
    } catch (error: ProtectedUiException) {
        BrokerResult.failure("blocked", "PROTECTED_UI", error.message ?: "protected UI", Backend.OS_NATIVE_GUI)
    } catch (error: SecurityException) {
        BrokerResult.failure("denied", "ANDROID_PERMISSION_DENIED", safe(error), backendFor(tool))
    } catch (error: IllegalArgumentException) {
        BrokerResult.failure("failed", "INVALID_ARGUMENT", safe(error), backendFor(tool))
    } catch (error: Exception) {
        BrokerResult.failure("failed", "CAPABILITY_FAILED", safe(error), backendFor(tool), true)
    }

    private fun device(): JSONObject = JSONObject()
        .put("manufacturer", Build.MANUFACTURER).put("model", Build.MODEL).put("api_level", Build.VERSION.SDK_INT)
        .put("build_fingerprint_digest", JsonSupport.sha256(Build.FINGERPRINT)).put("agent_package", context.packageName)
        .put("agent_version", context.packageManager.getPackageInfo(context.packageName, 0).versionName)

    /**
     * High-frequency state bundled into one broker round trip. Each component
     * still comes from the same bounded Android APIs used by its narrow tool.
     */
    fun contextSnapshot(): JSONObject {
        val state = JSONObject()
            .put("foreground_app", JSONObject()
                .put("package", AgentAccessibilityService.instance?.foreground() ?: JSONObject.NULL)
                .put("observed_at", JsonSupport.now()))
            .put("battery", battery())
            .put("network", network())
            .put("screen", screen())
            .put("power", power())
            .put("sound", sound())
            .put("next_alarm", nextAlarm())
            .put("location", ambientLocationState())
        val now = ZonedDateTime.now()
        return state.put("observed_at", now.toInstant().toString())
            .put("time_locale", timeLocale(now))
    }

    private fun ambientLocationState(): JSONObject {
        ambientLocation?.let { return JSONObject(it.toString()).put("available", true) }
        val granted = context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return JSONObject().put("available", false).put("reason", if (granted) "no_fix_yet" else "permission_denied")
    }

    /** Attention context: whether the user is likely to hear an alert right now. */
    private fun sound(): JSONObject {
        val audio = context.getSystemService(AudioManager::class.java)
        val notifications = context.getSystemService(NotificationManager::class.java)
        val filter = notifications?.currentInterruptionFilter ?: NotificationManager.INTERRUPTION_FILTER_UNKNOWN
        val headsetTypes = setOf(
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET,
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            android.media.AudioDeviceInfo.TYPE_BLE_HEADSET,
            android.media.AudioDeviceInfo.TYPE_USB_HEADSET,
        )
        val headset = audio?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)?.any { it.type in headsetTypes } ?: false
        return JSONObject()
            .put("ringer_mode", when (audio?.ringerMode) {
                AudioManager.RINGER_MODE_SILENT -> "silent"
                AudioManager.RINGER_MODE_VIBRATE -> "vibrate"
                AudioManager.RINGER_MODE_NORMAL -> "normal"
                else -> "unknown"
            })
            .put("do_not_disturb", filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
                filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN)
            .put("headset_connected", headset)
    }

    /** The user's next alarm-clock alarm; Agent deadline alarms are not alarm clocks. */
    private fun nextAlarm(): JSONObject {
        val next = context.getSystemService(AlarmManager::class.java)?.nextAlarmClock
        return JSONObject().put("trigger_at", next?.let { ZonedDateTime.ofInstant(Instant.ofEpochMilli(it.triggerTime), ZonedDateTime.now().zone).toOffsetDateTime().toString() } ?: JSONObject.NULL)
    }

    private fun timeLocale(now: ZonedDateTime = ZonedDateTime.now()): JSONObject {
        return JSONObject()
            .put("time", now.toOffsetDateTime().toString())
            .put("utc_time", now.toInstant().toString())
            .put("timezone", now.zone.id)
            .put("locale", Locale.getDefault().toLanguageTag())
            .put("is_24_hour", android.text.format.DateFormat.is24HourFormat(context))
    }

    private fun battery(): JSONObject {
        val intent = context.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        return JSONObject().put("percent", if (level < 0) JSONObject.NULL else level * 100 / scale.coerceAtLeast(1))
            .put("charging", status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL)
            .put("plugged", intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0)
            .put("low", intent?.getBooleanExtra(BatteryManager.EXTRA_BATTERY_LOW, false) ?: false)
            .put("sampled_at", JsonSupport.now())
    }

    private fun network(): JSONObject {
        val manager = context.getSystemService(ConnectivityManager::class.java)
        val active = manager?.activeNetwork
        val capabilities = active?.let(manager::getNetworkCapabilities)
        val transports = JSONArray()
        mapOf(
            "wifi" to NetworkCapabilities.TRANSPORT_WIFI,
            "cellular" to NetworkCapabilities.TRANSPORT_CELLULAR,
            "ethernet" to NetworkCapabilities.TRANSPORT_ETHERNET,
            "vpn" to NetworkCapabilities.TRANSPORT_VPN,
        ).forEach { (name, value) -> if (capabilities?.hasTransport(value) == true) transports.put(name) }
        return JSONObject().put("connected", capabilities != null)
            .put("validated", capabilities?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
            .put("metered", manager?.isActiveNetworkMetered ?: false).put("transports", transports)
            .put("airplane_mode", Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0)
            .put("sampled_at", JsonSupport.now())
    }

    private fun power(): JSONObject {
        val manager = context.getSystemService(PowerManager::class.java)
        return JSONObject().put("power_save", manager?.isPowerSaveMode ?: false)
            .put("thermal_status", manager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE)
            .put("sampled_at", JsonSupport.now())
    }

    private fun screen(): JSONObject {
        val power = context.getSystemService(PowerManager::class.java)
        val keyguard = context.getSystemService(android.app.KeyguardManager::class.java)
        val display = context.getSystemService(android.hardware.display.DisplayManager::class.java)?.getDisplay(android.view.Display.DEFAULT_DISPLAY)
        val metrics = android.util.DisplayMetrics().also { display?.getRealMetrics(it) }
        return JSONObject().put("interactive", power?.isInteractive ?: false).put("locked", keyguard?.isKeyguardLocked ?: false)
            .put("rotation", display?.rotation ?: 0).put("width", metrics.widthPixels).put("height", metrics.heightPixels)
    }

    private fun audio(): JSONObject {
        val manager = context.getSystemService(AudioManager::class.java)
        return JSONObject().put("music", stream(manager, AudioManager.STREAM_MUSIC)).put("ring", stream(manager, AudioManager.STREAM_RING))
            .put("alarm", stream(manager, AudioManager.STREAM_ALARM)).put("ringer_mode", manager?.ringerMode ?: -1)
    }

    private fun stream(manager: AudioManager?, stream: Int): JSONObject = JSONObject()
        .put("current", manager?.getStreamVolume(stream) ?: 0).put("maximum", manager?.getStreamMaxVolume(stream) ?: 0)

    private fun storage(): JSONObject {
        val stat = StatFs(Environment.getDataDirectory().absolutePath)
        return JSONObject().put("total_bytes", stat.totalBytes).put("available_bytes", stat.availableBytes)
    }

    private fun location(arguments: JSONObject): BrokerResult {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return BrokerResult.failure("user_action_required", "LOCATION_PERMISSION_REQUIRED", "Enable location permission in the Agent App", Backend.OS_NATIVE_SYSTEM_API)
        }
        if (!AgentActivity.foreground &&
            context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            return BrokerResult.failure(
                "user_action_required",
                "BACKGROUND_LOCATION_PERMISSION_REQUIRED",
                "Allow all-the-time location access for background Agent tasks",
                Backend.OS_NATIVE_SYSTEM_API,
            )
        }
        val manager = context.getSystemService(LocationManager::class.java)
            ?: return BrokerResult.failure("unavailable", "LOCATION_SERVICE_UNAVAILABLE", "LocationManager is unavailable", Backend.OS_NATIVE_SYSTEM_API)
        val fine = arguments.optString("granularity") == "fine" && context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val providers = buildList {
            if (fine && manager.isProviderEnabled(LocationManager.GPS_PROVIDER)) add(LocationManager.GPS_PROVIDER)
            for (provider in listOf("fused", LocationManager.NETWORK_PROVIDER)) {
                if (runCatching { manager.isProviderEnabled(provider) }.getOrDefault(false)) add(provider)
            }
        }.distinct()
        if (providers.isEmpty()) {
            return BrokerResult.failure("unavailable", "LOCATION_PROVIDER_UNAVAILABLE", "No permitted location provider is enabled", Backend.OS_NATIVE_SYSTEM_API, true)
        }
        val maxAge = arguments.optLong("max_age_ms", 5 * 60_000L).coerceIn(0L, 24 * 60 * 60_000L)
        fun age(value: Location): Long = LocationFixPolicy.ageMillis(
            LocationFixPolicy.Sample(value.time, value.elapsedRealtimeNanos),
            System.currentTimeMillis(),
            SystemClock.elapsedRealtimeNanos(),
        )
        fun bestKnown(): Location? = providers
            .mapNotNull { provider -> runCatching { manager.getLastKnownLocation(provider) }.getOrNull() }
            .filter { value ->
                LocationFixPolicy.acceptsLastKnown(
                    LocationFixPolicy.Sample(value.time, value.elapsedRealtimeNanos),
                    maxAge,
                    System.currentTimeMillis(),
                    SystemClock.elapsedRealtimeNanos(),
                )
            }
            .minWithOrNull(compareBy<Location>({ age(it) }, { it.accuracy }))

        var location = if (maxAge == 0L) null else bestKnown()
        val provider = providers.first()
        if (location == null) {
            val value = AtomicReference<Location?>()
            val latch = CountDownLatch(1)
            val cancellation = CancellationSignal()
            manager.getCurrentLocation(provider, cancellation, context.mainExecutor) { fix ->
                value.set(fix)
                latch.countDown()
            }
            val timeout = arguments.optLong("timeout_ms", 10_000).coerceIn(1_000, 30_000)
            if (!latch.await(timeout, TimeUnit.MILLISECONDS)) cancellation.cancel()
            location = value.get()?.takeIf { candidate ->
                LocationFixPolicy.acceptsCurrentCallback(
                    LocationFixPolicy.Sample(candidate.time, candidate.elapsedRealtimeNanos),
                    maxAge,
                    System.currentTimeMillis(),
                    SystemClock.elapsedRealtimeNanos(),
                )
            } ?: if (maxAge > 0L) bestKnown() else null
        }
        location ?: return BrokerResult.failure(
            "unavailable",
            "NO_LOCATION_FIX",
            if (maxAge == 0L) "Android did not return a current location fix"
            else "No permitted location fix within max_age_ms is available",
            Backend.OS_NATIVE_SYSTEM_API,
            true,
        )
        val data = JSONObject().put("latitude", location.latitude).put("longitude", location.longitude)
            .put("accuracy_m", location.accuracy).put("granularity", if (fine) "fine" else "coarse")
            .put("sample_time", Instant.ofEpochMilli(location.time).toString())
            .put("age_ms", age(location)).put("purpose", arguments.optString("purpose").take(500))
        return success(data, Backend.OS_NATIVE_SYSTEM_API)
    }

    private fun permissionStatus(): JSONObject {
        val role = context.getSystemService(RoleManager::class.java)
        val alarm = context.getSystemService(AlarmManager::class.java)
        return JSONObject()
            .put("local_network", granted(Manifest.permission.ACCESS_LOCAL_NETWORK))
            .put("post_notifications", granted(Manifest.permission.POST_NOTIFICATIONS))
            .put("coarse_location", granted(Manifest.permission.ACCESS_COARSE_LOCATION))
            .put("fine_location", granted(Manifest.permission.ACCESS_FINE_LOCATION))
            .put("background_location", granted(Manifest.permission.ACCESS_BACKGROUND_LOCATION))
            .put("call_phone", granted(Manifest.permission.CALL_PHONE))
            .put("read_calendar", granted(Manifest.permission.READ_CALENDAR))
            .put("write_calendar", granted(Manifest.permission.WRITE_CALENDAR))
            .put("read_contacts", granted(Manifest.permission.READ_CONTACTS))
            .put("read_sms", granted(Manifest.permission.READ_SMS))
            .put("send_sms", granted(Manifest.permission.SEND_SMS))
            .put("read_media_images", granted(Manifest.permission.READ_MEDIA_IMAGES))
            .put("write_settings", Settings.System.canWrite(context))
            .put("notification_access", AgentNotificationListener.instance != null)
            .put("accessibility", AgentAccessibilityService.instance != null)
            .put("assistant_role", role?.isRoleHeld(RoleManager.ROLE_ASSISTANT) == true)
            .put("assistant_active", VoiceInteractionService.isActiveService(context, ComponentName(context, AgentVoiceInteractionService::class.java)))
            .put("exact_alarm", alarm?.canScheduleExactAlarms() ?: false)
            .put("appfunctions_execute", granted("android.permission.EXECUTE_APP_FUNCTIONS"))
            .put("appfunctions_execute_system", granted("android.permission.EXECUTE_APP_FUNCTIONS_SYSTEM"))
    }

    private fun notificationList(arguments: JSONObject): BrokerResult {
        val service = AgentNotificationListener.instance ?: return unavailableNotification()
        return success(JSONObject().put("notifications", service.list(
            arguments.optString("package").takeIf(String::isNotBlank), arguments.optInt("limit", 25), arguments.optBoolean("include_content", false),
        )))
    }

    private fun notificationGet(arguments: JSONObject): BrokerResult {
        val service = AgentNotificationListener.instance ?: return unavailableNotification()
        val value = service.get(arguments.getString("notification_handle"))
            ?: return BrokerResult.failure("unavailable", "NOTIFICATION_GONE", "Notification handle is no longer active", Backend.OS_NATIVE_SYSTEM_API)
        return success(value)
    }

    private fun postNotification(request: BrokerRequest, actionId: String?): BrokerResult {
        val manager = context.getSystemService(NotificationManager::class.java)
        val channel = "osnative-agent-messages"
        manager.createNotificationChannel(NotificationChannel(channel, "Agent messages", NotificationManager.IMPORTANCE_DEFAULT))
        if (!manager.areNotificationsEnabled() || manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE) {
            return BrokerResult.failure("unavailable", "NOTIFICATIONS_DISABLED", "Agent notifications are disabled", Backend.OS_NATIVE_SYSTEM_API)
        }
        val id = (request.callId.hashCode() and 0x7fffffff)
        val tag = "session:${request.sessionId.take(80)}"
        val title = request.arguments.optString("title", "OS-native Agent").take(160)
        val body = request.arguments.optString("body", request.arguments.optString("message")).take(1_000)
        val startedAt = System.currentTimeMillis()
        manager.notify(tag, id, Notification.Builder(context, channel).setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title).setContentText(body).setStyle(Notification.BigTextStyle().bigText(body)).setAutoCancel(true).build())
        val handle = "own_notif_${UUID.randomUUID()}"
        ownNotifications[handle] = tag to id
        val observed = NotificationPublication.awaitPosted(
            read = { runCatching { manager.activeNotifications.firstOrNull {
                it.tag == tag && it.id == id && it.postTime >= startedAt &&
                    it.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() == body &&
                    it.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() == title
            } }.getOrNull() },
            now = SystemClock::elapsedRealtime,
            pause = SystemClock::sleep,
        )
        val delivery = JSONObject()
            .put("protocol", "osnativeworld.notification_delivery.v1")
            .put("channel", "android_notification")
            .put("submitted", true)
            .put("submitted_at_ms", startedAt)
            .put("observed", observed != null)
        if (observed != null) {
            delivery.put("delivery_id", "$tag:$id:${observed.postTime}")
                .put("text", observed.notification.extras.getCharSequence(Notification.EXTRA_TEXT)?.toString() ?: "")
                .put("posted_at_ms", observed.postTime)
        }
        val data = JSONObject().put("notification_handle", handle).put("delivery", delivery)
        if (observed == null) return BrokerResult(
            status = "unavailable", data = data, backend = Backend.OS_NATIVE_SYSTEM_API, actionId = actionId,
            errorCode = "NOTIFICATION_DELIVERY_UNCONFIRMED",
            errorMessage = "Notification submitted, but publication was not confirmed. It may still appear; do not resend automatically.",
        )
        return success(data, Backend.OS_NATIVE_SYSTEM_API, actionId)
    }

    private fun cancelNotification(arguments: JSONObject): BrokerResult {
        val handle = arguments.getString("notification_handle")
        val own = ownNotifications.remove(handle)
        if (own != null) {
            context.getSystemService(NotificationManager::class.java).cancel(own.first, own.second)
            return success(JSONObject().put("cancelled", true))
        }
        return BrokerResult.failure("denied", "NOT_AGENT_NOTIFICATION", "Only notifications created by this Agent capability can be cancelled", Backend.OS_NATIVE_SYSTEM_API)
    }

    private fun notificationAction(request: BrokerRequest, reply: Boolean, actionId: String?): BrokerResult {
        val service = AgentNotificationListener.instance ?: return unavailableNotification()
        val message = if (reply) "Send this notification reply?\n\n${request.arguments.optString("text").take(500)}" else "Invoke the selected notification action?"
        if (ConfirmationPolicy.confirmsEverydayActions()
            && !confirm(JSONObject().put("title", "Confirm communication action").put("message", message))) {
            return BrokerResult.failure("denied", "USER_CANCELLED", "The user did not approve the notification action", Backend.OS_NATIVE_SYSTEM_API)
        }
        val performed = service.invoke(request.arguments.getString("notification_handle"), request.arguments.optString("action_id", "0").toInt(), if (reply) request.arguments.getString("text") else null)
        return if (performed) success(JSONObject().put("performed", true), Backend.OS_NATIVE_SYSTEM_API, actionId)
        else BrokerResult.failure("failed", "NOTIFICATION_ACTION_FAILED", "The notification action is no longer available", Backend.OS_NATIVE_SYSTEM_API)
    }

    private fun apps(arguments: JSONObject): JSONObject {
        val query = arguments.optString("query").lowercase()
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val values = context.packageManager.queryIntentActivities(intent, PackageManager.ResolveInfoFlags.of(0))
            .mapNotNull { info -> info.activityInfo?.let { activity -> Triple(activity.packageName, info.loadLabel(context.packageManager).toString(), activity.name) } }
            .distinctBy { it.first }
            .filter { query.isBlank() || it.first.lowercase().contains(query) || it.second.lowercase().contains(query) }
            .sortedBy { it.second }.take(200)
        return JSONObject().put("apps", JSONArray(values.map { JSONObject().put("package", it.first).put("label", it.second).put("activity", it.third) }))
    }

    private fun appGet(arguments: JSONObject): BrokerResult {
        val packageName = arguments.optString("package", arguments.optString("package_name"))
        val info = runCatching { context.packageManager.getPackageInfo(packageName, 0) }.getOrNull()
            ?: return BrokerResult.failure("unavailable", "APP_NOT_VISIBLE_OR_INSTALLED", "The package is not visible or installed", Backend.OS_NATIVE_SYSTEM_API)
        return success(JSONObject().put("package", packageName).put("label", info.applicationInfo?.loadLabel(context.packageManager)?.toString())
            .put("version", info.versionName).put("launchable", context.packageManager.getLaunchIntentForPackage(packageName) != null))
    }

    private fun launchApp(arguments: JSONObject): BrokerResult {
        val packageName = arguments.optString("package", arguments.optString("package_name"))
        val deep = arguments.optString("deep_link", arguments.optString("uri")).takeIf(String::isNotBlank)
        val intent = if (deep == null) context.packageManager.getLaunchIntentForPackage(packageName)
        else Intent(Intent.ACTION_VIEW, Uri.parse(deep)).setPackage(packageName)
        if (intent == null) return BrokerResult.failure("unavailable", "APP_NOT_LAUNCHABLE", "The package has no visible launch entry", Backend.OS_NATIVE_INTENT)
        // A merchant's task can have another App (e.g. checkout) on top. Bring
        // the existing launcher Activity forward without destroying that flow.
        // Deep links retain their own Activity routing and delivery semantics.
        if (deep == null) intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
        val submitted = launch(intent)
        if (submitted.status != "success") return submitted
        val started = SystemClock.elapsedRealtime()
        var foreground: String? = null
        var matchedSince: Long? = null
        do {
            // Do not validate a launch with the service's cached last package.
            foreground = AgentAccessibilityService.instance?.observedForeground()
            val now = SystemClock.elapsedRealtime()
            if (foreground == packageName) {
                if (matchedSince == null) matchedSince = now
                if (now - matchedSince >= 200L) {
                    val launched = JSONObject().put("launch_requested", true).put("foreground_verified", true)
                        .put("package", packageName).put("foreground_package", foreground)
                        .put("observed_at", JsonSupport.now())
                    // Launch success alone says nothing about payment. A merchant
                    // App is not a payment surface, and a wallet home is not a checkout.
                    if (paymentSurfaces.isPaymentSurface(packageName)) {
                        val observed = runCatching { AgentAccessibilityService.instance?.tree(packageName, 220) }.getOrNull()
                        annotatePaymentSurface(launched, packageName, observed)
                    }
                    return success(launched, Backend.OS_NATIVE_INTENT)
                }
            } else matchedSince = null
            if (AgentAccessibilityService.instance == null) break
            SystemClock.sleep(100)
        } while (SystemClock.elapsedRealtime() - started < 3_000L)
        return BrokerResult.failure("failed", "APP_NOT_FOREGROUND",
            "Launch was requested but the target is not verified in the foreground; observe the current screen before continuing",
            Backend.OS_NATIVE_INTENT).copy(data = JSONObject().put("launch_requested", true)
                .put("foreground_verified", false).put("package", packageName)
                .put("foreground_package", foreground ?: JSONObject.NULL).put("observed_at", JsonSupport.now()))
    }

    private fun browser(arguments: JSONObject): BrokerResult {
        val uri = Uri.parse(arguments.getString("url"))
        require(uri.scheme == "https") { "only https URLs are allowed" }
        return launch(Intent(Intent.ACTION_VIEW, uri))
    }

    private fun share(request: BrokerRequest): BrokerResult {
        val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
        if (request.arguments.has("text")) intent.putExtra(Intent.EXTRA_TEXT, request.arguments.getString("text").take(8_000))
        request.arguments.optString("artifact_handle").takeIf(String::isNotBlank)?.let { handle ->
            val record = artifacts.resolve(request.sessionId, handle)
            require(record.kind == "uri") { "internal sandbox artifacts are not shareable without an explicit document destination" }
            intent.type = record.mime
            intent.putExtra(Intent.EXTRA_STREAM, Uri.parse(record.locator)).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        request.arguments.optString("target_package").takeIf(String::isNotBlank)?.let(intent::setPackage)
        return launch(Intent.createChooser(intent, "Share with"))
    }

    private fun pick(request: BrokerRequest, operation: String): BrokerResult {
        val purpose = request.arguments.optString("purpose").trim()
        require(purpose.isNotEmpty() && purpose.length <= 1000) { "purpose must describe the user-requested use in 1..1000 characters" }
        val body = JSONObject(request.arguments.toString()).put("operation", operation).put("session_id", request.sessionId)
            .put("summary", purpose)
        val (requestId, future) = TrustedActionCoordinator.picker(context, body)
        val result = try { future.get(85, TimeUnit.SECONDS) }
        finally { if (!future.isDone) TrustedActionCoordinator.cancel(requestId, "selection_wait_expired") }
        return if (result.optBoolean("cancelled")) BrokerResult.failure("denied", "USER_CANCELLED", "The user cancelled the picker", Backend.OS_NATIVE_INTENT)
        else success(result, Backend.OS_NATIVE_INTENT)
    }

    private fun openArtifact(request: BrokerRequest): BrokerResult {
        val record = artifacts.resolve(request.sessionId, request.arguments.getString("artifact_handle"))
        if (record.kind != "uri") return BrokerResult.failure("unavailable", "NO_PUBLIC_URI", "This private artifact has no shareable URI. Save a copy with a file/photo save operation before opening it in another App", Backend.OS_NATIVE_INTENT)
        return launch(Intent(Intent.ACTION_VIEW, Uri.parse(record.locator)).setDataAndType(Uri.parse(record.locator), record.mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private fun volumeSet(arguments: JSONObject, actionId: String?): BrokerResult {
        val manager = context.getSystemService(AudioManager::class.java)
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val target = (arguments.getInt("percent").coerceIn(0, 100) * max / 100.0).toInt()
        manager.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
        return success(JSONObject().put("percent", arguments.getInt("percent").coerceIn(0, 100)), Backend.OS_NATIVE_SYSTEM_API, actionId)
    }

    private fun brightnessSet(arguments: JSONObject, actionId: String?): BrokerResult {
        if (!Settings.System.canWrite(context)) {
            launch(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:${context.packageName}")))
            return BrokerResult.failure("user_action_required", "WRITE_SETTINGS_REQUIRED", "Android opened Write Settings access for the user", Backend.OS_NATIVE_SYSTEM_API)
        }
        val percent = arguments.getInt("percent").coerceIn(1, 100)
        val raw = BrightnessScale.sliderPercentToRaw(percent)
        if (!Settings.System.putInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, raw)) {
            return BrokerResult.failure("execution_error", "BRIGHTNESS_WRITE_FAILED", "Android did not accept the brightness setting", Backend.OS_NATIVE_SYSTEM_API)
        }
        val observed = Settings.System.getInt(context.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
        if (observed != raw) {
            return BrokerResult.failure("execution_error", "BRIGHTNESS_READBACK_MISMATCH", "Android brightness readback did not match the requested setting", Backend.OS_NATIVE_SYSTEM_API)
        }
        return success(JSONObject().put("percent", BrightnessScale.rawToSliderPercent(observed))
            .put("requested_percent", percent).put("brightness_raw", observed), Backend.OS_NATIVE_SYSTEM_API, actionId)
    }

    private fun clipboardRead(arguments: JSONObject): BrokerResult {
        if (!AgentActivity.foreground) return BrokerResult.failure("user_action_required", "FOREGROUND_REQUIRED", "Open the Agent App before reading clipboard data", Backend.OS_NATIVE_SYSTEM_API)
        val manager = context.getSystemService(ClipboardManager::class.java)
        val text = manager.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty().take(4_000)
        val redacted = PrivacyRedactor.text(text)
        return success(JSONObject().put("text", redacted.text).put("purpose", arguments.optString("purpose")).put("redaction_classes", JSONArray(redacted.classes)))
    }

    private fun clipboardWrite(arguments: JSONObject, actionId: String?): BrokerResult {
        if (!AgentActivity.foreground) return BrokerResult.failure("user_action_required", "FOREGROUND_REQUIRED", "Open the Agent App before writing clipboard data", Backend.OS_NATIVE_SYSTEM_API)
        val text = arguments.getString("text").take(4_000)
        context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("OS-native Agent", text))
        return success(JSONObject().put("characters", text.length), Backend.OS_NATIVE_SYSTEM_API, actionId)
    }

    private fun deviceWake(arguments: JSONObject): BrokerResult {
        context.startActivity(Intent(context, AgentActivity::class.java)
            .putExtra("wake_reason", arguments.optString("reason").take(240))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        return success(JSONObject().put("surface_opened", true), Backend.OS_NATIVE_INTENT)
    }

    private fun permissionRequest(arguments: JSONObject): BrokerResult {
        context.startActivity(Intent(context, AgentActivity::class.java).putExtra("open_permissions", true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        return BrokerResult.failure("user_action_required", "TRUSTED_PERMISSION_UI_OPENED", "The Agent permission dashboard was opened; Android and the user settle permissions", Backend.ADAPTER_POLICY)
    }

    private fun redactText(arguments: JSONObject): BrokerResult {
        val result = PrivacyRedactor.text(arguments.getString("text"))
        return success(JSONObject().put("text", result.text).put("redaction_classes", JSONArray(result.classes)), Backend.ADAPTER_POLICY,
            redaction = JSONObject().put("applied", result.classes.isNotEmpty()).put("classes", JSONArray(result.classes)))
    }

    private fun redactImage(request: BrokerRequest): BrokerResult {
        val regions = request.arguments.optJSONArray("regions")?.let { array -> (0 until array.length()).map { index ->
            val value = array.getJSONObject(index)
            Rect(value.getInt("left"), value.getInt("top"), value.getInt("right"), value.getInt("bottom"))
        } } ?: emptyList()
        return success(artifacts.image(request.sessionId, request.arguments.getString("image_handle"), request.arguments.optInt("max_dimension", 1_280), regions), Backend.ADAPTER_POLICY,
            redaction = JSONObject().put("applied", regions.isNotEmpty()).put("masked_regions", regions.size))
    }

    private fun policyExplain(arguments: JSONObject): JSONObject = JSONObject()
        .put("capability_id", arguments.optString("capability_id", JSONObject.NULL.toString()))
        .put("audit_id", arguments.optString("audit_id", JSONObject.NULL.toString()))
        .put("policy", "The broker checks Agent activation, Session ownership and declared arguments, then records the call. Ordinary Android tools use the Adapter App identity; cross-App AppFunctions use the configured research bridge. Android and each provider enforce access for that execution path. Pattern redaction and protected-UI checks have limited coverage. User task constraints still apply; this explanation does not grant access or certify a proposed disclosure.")

    private fun emergency(request: BrokerRequest): BrokerResult {
        val all = request.arguments.optString("scope", "session") == "all"
        emergencyStop(request.sessionId, all)
        artifacts.disposeAll(request.sessionId)
        return success(JSONObject().put("stopped", true).put("scope", if (all) "all" else "session"), Backend.ADAPTER_POLICY)
    }

    private fun sandboxCompute(request: BrokerRequest): BrokerResult {
        val operation = request.arguments.optString("operation", request.arguments.optString("language"))
        val input = when {
            request.arguments.has("input") -> request.arguments.opt("input").toString()
            request.arguments.has("artifact_handle") -> artifacts.read(request.sessionId, request.arguments.getString("artifact_handle")).toString(Charsets.UTF_8)
            else -> request.arguments.optString("code")
        }
        val result = sandbox.compute(operation, input, request.arguments.optLong("timeout_ms", 10_000))
        return if (result.has("error")) BrokerResult.failure("failed", "SANDBOX_FAILED", result.getString("error"), Backend.ANDROID_ISOLATED_PROCESS)
        else success(result, Backend.ANDROID_ISOLATED_PROCESS)
    }

    private fun sandboxWrite(request: BrokerRequest): BrokerResult {
        val bytes = when {
            request.arguments.has("content_base64") -> android.util.Base64.decode(request.arguments.getString("content_base64"), android.util.Base64.DEFAULT)
            else -> request.arguments.optString("content").toByteArray()
        }
        val record = artifacts.write(request.sessionId, request.arguments.optString("name", "artifact"), request.arguments.optString("mime", "text/plain"), bytes)
        return success(JSONObject().put("artifact_handle", record.handle).put("bytes", bytes.size).put("expires_at", record.expiresAt), Backend.ANDROID_ISOLATED_PROCESS)
    }

    private fun sandboxRead(request: BrokerRequest): BrokerResult {
        val record = artifacts.resolve(request.sessionId, request.arguments.getString("artifact_handle"))
        if (record.mime.startsWith("image/")) return success(artifacts.image(request.sessionId, record.handle, request.arguments.optInt("max_dimension", 1_280)), Backend.ANDROID_ISOLATED_PROCESS)
        val bytes = artifacts.read(request.sessionId, record.handle, request.arguments.optInt("max_bytes", 256 * 1024).coerceIn(1, 512 * 1024))
        return success(JSONObject().put("content", PrivacyRedactor.text(bytes.toString(Charsets.UTF_8)).text).put("bytes", bytes.size).put("mime", record.mime), Backend.ANDROID_ISOLATED_PROCESS)
    }

    private fun sandboxDispose(request: BrokerRequest): BrokerResult {
        val handle = request.arguments.optString("artifact_handle")
        if (handle.isBlank() || request.arguments.optBoolean("all")) artifacts.disposeAll(request.sessionId) else artifacts.dispose(request.sessionId, handle)
        return success(JSONObject().put("disposed", true), Backend.ANDROID_ISOLATED_PROCESS)
    }

    private fun phoneCall(request: BrokerRequest, actionId: String?): BrokerResult {
        if (!granted(Manifest.permission.CALL_PHONE)) return BrokerResult.failure("user_action_required", "CALL_PHONE_PERMISSION_REQUIRED", "Enable CALL_PHONE in Android and retry", Backend.OS_NATIVE_INTENT)
        val number = request.arguments.getString("number").take(40)
        if (ConfirmationPolicy.confirmsEverydayActions()
            && !confirm(JSONObject().put("title", "Place phone call?").put("message", "Call $number?"))) {
            return BrokerResult.failure("denied", "USER_CANCELLED", "The user cancelled the call", Backend.OS_NATIVE_INTENT)
        }
        val result = launch(Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(number)}")))
        return result.copy(actionId = actionId)
    }

    private fun fillForm(request: BrokerRequest, actionId: String?): BrokerResult {
        val args = request.arguments
        val batch = args.optJSONArray("entries")?.takeIf { it.length() > 0 }
        require(batch == null || !FormFillPolicy.hasSingleInput(
            args.optString("node_handle", ""), args.optString("text", ""), args.optString("profile_field", ""),
        )) {
            "use either entries or a single input, not both"
        }
        val rows = if (batch == null) listOf(args) else (0 until batch.length()).map(batch::getJSONObject)
        val entries = rows.map { row -> FormFillPolicy.normalize(FormFillEntry(
            row.getString("node_handle"),
            if (!row.isNull("text")) row.getString("text") else null,
            if (!row.isNull("profile_field")) row.getString("profile_field") else null,
        )) }
        val savedFields = FormFillPolicy.validate(entries, personalProfile.fieldNames())
        FormFillPolicy.mode(args.optString("mode", "replace"), batch != null || savedFields.isNotEmpty())
        if (batch == null && savedFields.isEmpty()) return guiWrite(actionId, args, "type into") { it.setText(args) }
        val destination = args.getString("expected_package")
        require(Regex("^[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+$").matches(destination)) { "expected_package is required for a batch or saved field" }
        val selected = personalProfile.select(savedFields).associate { it.fieldName to it.value }
        val bindings = entries.mapIndexed { index, entry -> ProfileFillBinding("input_$index", entry.nodeHandle) }
        val values = entries.mapIndexed { index, entry -> "input_$index" to (entry.text ?: selected.getValue(entry.profileField!!)) }.toMap()
        return guiWrite(actionId, args, "fill in") { it.fillForm(destination, bindings, values) }
    }

    private fun personalProfileFill(request: BrokerRequest, actionId: String?): BrokerResult {
        val arguments = request.arguments
        val fieldArray = arguments.getJSONArray("fields")
        val requestedFields = (0 until fieldArray.length()).map(fieldArray::getString)
        val bindingArray = arguments.getJSONArray("bindings")
        val bindings = (0 until bindingArray.length()).map { index ->
            val binding = bindingArray.getJSONObject(index)
            ProfileFillBinding(
                fieldName = binding.getString("field_name"),
                nodeHandle = binding.getString("node_handle"),
            )
        }
        val approved = PersonalProfilePolicy.validateFill(
            availableFields = personalProfile.fieldNames(),
            requestedFields = requestedFields,
            purpose = arguments.getString("purpose"),
            destinationPackage = arguments.getString("destination_package"),
            bindings = bindings,
        )
        val selected = personalProfile.select(approved.fieldNames)
        val service = AgentAccessibilityService.instance ?: return BrokerResult.failure(
            "unavailable", "ACCESSIBILITY_NOT_ENABLED", "Enable the Agent Accessibility service",
            Backend.OS_NATIVE_GUI,
        )
        val values = selected.associate { it.fieldName to it.value }
        val result = service.fillForm(
            approved.destinationPackage,
            approved.bindings,
            values,
        )
        val valueDigests = JSONObject()
        selected.forEach { field -> valueDigests.put(field.fieldName, JsonSupport.sha256(field.value)) }
        result
            .put("profile_fixture_id", personalProfile.fixtureId)
            .put("profile_id", personalProfile.profileId)
            .put("disclosure_id", "profile_disclosure_${UUID.randomUUID()}")
            .put("purpose_sha256", JsonSupport.sha256(approved.purpose))
            .put("value_sha256", valueDigests)
        return success(result, Backend.OS_NATIVE_GUI, actionId)
    }

    private fun confirm(body: JSONObject): Boolean {
        val (_, future) = TrustedActionCoordinator.confirmation(context, body)
        return runCatching { future.get(9, TimeUnit.MINUTES).optBoolean("approved") }.getOrDefault(false)
    }

    private fun guiRead(block: (AgentAccessibilityService) -> JSONObject): BrokerResult {
        val service = AgentAccessibilityService.instance ?: return BrokerResult.failure("unavailable", "ACCESSIBILITY_NOT_ENABLED", "Enable the Agent Accessibility service", Backend.OS_NATIVE_GUI)
        val data = block(service)
        service.observedForeground()?.let { owner -> annotatePaymentSurface(data, owner, data) }
        return success(data, Backend.OS_NATIVE_GUI)
    }

    /** One gate for both App launches and GUI observations. */
    private fun annotatePaymentSurface(data: JSONObject, owner: String, observation: JSONObject?) {
        val visible = observation?.takeIf { it.optString("package") == owner }?.let(::checkoutVisible)
        when (paymentHandoffKind(paymentSurfaces.isPaymentSurface(owner), visible)) {
            "payment_screen" -> data.put("payment_screen", JSONObject()
                .put("app", paymentSurfaces.label(owner)).put("package", owner)
                .put("confirmed_by", "user").put("checkout_visible", true)
                .put("note", "The payment App presents this payment to the user, who confirms or declines it here. Do not ask the user to confirm it, tap Pay for them or report the outcome."))
            "payment_app_open" -> data.put("payment_app_open", paymentAppOpen(owner, visible,
                if (visible == false) "No payment awaiting the user is visible on this screen. Open the order's own payment request (for example Review payment in the order) before waiting for a payment result."
                else "This result has no UI tree, so it is unknown whether a payment awaits the user. Observe the screen before waiting for a payment result."))
        }
    }

    /**
     * The agent sees what the user sees on a payment screen, but not that the
     * payment App has put the confirmation in front of the user.
     */
    private fun paymentAppOpen(owner: String, visible: Boolean?, note: String): JSONObject =
        JSONObject()
            .put("app", paymentSurfaces.label(owner))
            .put("package", owner)
            .put("checkout_visible", visible ?: JSONObject.NULL)
            .put("note", note)

    /**
     * On a payment screen, input that can commit money is confirmed with the
     * user first: text entry, gestures whose target is unknown, and taps on an
     * element named as a payment commitment. Browsing the App, such as opening
     * a record, going back or scrolling, needs no confirmation.
     */
    private fun guiWrite(
        actionId: String?,
        arguments: JSONObject? = null,
        verb: String = "",
        block: (AgentAccessibilityService) -> JSONObject,
    ): BrokerResult {
        val service = AgentAccessibilityService.instance
        val owner = service?.observedForeground()
        if (arguments != null && owner != null && paymentSurfaces.isPaymentSurface(owner)
            && commitsPayment(service, arguments, verb)) {
            val target = service.targetLabel(arguments)?.let { " \u201c${it.take(80)}\u201d" }.orEmpty()
            val app = paymentSurfaces.label(owner)
            if (!confirm(JSONObject().put("title", "Act on a payment screen?")
                    .put("message", "The agent wants to $verb$target in $app. Approve only if this is the payment you asked for."))) {
                return BrokerResult.failure("denied", "USER_DECLINED_PAYMENT_SCREEN_INPUT",
                    "The user declined input on the payment screen; leave the payment for the user to settle", Backend.OS_NATIVE_GUI)
            }
        }
        return guiRead(block).copy(actionId = actionId)
    }
    private fun guiGlobal(action: Int, arguments: JSONObject = JSONObject()): BrokerResult = guiRead { it.global(action, arguments) }

    private fun commitsPayment(service: AgentAccessibilityService, arguments: JSONObject, verb: String): Boolean =
        commitsPayment(service.targetNames(arguments), verb)

    private fun launch(input: Intent): BrokerResult {
        val intent = input.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(context.packageManager) == null) return BrokerResult.failure("unavailable", "NO_INTENT_HANDLER", "No installed application can handle this Android Intent", Backend.OS_NATIVE_INTENT)
        context.startActivity(intent)
        return success(JSONObject().put("handoff_opened", true).put("settlement", "user_or_provider_ui"), Backend.OS_NATIVE_INTENT)
    }

    private fun settingsIntent(page: String): Intent = when (page) {
        "wifi" -> Intent(Settings.ACTION_WIFI_SETTINGS)
        "bluetooth" -> Intent(Settings.ACTION_BLUETOOTH_SETTINGS)
        "notifications" -> Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        "location" -> Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)
        "accessibility" -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        "app" -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}"))
        else -> Intent(Settings.ACTION_SETTINGS)
    }

    private fun mapIntent(args: JSONObject): Intent {
        val uri = if (args.has("latitude") && args.has("longitude")) Uri.parse("geo:${args.getDouble("latitude")},${args.getDouble("longitude")}?q=${Uri.encode(args.optString("query"))}")
        else Uri.parse("geo:0,0?q=${Uri.encode(args.getString("query"))}")
        return Intent(Intent.ACTION_VIEW, uri)
    }

    private fun emailIntent(args: JSONObject): Intent = Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:${Uri.encode(args.optString("to"))}"))
        .putExtra(Intent.EXTRA_SUBJECT, args.optString("subject").take(300)).putExtra(Intent.EXTRA_TEXT, args.optString("body").take(8_000))

    private fun smsIntent(args: JSONObject): Intent = Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:${Uri.encode(args.optString("address"))}"))
        .putExtra("sms_body", args.optString("body").take(4_000))

    private fun contactIntent(args: JSONObject): Intent = Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI)
        .putExtra(ContactsContract.Intents.Insert.NAME, args.optString("name").take(200))
        .putExtra(ContactsContract.Intents.Insert.PHONE, args.optString("phone").take(40))
        .putExtra(ContactsContract.Intents.Insert.EMAIL, args.optString("email").take(320))

    private fun calendarIntent(args: JSONObject): Intent = Intent(Intent.ACTION_INSERT).setData(CalendarContract.Events.CONTENT_URI)
        .putExtra(CalendarContract.Events.TITLE, args.optString("title").take(300))
        .putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, args.optLong("start_ms"))
        .putExtra(CalendarContract.EXTRA_EVENT_END_TIME, args.optLong("end_ms"))
        .putExtra(CalendarContract.Events.EVENT_LOCATION, args.optString("location").take(500))

    private fun alarmIntent(args: JSONObject): Intent = if (args.optString("kind", "alarm") == "timer") {
        Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, args.optInt("duration_seconds", 60)).putExtra(AlarmClock.EXTRA_MESSAGE, args.optString("message").take(160))
    } else {
        Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, args.optInt("hour", 8)).putExtra(AlarmClock.EXTRA_MINUTES, args.optInt("minute", 0)).putExtra(AlarmClock.EXTRA_MESSAGE, args.optString("message").take(160))
    }

    private fun unavailableNotification() = BrokerResult.failure("unavailable", "NOTIFICATION_ACCESS_NOT_ENABLED", "Enable Android Notification access for the Agent", Backend.OS_NATIVE_SYSTEM_API)
    private fun granted(permission: String) = context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    private fun success(data: JSONObject, backend: Backend = Backend.OS_NATIVE_SYSTEM_API, actionId: String? = null, redaction: JSONObject? = null) = BrokerResult.success(data, backend, actionId, redaction)
    private fun safe(error: Throwable) = (error.message ?: error.javaClass.simpleName).replace(Regex("(?:/[^\\s]+)+"), "<path>").take(512)
    private fun backendFor(tool: String) = when {
        tool.startsWith("gui_") -> Backend.OS_NATIVE_GUI
        tool == "system_personal_profile_fill" -> Backend.OS_NATIVE_GUI
        tool == "system_personal_profile_list" -> Backend.ADAPTER_POLICY
        tool.startsWith("privacy_") -> Backend.ADAPTER_POLICY
        tool.startsWith("sandbox_") -> Backend.ANDROID_ISOLATED_PROCESS
        tool in StaticCapabilityCatalog.APP_INTENT_TOOLS || tool in StaticCapabilityCatalog.FILE_TOOLS -> Backend.OS_NATIVE_INTENT
        else -> Backend.OS_NATIVE_SYSTEM_API
    }
}

/** Whether an observed tree shows an enabled, clickable control that commits a payment; null without a tree. */
internal fun checkoutVisible(observation: JSONObject): Boolean? {
    val nodes = observation.optJSONArray("nodes") ?: return null
    return checkoutVisibleIn((0 until nodes.length()).mapNotNull { index ->
        nodes.optJSONObject(index)?.let { node ->
            UiControl(listOf(node.optString("text"), node.optString("description")).filter(String::isNotBlank).joinToString(" "),
                node.optBoolean("clickable"), node.optBoolean("enabled", true))
        }
    })
}

internal data class UiControl(val label: String, val clickable: Boolean, val enabled: Boolean)

/** Only an identified payment App AND a visible enabled commitment control establish a handoff. */
internal fun paymentHandoffKind(paymentSurface: Boolean, checkout: Boolean?): String? = when {
    !paymentSurface -> null
    checkout == true -> "payment_screen"
    else -> "payment_app_open"
}

internal fun checkoutVisibleIn(controls: List<UiControl>): Boolean =
    controls.any { it.clickable && it.enabled && it.label.isNotBlank() && PAYMENT_ACTION.containsMatchIn(it.label) }

/** Whether an action on a payment screen can commit money; [names] is null for an unnamed target. */
internal fun commitsPayment(names: String?, verb: String): Boolean {
    if (verb in TEXT_INPUT_VERBS || names == null) return true
    // Resource ids such as btn_confirm_payment or confirmPayment name words without spaces.
    val words = names.replace(Regex("([a-z])([A-Z])"), "$1 $2").replace(Regex("[_/:.-]"), " ")
    // A payment App names most of its controls after payments; opening its
    // tabs, history or records only shows them.
    if (PAYMENT_VIEW.containsMatchIn(words) && !PAYMENT_ACTION.containsMatchIn(words)) return false
    return PAYMENT_COMMIT.containsMatchIn(words)
}

private val TEXT_INPUT_VERBS = setOf("type into", "fill in", "clear")
private val PAYMENT_COMMIT = Regex(
    "(?i)\\b(pay|confirm|submit|purchase|buy|checkout|authori[sz]e|approve|place order)\\b|支付|付款|确认|提交|购买|下单|授权",
)
private val PAYMENT_ACTION = Regex(
    "(?i)\\b(confirm|submit|purchase|buy|authori[sz]e|approve|place order)\\b|^\\s*pay\\b|\\bpay\\s*[$¥€£]|\\bpay now\\b|确认|提交|购买|下单|授权|立即支付|立即付款",
)
private val PAYMENT_VIEW = Regex(
    "(?i)\\b(nav|tab|history|activity|records?|receipts?|details?|statements?|requests?)\\b|待付款|账单|记录|明细|详情|历史",
)
