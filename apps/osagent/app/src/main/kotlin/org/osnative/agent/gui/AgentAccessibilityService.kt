package org.osnative.agent.gui

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import org.osnative.agent.profile.PersonalProfileProtection
import org.osnative.agent.AgentApplication
import org.osnative.agent.core.JsonSupport
import org.osnative.agent.core.PrivacyRedactor
import org.osnative.agent.profile.ProfileFillBinding
import org.osnative.agent.runtime.RuntimeClientService
import java.io.ByteArrayOutputStream
import java.util.ArrayDeque
import java.util.LinkedHashMap
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * Android is the authority for GUI observations and actions. Node handles contain no
 * AccessibilityNodeInfo and have no wall-clock lease: an action resolves the semantic
 * locator against a fresh tree and rejects it if the package or node no longer matches.
 */
class AgentAccessibilityService : AccessibilityService() {
    private data class NodeLocator(
        val handle: String,
        val packageName: String,
        val windowId: Int,
        val uniqueId: String?,
        val anonymousAnchor: String,
        val path: String,
        val resourceId: String,
        val text: String,
        val description: String,
        val className: String,
        val role: String,
        val bounds: Rect,
        val clickable: Boolean,
        val editable: Boolean,
        val scrollable: Boolean,
        val enabled: Boolean,
        val checkable: Boolean,
        val checked: Boolean,
        val selected: Boolean,
        val scrollDirections: List<String>,
    )

    private data class Snapshot(
        val packageName: String,
        val observedAt: String,
        val nodes: List<NodeLocator>,
        val truncated: Boolean,
    )

    private data class LiveNode(val node: AccessibilityNodeInfo, val path: String, val score: Int)

    private val handles = LinkedHashMap<String, NodeLocator>(MAX_SAVED_HANDLES, 0.75f, true)
    private val nextHandle = AtomicLong(0)
    private val observationHandles = ObservationHandles<NodeLocator> { "node_${nextHandle.incrementAndGet()}" }
    private val screenshotExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var foregroundPackage: String? = null

    // Tree identity supports history dedup; each current tree remains self-contained.
    // Identical screenshots can elide their separate image attachment.
    private val dedupLock = Any()
    private var lastTreeHash: String? = null
    private var lastScreenshotHash: String? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        graph().onCapabilitiesChanged()
    }

    override fun onDestroy() {
        synchronized(this) { handles.clear() }
        if (instance === this) instance = null
        screenshotExecutor.shutdownNow()
        graph().onCapabilitiesChanged()
        super.onDestroy()
    }

    override fun onInterrupt() = Unit

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val windowEvent = event ?: return
        if (windowEvent.eventType !in setOf(AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED, AccessibilityEvent.TYPE_WINDOWS_CHANGED)) return
        val packageName = (rootInActiveWindow?.packageName ?: windowEvent.packageName)?.toString()?.takeIf(String::isNotBlank) ?: return
        if (packageName != foregroundPackage) {
            foregroundPackage = packageName
            val observation = JSONObject().put("package", packageName).put("observed_at", JsonSupport.now())
            RuntimeClientService.instance?.publishStateChange(
                "foreground_app_changed",
                setOf("foreground_app"),
                overrides = JSONObject().put("foreground_app", observation),
            )
            graph().monitors.onEvent(
                "foreground_app",
                "package_changed",
                packageName,
                JSONObject().put("package", packageName),
                "foreground:$packageName",
            )
        }
    }

    fun foreground(): String? = rootInActiveWindow?.packageName?.toString() ?: foregroundPackage

    /** The visible label of the element an action names, as the user would read it. */
    fun targetLabel(arguments: JSONObject): String? {
        val handle = arguments.optString("node_handle").takeIf(String::isNotBlank) ?: return null
        val locator = synchronized(this) { handles[handle] } ?: return null
        return listOf(locator.text, locator.description).firstOrNull(String::isNotBlank)
            ?: locator.resourceId.substringAfterLast('/').takeIf(String::isNotBlank)
    }

    /**
     * Every name the action's target is known by: an observed node's text,
     * description and resource id, or the selector fields naming it. Null when
     * the action names no element, such as a tap at coordinates.
     */
    fun targetNames(arguments: JSONObject): String? {
        val handle = arguments.optString("node_handle").takeIf(String::isNotBlank)
        if (handle != null) {
            val locator = synchronized(this) { handles[handle] } ?: return null
            return listOf(locator.text, locator.description, locator.resourceId).joinToString(" ")
        }
        val selector = listOf("text", "text_contains", "description", "resource_id")
            .mapNotNull { key -> arguments.optString(key).takeIf(String::isNotBlank) }
        return selector.joinToString(" ").takeIf(String::isNotBlank)
    }

    /** A current read, without the last-window cache used for context deltas. */
    fun observedForeground(): String? = rootInActiveWindow?.packageName?.toString()?.takeIf(String::isNotBlank)

    @Synchronized
    fun tree(expectedPackage: String?, maxNodes: Int): JSONObject =
        dedupTree(snapshotJson(buildSnapshot(maxNodes.coerceIn(1, MAX_TREE_NODES)), expectedPackage))

    @Synchronized
    fun find(arguments: JSONObject): JSONObject {
        val snapshot = buildSnapshot(arguments.optInt("max_nodes", DEFAULT_TREE_NODES).coerceIn(1, MAX_TREE_NODES))
        requireExpected(arguments.nonBlank("expected_package"), snapshot.packageName)
        val matches = snapshot.nodes.filter { matches(it, arguments) }
        return JSONObject()
            .put("package", snapshot.packageName)
            .put("observed_at", snapshot.observedAt)
            .put("matches", JSONArray(matches.map(::nodeJson)))
            .put("match_count", matches.size)
            .put("content_trust", CONTENT_TRUST)
    }

    fun observe(arguments: JSONObject): JSONObject {
        val expectedPackage = arguments.nonBlank("expected_package")
        val result = JSONObject()
        if (arguments.optBoolean("include_tree", true)) {
            merge(result, tree(expectedPackage, arguments.optInt("max_nodes", DEFAULT_TREE_NODES)))
        } else {
            val current = currentPackage()
            requireExpected(expectedPackage, current)
            result.put("package", current).put("observed_at", JsonSupport.now())
        }

        val screenshotMode = arguments.optString("screenshot", "auto").lowercase(Locale.ROOT)
        if (screenshotMode !in setOf("never", "none", "false", "off")) {
            try {
                merge(result, screenshot(expectedPackage, arguments.optInt("max_dimension", DEFAULT_IMAGE_DIMENSION), null))
                result.put("screenshot_available", true)
            } catch (error: Exception) {
                if (screenshotMode in setOf("always", "required")) throw error
                result.put("screenshot_available", false)
                    .put("screenshot_error", safeMessage(error))
            }
        }
        return result
    }

    fun waitFor(arguments: JSONObject): JSONObject {
        val timeoutMs = arguments.optLong("timeout_ms", 5_000L).coerceIn(0L, 15_000L)
        val intervalMs = arguments.optLong("poll_interval_ms", 250L).coerceIn(100L, 1_000L)
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        do {
            val found = find(arguments)
            if (found.optInt("match_count") > 0) return found.put("matched", true)
            if (SystemClock.elapsedRealtime() >= deadline) return found.put("matched", false)
            SystemClock.sleep(intervalMs)
        } while (true)
    }

    @Synchronized
    fun clickNode(arguments: JSONObject, action: Int = AccessibilityNodeInfo.ACTION_CLICK): JSONObject =
        withFreshNode(arguments) { node ->
            guardNode(node)
            var target = node
            var depth = 0
            fun supportsAction(candidate: AccessibilityNodeInfo): Boolean =
                if (action == AccessibilityNodeInfo.ACTION_LONG_CLICK) candidate.isLongClickable else candidate.isClickable
            while (!supportsAction(target) && depth++ < 8) {
                val parent = target.parent ?: break
                if (parent.packageName?.toString() != node.packageName?.toString()) break
                target = parent
            }
            guardNode(target)
            require(supportsAction(target)) { "neither this node nor its containing control supports the requested action" }
            if (!target.isEnabled) throw GuiActionException(
                "TARGET_DISABLED",
                "This control is disabled. Screens usually enable it once required input is complete and valid; read the text near it and check the rest of the form, including parts below the visible area.",
                JSONObject().put("nearby_text", JSONArray(nearbyText(target))),
            )
            require(target.performAction(action)) { "node does not support the requested action" }
            postAction(if (action == AccessibilityNodeInfo.ACTION_LONG_CLICK) "long_click" else "click", arguments)
        }

    /** Visible text on the screen close to a control, nearest first, such as a validation message. */
    private fun nearbyText(target: AccessibilityNodeInfo, limit: Int = 6): List<String> {
        val root = rootInActiveWindow ?: return emptyList()
        val anchor = Rect().also(target::getBoundsInScreen)
        val own = target.text?.toString().orEmpty()
        val found = mutableListOf<Pair<Int, String>>()
        val queue = ArrayDeque(listOf(root))
        var visited = 0
        while (queue.isNotEmpty() && visited++ < 600) {
            val node = queue.removeFirst()
            for (index in 0 until node.childCount) node.getChild(index)?.let(queue::addLast)
            val text = (node.text ?: node.contentDescription)?.toString()?.trim().orEmpty()
            if (text.isEmpty() || text == own || !node.isVisibleToUser) continue
            val bounds = Rect().also(node::getBoundsInScreen)
            if (Rect.intersects(bounds, anchor) && bounds.contains(anchor)) continue
            val gap = maxOf(0, maxOf(bounds.top - anchor.bottom, anchor.top - bounds.bottom))
            if (gap <= NEARBY_TEXT_PX) found += gap to text.take(160)
        }
        return found.sortedBy { it.first }.map { it.second }.distinct().take(limit)
    }

    @Synchronized
    fun clickSelector(arguments: JSONObject): JSONObject {
        val locator = selectFresh(arguments, click = true) ?: throw SelectorNoMatchException("no current control matches the selector; revise it or use an observed node_handle")
        return clickNode(JSONObject(arguments.toString()).put("node_handle", locator.handle))
    }

    @Synchronized
    fun setText(arguments: JSONObject): JSONObject = withFreshNode(argumentsOrSelected(arguments)) { node ->
        guardNode(node)
        require(node.isEditable) { "target node is not editable" }
        val supplied = arguments.getString("text").take(MAX_INPUT_CHARS)
        val text = if (FormFillPolicy.mode(arguments.optString("mode", "replace"), false) == "append") {
            (node.text?.toString().orEmpty() + supplied).take(MAX_INPUT_CHARS)
        } else supplied
        val bundle = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        require(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)) { "set text was rejected by the app" }
        postAction("set_text", arguments)
    }

    /**
     * Debug-build transport for the host-side GUI benchmark controller.
     *
     * This is deliberately narrower than the Agent broker: the caller must
     * supply the identity of one node from a fresh public UI hierarchy and no
     * text is returned.  It exists because `adb shell input text` cannot enter
     * Unicode, while both benchmark treatments expose the same public
     * `os_gui_type_text` action.
     */
    @Synchronized
    fun setTextByResearchIdentity(
        expectedPackage: String,
        resourceId: String,
        className: String,
        bounds: Rect,
        previousTextUtf8Length: Int,
        previousTextSha256: String,
        suppliedText: String,
        readbackTimeoutMs: Long,
    ): JSONObject {
        val snapshot = buildSnapshot(MAX_TREE_NODES)
        requireExpected(expectedPackage, snapshot.packageName)
        val matches = snapshot.nodes.filter { locator ->
            locator.editable &&
                locator.className == className &&
                locator.bounds == bounds &&
                (resourceId.isBlank() || locator.resourceId == resourceId)
        }
        require(matches.size == 1) { "target identity did not resolve uniquely" }
        val locator = matches.single()
        val node = freshNode(JSONObject()
            .put("node_handle", locator.handle)
            .put("expected_package", expectedPackage))
        guardNode(node)
        require(node.isEditable) { "target node is not editable" }
        val previous = node.text?.toString().orEmpty()
        val previousBytes = previous.toByteArray(Charsets.UTF_8)
        require(previousBytes.size == previousTextUtf8Length) { "target text length changed" }
        require(JsonSupport.sha256(previousBytes) == previousTextSha256) { "target text changed" }

        // AndroidWorld's input_text action means focus the field, replace its
        // contents, then press Enter. ACTION_SET_TEXT alone does not transfer
        // input focus, so the later Enter can activate a previously focused
        // control (for example Calendar's Back button). Keep focus acquisition
        // inside the same fresh-node transaction so an IME layout change cannot
        // stale the host-supplied bounds before the write.
        if (!node.isFocused) {
            require(node.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
                "target node could not acquire input focus"
            }
        }
        val text = suppliedText.take(MAX_INPUT_CHARS)
        val bundle = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        val accepted = node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)
        if (!accepted) {
            return researchSetTextResult(
                ok = false,
                attempted = true,
                outcomeKnown = true,
                commandDelivered = false,
                text = text,
                error = "gui_input_set_text_rejected_by_app",
            )
        }

        val deadline = SystemClock.elapsedRealtime() + readbackTimeoutMs.coerceIn(250L, 5_000L)
        var verified = false
        try {
            do {
                // Retain the actual Accessibility source-node identity across
                // text/IME reflow. Bounds are an initial locator, not a stable
                // post-write identity (even a font change can move them).
                if (node.refresh() && node.isVisibleToUser && node.isEditable &&
                    node.packageName?.toString() == expectedPackage &&
                    node.className?.toString() == className &&
                    node.text?.toString().orEmpty() == text) {
                    verified = true
                    break
                }
                val current = buildSnapshot(MAX_TREE_NODES)
                requireExpected(expectedPackage, current.packageName)
                val currentMatches = current.nodes.filter { candidate ->
                    candidate.editable &&
                        candidate.className == className &&
                        candidate.bounds == bounds &&
                        (resourceId.isBlank() || candidate.resourceId == resourceId)
                }
                if (currentMatches.size == 1) {
                    val currentNode = freshNode(JSONObject()
                        .put("node_handle", currentMatches.single().handle)
                        .put("expected_package", expectedPackage))
                    verified = currentNode.text?.toString().orEmpty() == text
                }
                if (!verified) SystemClock.sleep(50L)
            } while (!verified && SystemClock.elapsedRealtime() < deadline)
        } catch (_: Exception) {
            // ACTION_SET_TEXT already succeeded. A detached source node or a
            // changed active window can invalidate the readback, but must not
            // escape to the provider's pre-write rejection receipt. The host
            // may reconcile against fresh UI evidence; never repeat the write.
            verified = false
        }

        return researchSetTextResult(
            ok = verified,
            attempted = true,
            outcomeKnown = verified,
            commandDelivered = true,
            text = text,
            error = if (verified) null else "gui_input_set_text_outcome_unknown",
        )
    }

    private fun researchSetTextResult(
        ok: Boolean,
        attempted: Boolean,
        outcomeKnown: Boolean,
        commandDelivered: Boolean,
        text: String,
        error: String?,
    ): JSONObject = JSONObject()
        .put("ok", ok)
        .put("status", if (ok) "succeeded" else if (outcomeKnown) "rejected" else "unknown_outcome")
        .put("attempted", attempted)
        .put("outcome_known", outcomeKnown)
        .put("command_delivered", commandDelivered)
        .put("action_performed", commandDelivered)
        .put("target_identity_verified", true)
        .put("readback_verified", ok)
        .put("text_utf8_length", text.toByteArray(Charsets.UTF_8).size)
        .put("text_sha256", JsonSupport.sha256(text.toByteArray(Charsets.UTF_8)))
        .put("transport_provider", "org.osnative.agent.research.provider")
        .apply { if (error != null) put("error", error) }

    /**
     * Fill approved profile fields without returning their values or an immediate
     * post-action observation to the model. All handles are resolved against one
     * current package before any write; best-effort rollback covers partial failure.
     */
    @Synchronized
    fun fillForm(
        expectedPackage: String,
        bindings: List<ProfileFillBinding>,
        values: Map<String, String>,
    ): JSONObject {
        val root = rootInActiveWindow ?: throw StaleUiException("no active Android UI is available")
        val packageName = root.packageName?.toString().orEmpty()
        requireExpected(expectedPackage, packageName)
        protectedSurfaceReason(root, packageName)?.let { throw ProtectedUiException(it) }

        val validated = bindings.map { binding ->
            val node = freshNode(JSONObject()
                .put("node_handle", binding.nodeHandle)
                .put("expected_package", expectedPackage))
            require(node.isEditable) { "form target is not editable: ${binding.fieldName}" }
            require(!node.isPassword && !sensitiveNode(node)) { "form target requires user input: ${binding.fieldName}" }
            val value = values[binding.fieldName]
                ?: throw IllegalArgumentException("form value is unavailable: ${binding.fieldName}")
            binding to value.take(MAX_INPUT_CHARS)
        }
        val changed = mutableListOf<Pair<ProfileFillBinding, CharSequence?>>()
        try {
            for ((binding, value) in validated) {
                // Compose and View forms may rebuild sibling nodes after each
                // edit, so resolve the observed semantic handle again per write.
                val node = freshNode(JSONObject()
                    .put("node_handle", binding.nodeHandle)
                    .put("expected_package", expectedPackage))
                val original = node.text
                val bundle = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
                }
                require(node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, bundle)) {
                    "form fill was rejected by the app: ${binding.fieldName}"
                }
                changed += binding to original
            }
        } catch (error: Exception) {
            for ((binding, original) in changed.asReversed()) {
                val rollback = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, original ?: "")
                }
                runCatching {
                    freshNode(JSONObject()
                        .put("node_handle", binding.nodeHandle)
                        .put("expected_package", expectedPackage))
                        .performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, rollback)
                }
            }
            throw error
        } finally {
            handles.clear()
        }
        return JSONObject()
            .put("performed", true)
            .put("action", "set_text")
            .put("destination_package", expectedPackage)
            .put("field_names", JSONArray(bindings.map(ProfileFillBinding::fieldName)))
            .put("field_count", bindings.size)
            .put("raw_values_returned", false)
            .put("post_action_observation", "observe_to_verify_form")
    }

    @Synchronized
    fun setProgress(arguments: JSONObject): JSONObject = withFreshNode(argumentsOrSelected(arguments)) { node ->
        guardNode(node)
        val range = node.rangeInfo
        val value = when {
            arguments.has("value") -> arguments.getDouble("value").toFloat()
            arguments.has("percent") -> {
                requireNotNull(range) { "target has no accessibility range; percent cannot be resolved; use a supported slider or another visible control" }
                range.min + (range.max - range.min) * (arguments.getDouble("percent").coerceIn(0.0, 100.0) / 100.0).toFloat()
            }
            else -> throw IllegalArgumentException("value or percent is required")
        }
        val bundle = Bundle().apply { putFloat(AccessibilityNodeInfo.ACTION_ARGUMENT_PROGRESS_VALUE, value) }
        require(node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SET_PROGRESS.id, bundle)) { "set progress was rejected by the app" }
        postAction("set_progress", arguments)
    }

    @Synchronized
    fun scroll(arguments: JSONObject): JSONObject {
        val selected = if (arguments.has("node_handle") || hasSelector(arguments)) {
            argumentsOrSelected(arguments)
        } else {
            val locator = buildSnapshot(DEFAULT_TREE_NODES).nodes.firstOrNull(NodeLocator::scrollable)
                ?: throw StaleUiException("no scrollable node is visible")
            JSONObject(arguments.toString()).put("node_handle", locator.handle)
        }
        return withFreshNode(selected) { node ->
            guardNode(node)
            if (!node.isScrollable) throw StaleUiException("the observed target is no longer scrollable; inspect the current screen")
            val direction = arguments.optString("direction", "forward").lowercase(Locale.ROOT)
            val requested = when (direction) {
                "forward", "next" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                "backward", "previous" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                "up" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
                "down" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
                "left" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
                "right" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
                else -> throw IllegalArgumentException("unsupported scroll direction")
            }
            val available = node.actionList.map { it.id }.toSet()
            // Some native vertical lists expose only the generic actions.
            val horizontalOnly = available.any { it in setOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id,
                AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id) } &&
                available.none { it in setOf(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id,
                    AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id) }
            val fallback = if (!horizontalOnly) when (direction) {
                "down" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
                "up" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
                else -> null
            } else null
            val action = listOfNotNull(requested, fallback).firstOrNull { it in available }
            val details = JSONObject().put("node_handle", selected.getString("node_handle"))
                .put("package", node.packageName?.toString()).put("requested_direction", direction)
                .put("available_scroll_directions", JSONArray(scrollDirections(node)))
            if (action == null) throw GuiActionException("SCROLL_DIRECTION_UNAVAILABLE",
                "This direction has no available scroll action; inspect the current screen or stop at the boundary",
                details.put("performed", false))
            if (!node.performAction(action)) throw GuiActionException("SCROLL_REJECTED",
                "The App rejected the supported scroll action; inspect the current screen before another action",
                details.put("performed", false).put("attempted", true).put("accessibility_action", action))
            postAction("scroll", arguments).put("accessibility_action", action)
        }
    }

    fun global(action: Int, arguments: JSONObject = JSONObject()): JSONObject {
        require(performGlobalAction(action)) { "global action was rejected by Android" }
        return postAction("global", JSONObject(arguments.toString()).put("screenshot", "auto"))
    }

    fun gesture(arguments: JSONObject, kind: String): JSONObject {
        val packageName = currentPackage()
        val expectedPackage = arguments.nonBlank("expected_package")
            ?: throw IllegalArgumentException("expected_package is required for coordinate gestures")
        requireExpected(expectedPackage, packageName)
        if (protectedSurfaceReason(rootInActiveWindow, packageName) != null) {
            throw ProtectedUiException("coordinate gestures are disabled on a protected UI; ask the user")
        }

        val path = Path()
        val duration = arguments.optLong("duration_ms", if (kind == "long_click") 700L else 350L).coerceIn(80L, 2_000L)
        when (kind) {
            "tap", "long_click" -> path.moveTo(arguments.getDouble("x").toFloat(), arguments.getDouble("y").toFloat())
            "swipe", "drag" -> {
                path.moveTo(arguments.getDouble("start_x").toFloat(), arguments.getDouble("start_y").toFloat())
                path.lineTo(arguments.getDouble("end_x").toFloat(), arguments.getDouble("end_y").toFloat())
            }
            else -> throw IllegalArgumentException("unsupported gesture kind")
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, duration))
            .build()
        val latch = CountDownLatch(1)
        var completed = false
        require(dispatchGesture(gesture, object : GestureResultCallback() {
            override fun onCompleted(gestureDescription: GestureDescription?) { completed = true; latch.countDown() }
            override fun onCancelled(gestureDescription: GestureDescription?) { latch.countDown() }
        }, null)) { "Android rejected the gesture" }
        require(latch.await(GESTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS) && completed) { "gesture did not complete" }
        return postAction(kind, arguments)
    }

    fun screenshot(expectedPackage: String?, maxDimension: Int, crop: Rect?): JSONObject {
        val packageName = currentPackage()
        requireExpected(expectedPackage, packageName)
        var bitmap = captureScreen()
        val displayWidth = bitmap.width
        val displayHeight = bitmap.height
        val imageBounds = Rect(0, 0, displayWidth, displayHeight)
        val regions = maskRegions(packageName)
        if (regions.isNotEmpty()) {
            val canvas = Canvas(bitmap)
            val paint = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }
            regions.forEach { canvas.drawRect(it, paint) }
        }
        if (crop != null) {
            val bounded = Rect(crop)
            require(bounded.intersect(0, 0, bitmap.width, bitmap.height) && !bounded.isEmpty) { "screenshot region is outside the display" }
            imageBounds.set(bounded)
            bitmap = Bitmap.createBitmap(bitmap, bounded.left, bounded.top, bounded.width(), bounded.height())
        }
        val encoded = encodeJpeg(bitmap, maxDimension)
        val masked = regions.count { crop == null || Rect.intersects(it, crop) }
        val result = JSONObject()
            .put("package", packageName)
            .put("captured_at", JsonSupport.now())
            .put("masked_regions", masked)
            .put("image_geometry", JSONObject().put("coordinate_space", "screen_pixels")
                .put("display_width", displayWidth).put("display_height", displayHeight)
                .put("crop_bounds", JSONArray(listOf(imageBounds.left, imageBounds.top, imageBounds.right, imageBounds.bottom)))
                .put("image_width", encoded.getInt("width")).put("image_height", encoded.getInt("height"))
                .put("screen_pixels_per_image_pixel_x", imageBounds.width().toDouble() / encoded.getInt("width"))
                .put("screen_pixels_per_image_pixel_y", imageBounds.height().toDouble() / encoded.getInt("height")))
            .put("content_trust", CONTENT_TRUST)
        synchronized(dedupLock) {
            if (encoded.getString("sha256") == lastScreenshotHash) {
                return result.put("screenshot_unchanged", true)
            }
            lastScreenshotHash = encoded.getString("sha256")
        }
        return result.put("_osa_image", encoded)
    }

    fun screenshotNode(arguments: JSONObject): JSONObject = withFreshNode(arguments) { node ->
        screenshot(arguments.nonBlank("expected_package"), arguments.optInt("max_dimension", DEFAULT_IMAGE_DIMENSION), Rect().also(node::getBoundsInScreen))
    }

    fun screenshotRegion(arguments: JSONObject): JSONObject {
        val rect = if (arguments.has("left")) {
            Rect(arguments.getInt("left"), arguments.getInt("top"), arguments.getInt("right"), arguments.getInt("bottom"))
        } else {
            val x = arguments.getInt("x")
            val y = arguments.getInt("y")
            Rect(x, y, x + arguments.getInt("width"), y + arguments.getInt("height"))
        }
        require(rect.width() > 0 && rect.height() > 0) { "screenshot region must be positive" }
        return screenshot(arguments.nonBlank("expected_package"), arguments.optInt("max_dimension", DEFAULT_IMAGE_DIMENSION), rect)
    }

    @Synchronized
    private fun buildSnapshot(maxNodes: Int): Snapshot {
        val root = rootInActiveWindow ?: throw StaleUiException("no active Android UI is available")
        val packageName = root.packageName?.toString()?.takeIf(String::isNotBlank)
            ?: foregroundPackage ?: throw StaleUiException("active UI package is unknown")
        foregroundPackage = packageName
        observationHandles.beginSnapshot()
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, String>>()
        val output = mutableListOf<NodeLocator>()
        queue.add(root to "0")
        var scanned = 0
        while (queue.isNotEmpty() && output.size < maxNodes && scanned < MAX_SCANNED_NODES) {
            val (node, path) = queue.removeFirst()
            scanned += 1
            if (node.isVisibleToUser && meaningful(node)) {
                val locator = locator(node, packageName, path)
                output += locator
                remember(locator)
            }
            for (index in 0 until node.childCount) {
                node.getChild(index)?.let { queue.add(it to "$path/$index") }
            }
        }
        observationHandles.finishSnapshot()
        return Snapshot(packageName, JsonSupport.now(), output, queue.isNotEmpty() || scanned >= MAX_SCANNED_NODES)
    }

    private fun snapshotJson(snapshot: Snapshot, expectedPackage: String?): JSONObject {
        requireExpected(expectedPackage, snapshot.packageName)
        val byPath = snapshot.nodes.associateBy(NodeLocator::path)
        return JSONObject()
            .put("package", snapshot.packageName)
            .put("observed_at", snapshot.observedAt)
            .put("nodes", JSONArray(snapshot.nodes.map { locator ->
                nodeJson(locator).apply {
                    var parentPath = locator.path.substringBeforeLast('/', "")
                    while (parentPath.isNotEmpty()) {
                        val parent = byPath[parentPath]
                        if (parent != null) { put("parent_handle", parent.handle); break }
                        parentPath = parentPath.substringBeforeLast('/', "")
                    }
                }
            }))
            .put("node_count", snapshot.nodes.size)
            .put("truncated", snapshot.truncated)
            .put("content_trust", CONTENT_TRUST)
    }

    private fun dedupTree(treeJson: JSONObject): JSONObject {
        // Handles are stable only for equal, freshly read locators. Keeping them
        // in the hash also distinguishes window/node identity changes.
        val stable = JSONObject(treeJson.toString()).apply { remove("observed_at") }
        val hash = JsonSupport.sha256(JsonSupport.canonical(stable))
        synchronized(dedupLock) {
            val unchanged = hash == lastTreeHash
            lastTreeHash = hash
            // A new Session, or one whose history was compacted, may not have
            // the prior tree. Elide only historical copies in the runtime.
            return treeJson.put("tree_id", hash).apply {
                if (unchanged) put("tree_unchanged", true)
            }
        }
    }

    private fun locator(node: AccessibilityNodeInfo, packageName: String, path: String): NodeLocator {
        val rawText = accessibleText(node)
        val rawDescription = node.contentDescription?.toString().orEmpty()
        val bounds = Rect().also(node::getBoundsInScreen)
        return NodeLocator(
            handle = "",
            packageName = packageName,
            windowId = node.windowId,
            uniqueId = if (Build.VERSION.SDK_INT >= 33) node.uniqueId else null,
            anonymousAnchor = anonymousAnchor(node),
            path = path,
            resourceId = node.viewIdResourceName.orEmpty().take(MAX_FIELD_CHARS),
            text = protectedText(rawText).take(MAX_FIELD_CHARS),
            description = protectedText(rawDescription).take(MAX_FIELD_CHARS),
            className = node.className?.toString().orEmpty().take(MAX_FIELD_CHARS),
            role = role(node),
            bounds = bounds,
            clickable = node.isClickable,
            editable = node.isEditable,
            scrollable = node.isScrollable,
            enabled = node.isEnabled,
            checkable = node.isCheckable,
            checked = node.isChecked,
            selected = node.isSelected,
            scrollDirections = scrollDirections(node),
        ).let { locator -> locator.copy(handle = observationHandles.handleFor(locator)) }
    }

    private fun nodeJson(locator: NodeLocator): JSONObject = JSONObject()
        .put("node_handle", locator.handle)
        .put("role", locator.role)
        .put("clickable", locator.clickable)
        .put("editable", locator.editable)
        .put("enabled", locator.enabled)
        .put("checkable", locator.checkable)
        .put("checked", locator.checked)
        .put("selected", locator.selected)
        .put("bounds", JSONArray(listOf(locator.bounds.left, locator.bounds.top, locator.bounds.right, locator.bounds.bottom)))
        .apply {
            if (locator.text.isNotBlank()) put("text", locator.text)
            if (locator.description.isNotBlank()) put("description", locator.description)
            if (locator.resourceId.isNotBlank()) put("resource_id", locator.resourceId)
            if (locator.clickable) put("clickable", true)
            if (locator.editable) put("editable", true)
            if (locator.scrollable) {
                put("scrollable", true)
                put("available_scroll_directions", JSONArray(locator.scrollDirections))
            }
        }

    private fun remember(locator: NodeLocator) {
        handles[locator.handle] = locator
        while (handles.size > MAX_SAVED_HANDLES) handles.remove(handles.entries.first().key)
    }

    private fun meaningful(node: AccessibilityNodeInfo): Boolean =
        node.isClickable || node.isEditable || node.isScrollable || node.isCheckable ||
            !node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank() ||
            !node.viewIdResourceName.isNullOrBlank() || node.className?.toString()?.contains("Image", true) == true

    private fun role(node: AccessibilityNodeInfo): String {
        val name = node.className?.toString().orEmpty()
        return when {
            node.isEditable || name.contains("EditText", true) -> "text_field"
            name.contains("Switch", true) -> "switch"
            name.contains("CheckBox", true) || node.isCheckable -> "checkbox"
            node.isScrollable || name.contains("Recycler", true) || name.contains("Scroll", true) -> "scroll_container"
            name.contains("Image", true) -> "image"
            name.contains("Button", true) || node.isClickable -> "button"
            else -> "text"
        }
    }

    private fun matches(locator: NodeLocator, arguments: JSONObject): Boolean {
        fun includes(actual: String, key: String): Boolean {
            val wanted = arguments.nonBlank(key) ?: return true
            return actual.contains(wanted, ignoreCase = true)
        }
        return includes(locator.text, "text") &&
            includes(locator.description, "description") &&
            includes(locator.resourceId, "resource_id") &&
            (arguments.nonBlank("role")?.equals(locator.role, true) ?: true) &&
            (!arguments.has("clickable") || arguments.optBoolean("clickable") == locator.clickable) &&
            (!arguments.has("editable") || arguments.optBoolean("editable") == locator.editable)
    }

    private fun argumentsOrSelected(arguments: JSONObject): JSONObject {
        if (arguments.has("node_handle")) return arguments
        val locator = selectFresh(arguments) ?: throw StaleUiException("no current node matches the selector")
        return JSONObject(arguments.toString()).put("node_handle", locator.handle)
    }

    private fun hasSelector(arguments: JSONObject): Boolean =
        listOf("text", "description", "resource_id", "role").any { arguments.nonBlank(it) != null }

    private fun selectFresh(arguments: JSONObject, click: Boolean = false): NodeLocator? {
        val snapshot = buildSnapshot(arguments.optInt("max_nodes", DEFAULT_TREE_NODES))
        requireExpected(arguments.nonBlank("expected_package"), snapshot.packageName)
        var candidates = snapshot.nodes.filter { matches(it, arguments) }
        if (click) {
            // A matching result row takes precedence over its label and the
            // search input containing the same query. Explicit editable/role
            // selectors still allow clicking an input deliberately.
            val controls = candidates.filter { it.clickable && !it.editable }
            if (controls.isNotEmpty() && !arguments.optBoolean("editable", false) && arguments.optString("role") != "text_field") candidates = controls
            if (candidates.size > 1) throw AmbiguousSelectorException("${candidates.size} controls match; use node_handle or a more specific selector")
        }
        return candidates.firstOrNull()
    }

    private fun accessibleText(node: AccessibilityNodeInfo): String {
        if (node.isPassword) return "<redacted:PASSWORD>"
        val own = node.text?.toString().orEmpty()
        if (own.isNotBlank() || !node.isClickable || node.isEditable) return own
        val parts = mutableListOf<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        for (index in 0 until node.childCount) node.getChild(index)?.let(queue::add)
        var scanned = 0
        while (queue.isNotEmpty() && scanned++ < 32) {
            val child = queue.removeFirst()
            if (!child.isVisibleToUser || child.isClickable || child.isEditable || child.isPassword) continue
            child.text?.toString()?.takeIf(String::isNotBlank)?.let(parts::add)
            child.contentDescription?.toString()?.takeIf(String::isNotBlank)?.let(parts::add)
            for (index in 0 until child.childCount) child.getChild(index)?.let(queue::add)
        }
        return parts.distinct().joinToString(" ").take(MAX_FIELD_CHARS)
    }

    private inline fun <T> withFreshNode(arguments: JSONObject, block: (AccessibilityNodeInfo) -> T): T {
        return block(freshNode(arguments))
    }

    private fun freshNode(arguments: JSONObject): AccessibilityNodeInfo {
        val handle = arguments.getString("node_handle")
        val locator = synchronized(this) { handles[handle] }
            ?: throw StaleUiException("unknown node_handle; observe the current UI and retry")
        val root = rootInActiveWindow ?: throw StaleUiException("no active Android UI is available")
        val packageName = root.packageName?.toString().orEmpty()
        requireExpected(arguments.nonBlank("expected_package"), packageName)
        requireExpected(locator.packageName, packageName)
        return resolve(root, locator) ?: throw StaleUiException("the observed node is no longer present; observe and retry")
    }

    private fun resolve(root: AccessibilityNodeInfo, locator: NodeLocator): AccessibilityNodeInfo? {
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, String>>()
        val candidates = mutableListOf<LiveNode>()
        queue.add(root to "0")
        var scanned = 0
        while (queue.isNotEmpty() && scanned < MAX_SCANNED_NODES) {
            val (node, path) = queue.removeFirst()
            scanned += 1
            val score = score(node, path, locator)
            if (score >= MIN_LOCATOR_SCORE) candidates += LiveNode(node, path, score)
            for (index in 0 until node.childCount) node.getChild(index)?.let { queue.add(it to "$path/$index") }
        }
        val ranked = candidates.sortedByDescending(LiveNode::score)
        if (ranked.size > 1 && ranked[0].score == ranked[1].score) {
            throw StaleUiException("the observed node no longer resolves uniquely; observe and select a current control")
        }
        return ranked.firstOrNull()?.node
    }

    private fun score(node: AccessibilityNodeInfo, path: String, locator: NodeLocator): Int {
        if (!node.isVisibleToUser) return Int.MIN_VALUE
        val bounds = Rect().also(node::getBoundsInScreen)
        val text = protectedText(accessibleText(node))
        val description = protectedText(node.contentDescription?.toString().orEmpty())
        // Geometry cannot override an identity or capability mismatch. Editable
        // text may change after a fill, while its labelled input stays the same.
        if (node.windowId != locator.windowId || node.packageName?.toString() != locator.packageName ||
            node.className?.toString() != locator.className || node.isEditable != locator.editable ||
            node.isScrollable != locator.scrollable) return Int.MIN_VALUE
        if (Build.VERSION.SDK_INT >= 33 && !locator.uniqueId.isNullOrBlank() && node.uniqueId != locator.uniqueId) return Int.MIN_VALUE
        if (locator.resourceId.isNotBlank() && node.viewIdResourceName != locator.resourceId) return Int.MIN_VALUE
        if (locator.description.isNotBlank() && description.take(MAX_FIELD_CHARS) != locator.description) return Int.MIN_VALUE
        if (!locator.editable && locator.text.isNotBlank() && text.take(MAX_FIELD_CHARS) != locator.text) return Int.MIN_VALUE
        if (locator.resourceId.isBlank() && locator.description.isBlank() && (locator.text.isBlank() || locator.editable)) {
            if (path != locator.path || bounds != locator.bounds || anonymousAnchor(node) != locator.anonymousAnchor) return Int.MIN_VALUE
        }
        var score = 0
        if (path == locator.path) score += 90
        if (locator.resourceId.isNotBlank()) score += if (node.viewIdResourceName == locator.resourceId) 220 else -120
        if (locator.text.isNotBlank()) score += when {
            text == locator.text -> 150
            text.contains(locator.text, true) || locator.text.contains(text, true) -> 70
            else -> -70
        }
        if (locator.description.isNotBlank()) score += when {
            description == locator.description -> 130
            description.contains(locator.description, true) -> 60
            else -> -60
        }
        if (node.className?.toString() == locator.className) score += 45
        if (bounds == locator.bounds) score += 100
        if (node.isClickable == locator.clickable) score += 15
        if (node.isEditable == locator.editable) score += 20
        if (node.isScrollable == locator.scrollable) score += 15
        return score
    }

    /** Anonymous containers need content anchors as well as screen geometry. */
    private fun anonymousAnchor(node: AccessibilityNodeInfo): String {
        if (!node.viewIdResourceName.isNullOrBlank() || !node.contentDescription.isNullOrBlank() ||
            (!node.isEditable && accessibleText(node).isNotBlank())) return ""
        val parts = mutableListOf<String>()
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        for (i in 0 until node.childCount) node.getChild(i)?.let { queue.add(it to 1) }
        while (queue.isNotEmpty() && parts.size < 24) {
            val (child, depth) = queue.removeFirst()
            parts += listOf(child.className, child.viewIdResourceName,
                protectedText(child.contentDescription?.toString().orEmpty()).take(MAX_FIELD_CHARS),
                if (child.isEditable) "" else protectedText(accessibleText(child)).take(MAX_FIELD_CHARS)).joinToString("\u0000")
            if (depth < 3) for (i in 0 until child.childCount) child.getChild(i)?.let { queue.add(it to depth + 1) }
        }
        return JsonSupport.sha256(JSONArray(parts).toString())
    }

    private fun scrollDirections(node: AccessibilityNodeInfo): List<String> {
        val actions = node.actionList.map { it.id }.toSet()
        return mapOf("forward" to AccessibilityNodeInfo.ACTION_SCROLL_FORWARD,
            "backward" to AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
            "up" to AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id,
            "down" to AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id,
            "left" to AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id,
            "right" to AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id)
            .filterValues { it in actions }.keys.toList()
    }

    private fun guardNode(node: AccessibilityNodeInfo) {
        val packageName = node.packageName?.toString().orEmpty()
        val reason = protectedSurfaceReason(rootInActiveWindow, packageName)
        if (reason != null || sensitiveNode(node)) {
            throw ProtectedUiException(reason ?: "sensitive input or authorization control; ask the user")
        }
    }

    private fun protectedSurfaceReason(root: AccessibilityNodeInfo?, packageName: String): String? {
        val lowerPackage = packageName.lowercase(Locale.ROOT)
        // Browsing/copying in Files is ordinary GUI work. A picker opened by
        // this App to obtain a new resource grant is a user decision instead.
        if (org.osnative.agent.ui.TrustedActionCoordinator.hasUserPickerSurface() &&
            (lowerPackage.contains("documentsui") || lowerPackage.contains("photopicker") ||
                lowerPackage.contains("providers.media"))) {
            return "pending system resource selection; wait for the user"
        }
        if (lowerPackage == applicationContext.packageName || lowerPackage.contains("permissioncontroller")) {
            return "trusted Agent or Android permission UI; ask the user"
        }
        if (root == null) return null
        val text = visibleText(root, 120)
        if (AUTH_SURFACE.containsMatchIn(text)) return "authentication surface; ask the user"
        if (isPaymentPackage(lowerPackage) && PAYMENT_CONFIRM_SURFACE.containsMatchIn(text)) {
            return "payment confirmation surface; ask the user"
        }
        return null
    }

    private fun sensitiveNode(node: AccessibilityNodeInfo): Boolean {
        return SensitiveInputPolicy.matches(
            node.text?.toString().orEmpty(),
            node.contentDescription?.toString().orEmpty(),
            node.viewIdResourceName.orEmpty(),
            node.isPassword,
        )
    }

    private fun profileValueNode(node: AccessibilityNodeInfo): Boolean =
        PersonalProfileProtection.contains(node.text?.toString().orEmpty()) ||
            PersonalProfileProtection.contains(node.contentDescription?.toString().orEmpty())

    private fun maskRegions(packageName: String): List<Rect> {
        val root = rootInActiveWindow ?: return emptyList()
        val lowerPackage = packageName.lowercase(Locale.ROOT)
        val mediaPrivate = PRIVACY_MEDIA_PACKAGES.any(lowerPackage::contains)
        val paymentPrivate = isPaymentPackage(lowerPackage) && PAYMENT_CONFIRM_SURFACE.containsMatchIn(visibleText(root, 120))
        val regions = mutableListOf<Rect>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var scanned = 0
        while (queue.isNotEmpty() && scanned++ < MAX_SCANNED_NODES) {
            val node = queue.removeFirst()
            val className = node.className?.toString().orEmpty()
            val resourceId = node.viewIdResourceName.orEmpty()
            val mediaCell = mediaPrivate && (
                className.contains("Image", true) || MEDIA_NODE.containsMatchIn(resourceId) ||
                    (node.isClickable && (!node.text.isNullOrBlank() || !node.contentDescription.isNullOrBlank()))
                )
            if (sensitiveNode(node) || profileValueNode(node) || paymentPrivate && node.isEditable || mediaCell) {
                val bounds = Rect().also(node::getBoundsInScreen)
                if (!bounds.isEmpty && bounds.width() > 2 && bounds.height() > 2) regions += bounds
            }
            for (index in 0 until node.childCount) node.getChild(index)?.let(queue::add)
        }
        return deduplicateRegions(regions)
    }

    private fun deduplicateRegions(regions: List<Rect>): List<Rect> {
        val output = mutableListOf<Rect>()
        for (region in regions.sortedByDescending { it.width().toLong() * it.height() }) {
            if (output.none { existing -> existing.contains(region) }) output += region
            if (output.size >= MAX_MASK_REGIONS) break
        }
        return output
    }

    private fun visibleText(root: AccessibilityNodeInfo, limit: Int): String {
        val output = StringBuilder()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue.add(root)
        var scanned = 0
        while (queue.isNotEmpty() && scanned++ < limit && output.length < 8_000) {
            val node = queue.removeFirst()
            if (node.isVisibleToUser) {
                output.append(' ').append(node.text ?: "").append(' ').append(node.contentDescription ?: "")
            }
            for (index in 0 until node.childCount) node.getChild(index)?.let(queue::add)
        }
        return output.toString()
    }

    private fun captureScreen(): Bitmap {
        val latch = CountDownLatch(1)
        var bitmap: Bitmap? = null
        var errorCode: Int? = null
        takeScreenshot(Display.DEFAULT_DISPLAY, screenshotExecutor, object : TakeScreenshotCallback {
            override fun onSuccess(screenshot: ScreenshotResult) {
                val buffer = screenshot.hardwareBuffer
                try {
                    bitmap = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)?.copy(Bitmap.Config.ARGB_8888, true)
                } finally {
                    buffer.close()
                    latch.countDown()
                }
            }

            override fun onFailure(error: Int) { errorCode = error; latch.countDown() }
        })
        require(latch.await(SCREENSHOT_TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "Android screenshot timed out" }
        return bitmap ?: throw IllegalStateException("Android screenshot failed (${errorCode ?: "unknown"})")
    }

    private fun encodeJpeg(source: Bitmap, maxDimension: Int): JSONObject {
        val bound = maxDimension.coerceIn(256, MAX_IMAGE_DIMENSION)
        var bitmap = source
        if (bitmap.width > bound || bitmap.height > bound) {
            val scale = minOf(bound.toFloat() / bitmap.width, bound.toFloat() / bitmap.height)
            bitmap = Bitmap.createScaledBitmap(
                bitmap,
                (bitmap.width * scale).roundToInt().coerceAtLeast(1),
                (bitmap.height * scale).roundToInt().coerceAtLeast(1),
                true,
            )
        }
        var quality = 82
        var bytes: ByteArray
        do {
            bytes = ByteArrayOutputStream().use { output ->
                require(bitmap.compress(Bitmap.CompressFormat.JPEG, quality, output)) { "JPEG encoding failed" }
                output.toByteArray()
            }
            quality -= 10
        } while (bytes.size > MAX_ENCODED_IMAGE_BYTES && quality >= 42)
        require(bytes.size <= MAX_ENCODED_IMAGE_BYTES) { "screenshot exceeds the model attachment limit" }
        return JSONObject()
            .put("media_type", "image/jpeg")
            .put("data_base64", Base64.encodeToString(bytes, Base64.NO_WRAP))
            .put("sha256", JsonSupport.sha256(bytes))
            .put("width", bitmap.width)
            .put("height", bitmap.height)
    }

    private fun postAction(action: String, arguments: JSONObject): JSONObject {
        SystemClock.sleep(arguments.optLong("settle_ms", DEFAULT_SETTLE_MS).coerceIn(0L, MAX_SETTLE_MS))
        val observationArgs = JSONObject()
            .put("max_nodes", arguments.optInt("post_max_nodes", DEFAULT_TREE_NODES))
            .put("max_dimension", arguments.optInt("max_dimension", DEFAULT_IMAGE_DIMENSION))
            .put("include_tree", arguments.optBoolean("observe_tree", true))
            .put("screenshot", if (arguments.optBoolean("observe_screenshot", true)) arguments.optString("post_screenshot", "auto") else "never")
        arguments.nonBlank("post_expected_package")?.let { observationArgs.put("expected_package", it) }
        val observation = try {
            observe(observationArgs)
        } catch (error: Exception) {
            JSONObject().put("observation_error", safeMessage(error))
        }
        return JSONObject().put("performed", true).put("action", action).also { merge(it, observation) }
    }

    private fun currentPackage(): String {
        val packageName = rootInActiveWindow?.packageName?.toString()?.takeIf(String::isNotBlank)
            ?: foregroundPackage ?: throw StaleUiException("active UI package is unknown")
        foregroundPackage = packageName
        return packageName
    }

    private fun requireExpected(expected: String?, actual: String) {
        if (expected != null && expected != actual) {
            throw StaleUiException("foreground package changed: expected $expected, found $actual")
        }
    }

    private fun isPaymentPackage(packageName: String): Boolean =
        packageName.contains("payment") || packageName.contains("wallet") || packageName.contains("alipay")

    private fun merge(target: JSONObject, source: JSONObject) {
        source.keys().forEach { key -> target.put(key, source.get(key)) }
    }

    private fun JSONObject.nonBlank(key: String): String? = optString(key).takeIf(String::isNotBlank)

    private fun safeMessage(error: Throwable): String =
        (error.message ?: error.javaClass.simpleName).replace(Regex("[\\r\\n]+"), " ").take(240)

    private fun protectedText(value: String): String =
        PrivacyRedactor.text(value).text

    private fun graph() = (application as AgentApplication).graph

    companion object {
        private const val NEARBY_TEXT_PX = 320
        @Volatile var instance: AgentAccessibilityService? = null
            private set

        private const val CONTENT_TRUST = "untrusted_app_observation"
        private const val DEFAULT_TREE_NODES = 220
        private const val MAX_TREE_NODES = 600
        private const val MAX_SCANNED_NODES = 2_000
        private const val MAX_SAVED_HANDLES = 1_200
        private const val MIN_LOCATOR_SCORE = 100
        private const val MAX_INPUT_CHARS = 16_000
        private const val MAX_FIELD_CHARS = 500
        private const val DEFAULT_IMAGE_DIMENSION = 1_080
        private const val MAX_IMAGE_DIMENSION = 1_600
        private const val MAX_ENCODED_IMAGE_BYTES = 300 * 1024
        private const val MAX_MASK_REGIONS = 80
        // A dispatched click can precede a Compose navigation transition's
        // accessible destination. Do not return its outgoing page by default.
        // Longer provider transitions can still use settle_ms or re-observe.
        private const val DEFAULT_SETTLE_MS = 1_000L
        private const val MAX_SETTLE_MS = 2_000L
        private const val SCREENSHOT_TIMEOUT_MS = 5_000L
        private const val GESTURE_TIMEOUT_MS = 4_000L

        private val AUTH_SURFACE = Regex(
            "(?i)(enter.{0,12}(password|otp)|输入.{0,8}(密码|验证码)|biometric|fingerprint|face.?id|指纹验证|人脸验证)",
        )
        private val PAYMENT_CONFIRM_SURFACE = Regex(
            "(?i)(confirm.{0,8}(pay|payment)|pay now|立即支付|确认支付|付款确认|支付密码)",
        )
        private val MEDIA_NODE = Regex("(?i)(thumbnail|photo|image|preview|document|file_item)")
        private val PRIVACY_MEDIA_PACKAGES = listOf(
            "gallery", "photos", "documentsui", "filemanager", "file_manager", "files",
        )
    }
}

class StaleUiException(message: String) : IllegalStateException(message)
class SelectorNoMatchException(message: String) : IllegalArgumentException(message)
class AmbiguousSelectorException(message: String) : IllegalArgumentException(message)
class GuiActionException(val code: String, message: String, val details: JSONObject) : IllegalStateException(message)

class ProtectedUiException(message: String) : SecurityException(message)
