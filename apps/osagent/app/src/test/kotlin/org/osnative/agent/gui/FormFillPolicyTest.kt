package org.osnative.agent.gui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class FormFillPolicyTest {
    @Test fun fillModeNeverSilentlyConvertsAnInvalidModeOrAppendsSavedData() {
        assertEquals("replace", FormFillPolicy.mode("", true))
        assertEquals("replace", FormFillPolicy.mode("replace", true))
        assertEquals("replace", FormFillPolicy.mode("batch", true))
        assertEquals("append", FormFillPolicy.mode("append", false))
        for (mode in listOf("fill", "unknown")) {
            assertThrows(IllegalArgumentException::class.java) { FormFillPolicy.mode(mode, false) }
        }
        assertThrows(IllegalArgumentException::class.java) { FormFillPolicy.mode("append", true) }
    }
    @Test fun normalizesEmptyTransportAlternativesWithoutLosingLiteralClear() {
        assertEquals(FormFillEntry("node_1", null, "full_name"), FormFillPolicy.normalize(FormFillEntry("node_1", "", "full_name")))
        assertEquals(FormFillEntry("node_1", "", null), FormFillPolicy.normalize(FormFillEntry("node_1", "", "")))
        assertEquals(false, FormFillPolicy.hasSingleInput("", "", ""))
        assertEquals(true, FormFillPolicy.hasSingleInput("node_1", "", ""))
        assertThrows(IllegalArgumentException::class.java) {
            FormFillPolicy.validate(listOf(FormFillPolicy.normalize(FormFillEntry("node_1", "literal", "full_name"))), setOf("full_name"))
        }
    }

    @Test fun enforcesArrayBoundsOnDeviceWithoutModelSchemaKeywords() {
        val eight = (1..8).map { FormFillEntry("node_$it", "value", null) }
        assertEquals(emptyList<String>(), FormFillPolicy.validate(eight, emptySet()))
        assertThrows(IllegalArgumentException::class.java) {
            FormFillPolicy.validate(emptyList(), emptySet())
        }
        assertThrows(IllegalArgumentException::class.java) {
            FormFillPolicy.validate(eight + FormFillEntry("node_9", "value", null), emptySet())
        }
    }
    @Test fun supportsLiteralAndSavedValuesInOneForm() {
        assertEquals(listOf("full_name"), FormFillPolicy.validate(listOf(
            FormFillEntry("node_1", "ordinary notes", null),
            FormFillEntry("node_2", null, "full_name"),
            FormFillEntry("node_3", null, "full_name"),
        ), setOf("full_name")))
    }

    @Test fun rejectsConflictingOrAbsentSourcesAndDuplicateTargets() {
        for (entries in listOf(
            listOf(FormFillEntry("node_1", "text", "full_name")),
            listOf(FormFillEntry("node_1", null, null)),
            listOf(FormFillEntry("node_1", null, "missing")),
            listOf(FormFillEntry("node_1", "a", null), FormFillEntry("node_1", "b", null)),
        )) assertThrows(IllegalArgumentException::class.java) { FormFillPolicy.validate(entries, setOf("full_name")) }
        assertEquals(emptyList<String>(), FormFillPolicy.validate(listOf(FormFillEntry("node_1", "", null)), emptySet()))
    }
}
