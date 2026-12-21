package org.osnative.agent.gui

/** The source of an ordinary form value, independent of transport and UI code. */
data class FormFillEntry(val nodeHandle: String, val text: String?, val profileField: String?)

object FormFillPolicy {
    /** Empty/batch are legacy replace aliases; advertise only replace/append. */
    fun mode(value: String, batchOrSaved: Boolean): String {
        val normalized = when (value) {
            "", "batch" -> "replace"
            "replace", "append" -> value
            else -> throw IllegalArgumentException("mode must be replace or append; omit it to replace")
        }
        require(!batchOrSaved || normalized == "replace") { "batch and saved-field fills use replace mode" }
        return normalized
    }

    fun normalize(entry: FormFillEntry): FormFillEntry {
        val field = entry.profileField?.takeIf { it.isNotBlank() }
        return entry.copy(text = if (field != null && entry.text == "") null else entry.text, profileField = field)
    }

    fun hasSingleInput(nodeHandle: String?, text: String?, profileField: String?): Boolean =
        !nodeHandle.isNullOrEmpty() || !text.isNullOrEmpty() || !profileField.isNullOrEmpty()

    fun validate(entries: List<FormFillEntry>, availableFields: Set<String>): List<String> {
        require(entries.size in 1..8) { "fill requires 1..8 entries" }
        require(entries.map { it.nodeHandle }.distinct().size == entries.size) { "fill targets must be distinct" }
        for (entry in entries) {
            require(Regex("^node_[1-9][0-9]*$").matches(entry.nodeHandle)) { "invalid node_handle" }
            require((entry.text != null) != (entry.profileField != null)) { "supply exactly one of text or profile_field for each input" }
            if (entry.profileField != null) {
                require(entry.profileField in availableFields) { "saved field is unavailable; list saved field names first" }
            }
        }
        return entries.mapNotNull { it.profileField }.distinct()
    }
}
