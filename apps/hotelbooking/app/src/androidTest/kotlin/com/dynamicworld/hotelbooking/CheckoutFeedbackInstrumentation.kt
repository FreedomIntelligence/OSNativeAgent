package com.dynamicworld.hotelbooking

import android.app.Instrumentation
import android.content.Intent
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.dynamicworld.designsystem.WorldErrorDialog

/** No model calls or business writes: verify modal visibility and retry lifecycle. */
class CheckoutFeedbackInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val result = Bundle()
        var activity: MainActivity? = null
        try {
            activity = startActivitySync(Intent(targetContext, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            val error = mutableStateOf<String?>(null)
            runOnMainSync {
                activity.setContent {
                    MaterialTheme {
                        Column(Modifier.verticalScroll(rememberScrollState())) {
                            Text("Review booking")
                            Spacer(Modifier.height(4000.dp))
                            Text("Continue to payment")
                        }
                        WorldErrorDialog(error.value, "Booking not created")
                    }
                }
            }
            waitForIdleSync()
            runOnMainSync { error.value = "This room quote expired. Return and refresh the rate." }
            check(awaitText("Booking not created") != null) { "Offscreen form error did not open a dialog" }
            check(awaitText("This room quote expired. Return and refresh the rate.") != null)
            var button = awaitText("OK") ?: error("Missing dismissal")
            while (!button.isClickable) button = button.parent ?: error("Missing clickable dismissal parent")
            check(button.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            waitForIdleSync()
            Thread.sleep(300)
            check(find(uiAutomation.rootInActiveWindow, "Booking not created") == null) { "Dialog did not dismiss" }
            runOnMainSync { error.value = null }
            waitForIdleSync(); Thread.sleep(100)
            runOnMainSync { error.value = "This room quote expired. Return and refresh the rate." }
            check(awaitText("Booking not created") != null) { "Same failure on retry was hidden" }
            result.putString("checkout_feedback", "PASS: offscreen error visible; dismissal; repeated failure")
            finish(-1, result)
        } catch (failure: Throwable) {
            result.putString("checkout_feedback", "FAIL: ${failure.stackTraceToString()}")
            finish(0, result)
        } finally { activity?.let { runOnMainSync { it.finish() } } }
    }
    private fun awaitText(text: String): AccessibilityNodeInfo? {
        repeat(30) { find(uiAutomation.rootInActiveWindow, text)?.let { return it }; Thread.sleep(100) }
        return null
    }
    private fun find(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.text?.toString() == text) return node
        repeat(node.childCount) { find(node.getChild(it), text)?.let { found -> return found } }
        return null
    }
}
