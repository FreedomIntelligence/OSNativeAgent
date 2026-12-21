package org.osnative.agent.gui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SensitiveInputPolicyTest {
    @Test
    fun frameworkResourceNamespaceIsNotAnIdentityNumber() {
        assertFalse(SensitiveInputPolicy.matches("02", "", "android:id/numberpicker_input", false))
        assertFalse(SensitiveInputPolicy.matches("30", "Brightness", "com.example:id/number_input", false))
    }

    @Test
    fun actualSensitiveLabelsAndResourceNamesStayProtected() {
        for (resource in listOf("id_number", "card_number", "password", "otp", "cvv")) {
            assertTrue(SensitiveInputPolicy.matches("", "", "com.example:id/$resource", false))
        }
        for (label in listOf("身份证号码", "验证码", "ID number", "Card number", "Password")) {
            assertTrue(SensitiveInputPolicy.matches(label, "", "android:id/numberpicker_input", false))
            assertTrue(SensitiveInputPolicy.matches("", label, "", false))
        }
        assertTrue(SensitiveInputPolicy.matches("", "", "", true))
    }
}
