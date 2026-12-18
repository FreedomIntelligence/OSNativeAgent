package com.dynamicworld.payment

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Element
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ManifestContractTest {
    private val manifestFile = File("src/main/AndroidManifest.xml")
    private val manifest = manifestFile.readText()
    private val document = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
        .newDocumentBuilder().parse(manifestFile)

    private fun component(tag: String, name: String): Element =
        document.getElementsByTagName(tag).let { nodes ->
            (0 until nodes.length).map { nodes.item(it) as Element }
                .single { it.getAttributeNS(ANDROID, "name") == name }
        }

    private companion object {
        const val ANDROID = "http://schemas.android.com/apk/res/android"
    }

    @Test
    fun `internal payment permission is signature protected`() {
        assertTrue(manifest.contains("com.dynamicworld.permission.INTERNAL_PAYMENT"))
        assertTrue(manifest.contains("android:protectionLevel=\"signature\""))
    }

    @Test
    fun `business initiation stays signature protected and world control requires shell privilege`() {
        assertTrue(manifest.contains("com.dynamicworld.payment.INITIATE"))
        assertTrue(manifest.contains("android:permission=\"com.dynamicworld.permission.INTERNAL_PAYMENT\""))
        assertTrue(manifest.contains("com.dynamicworld.payment.RESET"))
        assertTrue(manifest.contains("com.dynamicworld.payment.TIME_ADVANCE"))
        assertFalse(manifest.contains("org.osnative.permission.BENCH_CONTROL"))
        assertFalse(manifest.contains("com.dynamicworld.payment.APP_FUNCTION"))
        listOf(".receiver.PaymentInitiateReceiver", ".receiver.PaymentRefundReceiver", ".receiver.PaymentWithdrawReceiver").forEach { name ->
            assertTrue(component("receiver", name).getAttributeNS(ANDROID, "permission") ==
                "com.dynamicworld.permission.INTERNAL_PAYMENT")
        }
        listOf(".receiver.CommandReceiver", ".receiver.PaymentWorldEventReceiver").forEach { name ->
            assertTrue(component("receiver", name).getAttributeNS(ANDROID, "permission") == "android.permission.DUMP")
        }
    }

    @Test
    fun `truth provider permits shell readback and cannot grant private snapshots to ordinary apps`() {
        val provider = component("provider", ".PaymentProvider")
        assertTrue(provider.getAttributeNS(ANDROID, "authorities") == "com.dynamicworld.payment.provider")
        assertTrue(provider.getAttributeNS(ANDROID, "permission") == "android.permission.DUMP")
        assertTrue(provider.getAttributeNS(ANDROID, "exported") == "true")
        assertTrue(provider.getAttributeNS(ANDROID, "grantUriPermissions") == "false")
    }

    @Test
    fun `payment database is excluded from Android backup`() {
        assertTrue(manifest.contains("android:allowBackup=\"false\""))
    }

    @Test
    fun `merchant handoff opens payment in its own reusable task`() {
        val activity = component("activity", ".MainActivity")
        assertEquals("singleTask", activity.getAttributeNS(ANDROID, "launchMode"))
        assertEquals("com.dynamicworld.payment", activity.getAttributeNS(ANDROID, "taskAffinity"))
    }
}
