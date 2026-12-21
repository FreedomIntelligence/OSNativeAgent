package com.dynamicworld.fooddelivery.receiver

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import com.dynamicworld.fooddelivery.data.FoodAddressStore
import com.dynamicworld.fooddelivery.data.FoodSavedAddress
import com.dynamicworld.fooddelivery.database.FoodDeliveryDatabase
import com.dynamicworld.fooddelivery.domain.FoodDomainService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Host-evaluator RESET. Food App CRUD is intentionally not a model tool. */
class CommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action !in setOf(ACTION_RESET, ACTION_TIME_ADVANCE)) return
        val pending = goAsync()
        scope.launch {
            try {
                val service = FoodDomainService(
                    context.applicationContext,
                    FoodDeliveryDatabase.getDatabase(context),
                )
                when (action) {
                    ACTION_RESET -> {
                        (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                            ?.cancelAll()
                        context.getSharedPreferences("food_profile", Context.MODE_PRIVATE).edit().clear().apply()
                        val seedJson = decodeOptionalBase64(intent.getStringExtra("seed_b64"))
                            ?: intent.getStringExtra("seed_json")
                        val savedAddresses = decodeSavedAddresses(seedJson)
                        val episode = service.reset(
                            intent.getStringExtra("episode_id").orEmpty(),
                            seedJson,
                        )
                        FoodAddressStore(context.applicationContext).replaceAll(savedAddresses)
                        Log.i(TAG, "Reset completed for $episode")
                    }
                    ACTION_TIME_ADVANCE -> {
                        val target = intent.getLongExtra("scenario_time_ms", 0L)
                        require(target > 0L) { "missing_scenario_time_ms" }
                        val changed = service.advanceScenarioTime(target)
                        Log.i(TAG, "Logical time advanced to $target; orders_changed=$changed")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "$action failed", e)
            } finally {
                pending.finish()
            }
        }
    }

    private fun decodeOptionalBase64(value: String?): String? {
        if (value.isNullOrBlank()) return null
        return runCatching {
            String(Base64.decode(value, Base64.DEFAULT), Charsets.UTF_8)
        }.getOrNull()
    }

    private fun decodeSavedAddresses(seedJson: String?): List<FoodSavedAddress> {
        if (seedJson.isNullOrBlank()) return emptyList()
        val initialState = JSONObject(seedJson).optJSONObject("initialState")
            ?: return emptyList()
        val values = initialState.optJSONArray("savedAddresses") ?: return emptyList()
        val ids = mutableSetOf<String>()
        return (0 until values.length()).map { index ->
            val value = values.getJSONObject(index)
            val id = value.optString("id").trim()
            val label = value.optString("label").trim()
            val address = value.optString("address").trim()
            require(id.isNotBlank() && ids.add(id)) { "saved address id is missing or duplicated" }
            require(label.isNotBlank()) { "saved address label is missing" }
            require(address.isNotBlank()) { "saved address value is missing" }
            FoodSavedAddress(
                id = id,
                label = label,
                address = address,
                notes = value.optString("notes").trim(),
            )
        }
    }

    companion object {
        private const val TAG = "FoodCommandReceiver"
        const val ACTION_RESET = "com.dynamicworld.fooddelivery.RESET"
        const val ACTION_TIME_ADVANCE = "com.dynamicworld.fooddelivery.TIME_ADVANCE"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
