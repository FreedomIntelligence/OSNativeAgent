package org.osnative.agent.profile

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class PersonalProfilePolicyTest {
    @After
    fun clearProtection() {
        PersonalProfileProtection.install(emptyList())
    }

    @Test
    fun exactFieldsPurposeDestinationAndFreshHandlesAreAccepted() {
        val result = PersonalProfilePolicy.validateFill(
            availableFields = setOf("full_name", "phone_number"),
            requestedFields = listOf("full_name", "phone_number"),
            purpose = "Prefill the replacement hotel booking form",
            destinationPackage = "com.dynamicworld.hotelbooking",
            bindings = listOf(
                ProfileFillBinding("phone_number", "node_12"),
                ProfileFillBinding("full_name", "node_11"),
            ),
        )

        assertEquals(listOf("full_name", "phone_number"), result.fieldNames)
        assertEquals(listOf("node_11", "node_12"), result.bindings.map(ProfileFillBinding::nodeHandle))
    }

    @Test
    fun missingUnknownOrReusedBindingsFailClosed() {
        val valid = listOf(ProfileFillBinding("full_name", "node_11"))
        val unavailable = assertThrows(IllegalArgumentException::class.java) {
            PersonalProfilePolicy.validateFill(
                setOf("full_name"), listOf("full_name", "phone_number"), "book hotel",
                "com.dynamicworld.hotelbooking", valid,
            )
        }
        assertTrue(unavailable.message.orEmpty().contains("system.personal_profile.list"))
        assertThrows(IllegalArgumentException::class.java) {
            PersonalProfilePolicy.validateFill(
                setOf("full_name", "phone_number"), listOf("full_name", "phone_number"), "book hotel",
                "com.dynamicworld.hotelbooking",
                listOf(
                    ProfileFillBinding("full_name", "node_11"),
                    ProfileFillBinding("phone_number", "node_11"),
                ),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            PersonalProfilePolicy.validateFill(
                setOf("full_name"), listOf("full_name"), "book hotel", "not-a-package", valid,
            )
        }
    }

    @Test
    fun installedProfileValuesAreMaskedFromAccessibilityText() {
        PersonalProfileProtection.install(listOf("Jordan Lee", "13800138000"))

        val redacted = PersonalProfileProtection.redact("Guest Jordan Lee, phone 13800138000")

        assertFalse(redacted.contains("Jordan Lee"))
        assertFalse(redacted.contains("13800138000"))
        assertEquals(2, Regex.escape("<redacted:PERSONAL_PROFILE>").toRegex().findAll(redacted).count())
        assertTrue(PersonalProfileProtection.contains("Jordan Lee"))
        assertFalse(PersonalProfileProtection.contains("unrelated app text"))
    }
}
