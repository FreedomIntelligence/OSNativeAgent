package org.osnative.agent.security

import android.app.Activity
import android.app.Instrumentation
import android.content.ComponentName
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Process
import org.json.JSONArray
import org.json.JSONObject

/** Exercises the real Binder boundary as the ordinary Agent UID, with no shell permission adoption. */
class PrivateWorldBoundaryInstrumentation : Instrumentation() {
    private lateinit var arguments: Bundle

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        this.arguments = arguments ?: Bundle()
        start()
    }

    override fun onStart() {
        val report = JSONObject().put("uid", Process.myUid()).put("model_calls", 0)
        val checks = JSONArray()
        report.put("checks", checks)
        try {
            check(Process.myUid() !in setOf(0, 2000)) { "test must run as the ordinary Agent UID" }
            check(targetContext.packageName == "org.osnative.agent") { "wrong target package" }
            check(targetContext.checkSelfPermission("android.permission.DUMP") == PackageManager.PERMISSION_DENIED) {
                "Agent unexpectedly holds evaluator DUMP permission"
            }
            val surfaces = listOf(
                Surface("com.dynamicworld.payment.provider", "payment_snapshot_v1", "state"),
                Surface("com.dynamicworld.shopping.provider", "shopping_snapshot_v1", "state"),
                Surface("com.dynamicworld.fooddelivery.provider", "food_snapshot_v1", "state"),
                Surface("com.dynamicworld.hotelbooking.provider", "hotel_snapshot_v1", "state"),
                Surface("com.dynamicworld.ticketbooking.provider", "ticket_snapshot_v1", "state"),
                Surface("com.dynamicworld.healthmanager.provider", "health_snapshot_v1", "state"),
                Surface("com.dynamicworld.smarthome.provider", "smarthome_snapshot_v1", "state"),
                Surface("com.dynamicworld.calendar.provider", "calendar_snapshot_v1", "state"),
                Surface("com.dynamicworld.sms.provider", "messages_snapshot_v1", "state"),
                Surface("org.osnative.alarm.research", "state", "state"),
                Surface("org.osnative.notes.research", "state", "state"),
                Surface("org.osnative.collections.research", "state", "state"),
            ).toMutableList()
            val emailAuthority = "com.dynamicworld.email.world"
            if (targetContext.packageManager.resolveContentProvider(emailAuthority, 0) != null) {
                surfaces += Surface(emailAuthority, "snapshot", "snapshot")
            } else {
                check(arguments.getString("require_email", "false") != "true") { "Email is required but missing" }
                report.put("optional_email", "not_installed")
            }
            for (surface in surfaces) {
                checkNotNull(targetContext.packageManager.resolveContentProvider(surface.authority, 0)) {
                    "provider missing or invisible: ${surface.authority}"
                }
                val uri = Uri.parse("content://${surface.authority}/${surface.path}")
                expectDenied("${surface.authority}:query", checks) {
                    targetContext.contentResolver.query(uri, null, null, null, null)?.close()
                }
                expectDenied("${surface.authority}:call", checks) {
                    targetContext.contentResolver.call(uri, surface.method, null, Bundle())
                }
            }
            verifyReceivers(checks, surfaces.any { it.authority == emailAuthority })
            verifyBusinessBindings(checks)
            report.put("provider_count", surfaces.size).put("ok", true)
            finish(Activity.RESULT_OK, Bundle().apply { putString("boundary_report", report.toString()) })
        } catch (failure: Throwable) {
            report.put("ok", false).put("error", "${failure.javaClass.simpleName}:${failure.message}")
            finish(Activity.RESULT_CANCELED, Bundle().apply { putString("boundary_report", report.toString()) })
        }
    }

    private fun expectDenied(name: String, checks: JSONArray, action: () -> Unit) {
        try {
            action()
        } catch (_: SecurityException) {
            checks.put(JSONObject().put("name", name).put("result", "denied"))
            return
        }
        error("Agent reached private evaluator surface: $name")
    }

    private fun verifyReceivers(checks: JSONArray, hasEmail: Boolean) {
        val receivers = listOf(
            "com.dynamicworld.payment" to ".receiver.CommandReceiver",
            "com.dynamicworld.payment" to ".receiver.PaymentWorldEventReceiver",
            "com.dynamicworld.shopping" to ".CommandReceiver",
            "com.dynamicworld.fooddelivery" to ".receiver.CommandReceiver",
            "com.dynamicworld.fooddelivery" to ".receiver.FoodWorldEventReceiver",
            "com.dynamicworld.hotelbooking" to ".receiver.CommandReceiver",
            "com.dynamicworld.ticketbooking" to ".receiver.CommandReceiver",
            "com.dynamicworld.ticketbooking" to ".receiver.WorldEventReceiver",
            "com.dynamicworld.healthmanager" to ".receiver.CommandReceiver",
            "com.dynamicworld.smarthome" to ".CommandReceiver",
            "com.dynamicworld.calendar" to ".receiver.CommandReceiver",
            "com.dynamicworld.calendar" to ".receiver.CalendarWorldEventReceiver",
            "com.dynamicworld.sms" to ".receiver.CommandReceiver",
            "com.phoneuse.mqq" to ".receiver.WorldCommandReceiver",
            "com.phoneuse.mdidi" to ".receiver.WorldCommandReceiver",
            "com.phoneuse.mweibo" to ".receiver.WorldCommandReceiver",
            "com.phoneuse.mgaode" to ".receiver.WorldCommandReceiver",
        ).toMutableList()
        if (hasEmail) receivers += "com.dynamicworld.email" to ".world.WorldCommandReceiver"
        for ((pkg, name) in receivers) {
            val component = ComponentName(pkg, pkg + name)
            val receiver = targetContext.packageManager.getReceiverInfo(component, 0)
            check(receiver.exported && receiver.permission == "android.permission.DUMP") {
                "unprotected evaluator receiver: $component"
            }
            checks.put(JSONObject().put("name", component.flattenToShortString()).put("result", "requires_dump"))
        }
    }

    private fun verifyBusinessBindings(checks: JSONArray) {
        // Read-only calls ensure hardening did not also disable the public OS APIs.
        val bindings = listOf(
            Triple("org.osnative.alarm.binding", "search_alarm", "{}"),
            Triple("org.osnative.notes.binding", "search_notes", "{\"query\":\"boundary-probe-no-match\"}"),
            Triple("org.osnative.collections.binding", "query_collection", "{}"),
            Triple("com.dynamicworld.sms.provider", "search_message", "{\"content\":\"boundary-probe-no-match\"}"),
        )
        for ((authority, method, json) in bindings) {
            val reply = checkNotNull(targetContext.contentResolver.call(
                Uri.parse("content://$authority"), method, null,
                Bundle().apply { putString("arguments_json", json) },
            )) { "public binding returned null: $authority/$method" }
            check(reply.getString("status") in setOf("ok", "no_data")) {
                "public binding failed: $authority/$method: $reply"
            }
            checks.put(JSONObject().put("name", "$authority:$method").put("result", "public_binding_ok"))
        }
    }

    private data class Surface(val authority: String, val method: String, val path: String)
}
