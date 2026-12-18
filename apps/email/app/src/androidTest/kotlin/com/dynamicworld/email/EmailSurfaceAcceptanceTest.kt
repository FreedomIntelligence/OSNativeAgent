package com.dynamicworld.email

import android.Manifest
import android.app.appsearch.GenericDocument
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.provider.MediaStore
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.Until
import com.dynamicworld.email.appfunctions.EmailAppFunctionCodec
import com.dynamicworld.email.domain.EmailRepository
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/** Zero-model acceptance: public GUI and typed transport use the live Email domain. */
class EmailSurfaceAcceptanceTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS)).around(compose)
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val repository get() = EmailRepository.get(context)

    @Test fun typedCodecPreservesArraysObjectsAndEmptyResults() {
        val contract = JSONObject(context.assets.open("email_function_contract.json").bufferedReader().use { it.readText() })
        val codec = EmailAppFunctionCodec(contract)
        val attachment = GenericDocument.Builder<GenericDocument.Builder<*>>("test", "attachment", "Attachment")
            .setPropertyString("filename", "tiny.png").setPropertyString("content", "eA==").setPropertyBoolean("inline", false).build()
        val input = GenericDocument.Builder<GenericDocument.Builder<*>>("test", "parameters", "Parameters")
            .setPropertyString("to", "person@example.test").setPropertyString("cc", *emptyArray<String>())
            .setPropertyDocument("attachments", attachment).setPropertyString("subject", "Typed draft").build()
        val decoded = codec.parameters(input, codec.function("create_draft")!!.getJSONObject("inputSchema"))
        assertEquals(1, decoded.getJSONArray("to").length())
        assertEquals(0, decoded.getJSONArray("cc").length())
        assertFalse(decoded.getJSONArray("attachments").getJSONObject(0).getBoolean("inline"))
        val listResult = codec.result(JSONObject().put("messages", JSONArray()).put("resultSizeEstimate", 0), codec.function("list_messages")!!.getJSONObject("outputSchema"), "list_messages")
        assertEquals(0L, listResult.getPropertyLong("resultSizeEstimate"))
        assertEquals(0, listResult.getPropertyDocumentArray("messages")!!.size)
    }

    @Test fun guiSearchUsesCurrentWorldStateAndDraftSaveMatchesPublicRead() {
        runBlocking { repository.reset(JSONObject().put("messages", JSONArray().put(JSONObject()
            .put("id", "gui-search-original").put("from", "team@example.test").put("subject", "Workshop meeting")
            .put("body", "The revised PDF is ready").put("labelIds", JSONArray().put("INBOX").put("UNREAD"))))) }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Workshop meeting").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Search mail").performTextInput("meeting revised")
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Workshop meeting").fetchSemanticsNodes().isNotEmpty() }
        runBlocking { repository.applyEvent(JSONObject().put("eventId", "gui-delete").put("type", "delete_message").put("payload", JSONObject().put("messageId", "gui-search-original"))) }
        compose.waitUntil(10_000) { compose.onAllNodesWithText("No matching mail").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithContentDescription("Compose email").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("To").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("To").performTextInput("recipient@example.test")
        compose.onNodeWithText("Subject").performTextInput("Saved from GUI")
        compose.onNodeWithText("Message").performTextInput("Shared draft state")
        reveal("Save draft"); compose.onNodeWithText("Save draft").performClick()
        compose.waitUntil(10_000) { runBlocking {
            repository.execute("list_drafts", JSONObject()).getJSONArray("drafts").let { drafts ->
                (0 until drafts.length()).any { drafts.getJSONObject(it).getJSONObject("message").optString("subject") == "Saved from GUI" }
            }
        } }
        val draft = runBlocking { repository.execute("list_drafts", JSONObject()).getJSONArray("drafts").getJSONObject(0) }
        assertEquals("Shared draft state", draft.getJSONObject("message").getString("plaintextBody"))
        assertEquals("recipient@example.test", draft.getJSONObject("message").getJSONArray("toRecipients").getString(0))
    }

    @Test fun guiDraftSenderAndBackNavigationFollowTheCurrentAccount() {
        runBlocking { repository.reset(JSONObject().put("account", "alex@example.test")) }
        compose.onNodeWithContentDescription("Compose email").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("From: alex@example.test").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("From: qmzhu@example.test").assertDoesNotExist()
        compose.onNodeWithText("To").performTextInput("recipient@example.test")
        compose.onNodeWithText("Subject").performTextInput("Current account draft")
        compose.onNodeWithText("Message").performTextInput("Back saves the draft under the current sender")
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Email · Inbox").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("The coroutine scope left the composition").assertDoesNotExist()
        compose.onNodeWithText("Drafts").performClick()
        compose.waitUntil(10_000) { compose.onAllNodesWithText("Current account draft").fetchSemanticsNodes().isNotEmpty() }
        compose.onNodeWithText("Current account draft").performClick()
        compose.onNodeWithText("From: alex@example.test").assertIsDisplayed()
        val draft = runBlocking { repository.execute("list_drafts", JSONObject()).getJSONArray("drafts").getJSONObject(0) }
        assertEquals("alex@example.test", draft.getJSONObject("message").getString("from"))
        assertEquals("Back saves the draft under the current sender", draft.getJSONObject("message").getString("plaintextBody"))
    }

    @Test fun guiSafImportsRealPngPdfPreviewsAndSendsTheirExactBytes() {
        // Preparation creates real OS documents. Import is exclusively through the app's picker GUI.
        runBlocking { repository.reset(JSONObject().put("account", "qmzhu@example.test")) }
        val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())
        val prefix = "email-ui-${UUID.randomUUID().toString().take(8)}"
        val png = ByteArrayOutputStream().use { out ->
            Bitmap.createBitmap(24, 24, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(32, 112, 196)) }
                .let { image -> image.compress(Bitmap.CompressFormat.PNG, 100, out); image.recycle() }
            out.toByteArray()
        }
        val pdf = ByteArrayOutputStream().use { out ->
            val document = PdfDocument()
            try {
                val page = document.startPage(PdfDocument.PageInfo.Builder(300, 420, 1).create())
                page.canvas.drawText("Email GUI acceptance PDF", 20f, 40f, android.graphics.Paint().apply { color = Color.BLACK; textSize = 16f })
                document.finishPage(page); document.writeTo(out)
            } finally { document.close() }
            out.toByteArray()
        }
        val fixtures = listOf(Triple("$prefix.png", "image/png", png), Triple("$prefix.pdf", "application/pdf", pdf))
        val documentUris = mutableListOf<Uri>()
        val evidence = File(context.filesDir, "email-ui-acceptance").apply { mkdirs() }
        val report = JSONObject().put("importPath", "GUI Add attachment -> ACTION_OPEN_DOCUMENT -> DocumentsUI Downloads selection")
            .put("files", JSONArray())
        try {
            fixtures.forEach { (filename, mime, bytes) ->
                val uri = requireNotNull(context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, filename); put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/"); put(MediaStore.MediaColumns.IS_PENDING, 1)
                }))
                documentUris += uri
                context.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
                context.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            }
            compose.onNodeWithContentDescription("Compose email").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("To").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("To").performTextInput("recipient@example.test")
            compose.onNodeWithText("Subject").performTextInput("GUI PNG PDF delivery")
            compose.onNodeWithText("Message").performTextInput("Two real attachments selected from DocumentsUI")
            if (device.hasObject(By.pkg(java.util.regex.Pattern.compile(".*inputmethod.*")))) device.pressBack()
            fixtures.forEachIndexed { index, (filename, mime, bytes) ->
                reveal("Add attachment"); compose.onNodeWithText("Add attachment").performClick()
                assertTrue("System document picker did not appear", device.wait(Until.hasObject(By.pkg(java.util.regex.Pattern.compile(".*documentsui"))), 10_000))
                if (!device.wait(Until.hasObject(By.text(filename)), 2_000)) {
                    val roots = By.pkg(java.util.regex.Pattern.compile(".*documentsui")).desc("Show roots")
                    val navigation = By.pkg(java.util.regex.Pattern.compile(".*documentsui")).desc("Show navigation drawer")
                    if (device.hasObject(roots)) clickFresh(device, roots, "DocumentsUI roots")
                    else if (device.hasObject(navigation)) clickFresh(device, navigation, "DocumentsUI navigation")
                    clickFresh(device, By.pkg(java.util.regex.Pattern.compile(".*documentsui")).text("Downloads"), "DocumentsUI Downloads")
                }
                clickFresh(device, By.pkg(java.util.regex.Pattern.compile(".*documentsui")).text(filename), "Fixture $filename")
                compose.waitUntil(15_000) { compose.onAllNodesWithText(filename).fetchSemanticsNodes().isNotEmpty() }
                reveal(filename); compose.onNodeWithText(filename).performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithContentDescription(filename).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithContentDescription(filename).assertIsDisplayed()
                assertTrue(device.takeScreenshot(File(evidence, "preview-${index + 1}.png")))
                compose.onNodeWithText("Back").performClick()
                compose.waitUntil(10_000) { compose.onAllNodesWithText("Add attachment").fetchSemanticsNodes().isNotEmpty() }
                report.getJSONArray("files").put(JSONObject().put("filename", filename).put("mimeType", mime)
                    .put("sourceSha256", sha256(bytes)).put("previewScreenshot", "preview-${index + 1}.png").put("renderedImageNode", true))
            }
            reveal("Save draft"); compose.onNodeWithText("Save draft").performClick()
            compose.waitUntil(10_000) { runBlocking { repository.execute("list_drafts", JSONObject()).getJSONArray("drafts").let { drafts ->
                drafts.length() == 1 && drafts.getJSONObject(0).getJSONObject("message").getJSONArray("attachments").length() == 2
            } } }
            // Navigation exercises actual Back autosave with imported attachment membership intact.
            device.pressBack()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("Email · Inbox").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Drafts").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("GUI PNG PDF delivery").fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("GUI PNG PDF delivery").performClick()
            compose.waitUntil(10_000) { compose.onAllNodesWithText("To").fetchSemanticsNodes().isNotEmpty() }
            reveal("Send"); compose.onNodeWithText("Send").performClick()
            compose.waitUntil(15_000) { runBlocking { repository.execute("list_drafts", JSONObject()).getJSONArray("drafts").length() == 0 } }
            val ids = runBlocking { repository.execute("list_messages", JSONObject().put("labelIds", JSONArray().put("SENT"))).getJSONArray("messages") }
            assertEquals(1, ids.length())
            val sent = runBlocking { repository.execute("get_message", JSONObject().put("messageId", ids.getJSONObject(0).getString("id"))) }
            assertEquals("GUI PNG PDF delivery", sent.getString("subject"))
            assertEquals(2, sent.getJSONArray("attachments").length())
            fixtures.forEach { (filename, _, bytes) ->
                val metadata = (0 until sent.getJSONArray("attachments").length()).map { sent.getJSONArray("attachments").getJSONObject(it) }
                    .single { it.getString("filename") == filename }
                val result = runBlocking { repository.execute("get_attachment", JSONObject().put("messageId", sent.getString("id")).put("attachmentId", metadata.getString("attachmentId"))) }
                val stored = context.contentResolver.openInputStream(Uri.parse(result.getString("contentUri")))!!.use { it.readBytes() }
                assertArrayEquals(bytes, stored)
            }
            report.put("sentMessageId", sent.getString("id")).put("attachmentHashesPreserved", true).put("backAutosavePreserved", true).put("ok", true)
        } finally {
            File(evidence, "report.json").writeText(report.toString(2))
            if (!report.optBoolean("ok")) {
                device.dumpWindowHierarchy(File(evidence, "failure-window.xml"))
                device.takeScreenshot(File(evidence, "failure-screen.png"))
            }
            documentUris.forEach { context.contentResolver.delete(it, null, null) }
        }
    }
    private fun clickFresh(device: UiDevice, selector: BySelector, description: String) {
        val deadline = android.os.SystemClock.uptimeMillis() + 10_000
        while (android.os.SystemClock.uptimeMillis() < deadline) {
            // Wait on a selector, then query a new node immediately before the action.
            // Drawer/navigation transitions may invalidate a node returned by Until.findObject.
            if (!device.wait(Until.hasObject(selector), 500)) continue
            try {
                val current = device.findObject(selector) ?: continue
                current.click()
                return
            } catch (_: StaleObjectException) { android.os.SystemClock.sleep(100) }
        }
        throw AssertionError("Could not act on a current visible node: $description")
    }
    private fun reveal(text: String) { compose.onAllNodes(hasScrollAction())[0].performScrollToNode(hasText(text)) }
    private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
