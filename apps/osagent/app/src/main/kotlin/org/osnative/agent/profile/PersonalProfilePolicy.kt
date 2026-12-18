package org.osnative.agent.profile

data class ProfileFillBinding(
    val fieldName: String,
    val nodeHandle: String,
)

data class ValidatedProfileFill(
    val fieldNames: List<String>,
    val purpose: String,
    val destinationPackage: String,
    val bindings: List<ProfileFillBinding>,
)

/** Pure fail-closed policy shared by the Android executor and JVM tests. */
object PersonalProfilePolicy {
    fun validateFill(
        availableFields: Set<String>,
        requestedFields: List<String>,
        purpose: String,
        destinationPackage: String,
        bindings: List<ProfileFillBinding>,
    ): ValidatedProfileFill {
        require(requestedFields.size in 1..MAX_FIELDS) { "profile fields count must be 1..$MAX_FIELDS" }
        require(requestedFields.distinct().size == requestedFields.size) { "profile fields must not contain duplicates" }
        require(requestedFields.all(FIELD_NAME::matches)) { "profile field name is invalid" }
        val missing = requestedFields.filterNot(availableFields::contains)
        require(missing.isEmpty()) {
            "profile fields are unavailable: ${missing.joinToString(",")}; " +
                "call system.personal_profile.list and copy field_name exactly"
        }

        val boundedPurpose = purpose.trim()
        require(boundedPurpose.isNotEmpty() && boundedPurpose.length <= 500) { "profile purpose must contain 1..500 characters" }
        val boundedPackage = destinationPackage.trim()
        require(PACKAGE_NAME.matches(boundedPackage)) { "destination_package is invalid" }

        require(bindings.size == requestedFields.size) { "every requested field requires one UI binding" }
        require(bindings.map(ProfileFillBinding::fieldName).distinct().size == bindings.size) { "profile bindings must not repeat fields" }
        require(bindings.map(ProfileFillBinding::nodeHandle).distinct().size == bindings.size) { "profile bindings must not repeat node handles" }
        require(bindings.all { FIELD_NAME.matches(it.fieldName) && NODE_HANDLE.matches(it.nodeHandle) }) { "profile binding is invalid" }
        require(bindings.map(ProfileFillBinding::fieldName).toSet() == requestedFields.toSet()) {
            "profile bindings must exactly match the requested fields"
        }
        val byField = bindings.associateBy(ProfileFillBinding::fieldName)
        return ValidatedProfileFill(
            fieldNames = requestedFields.toList(),
            purpose = boundedPurpose,
            destinationPackage = boundedPackage,
            bindings = requestedFields.map { byField.getValue(it) },
        )
    }

    private const val MAX_FIELDS = 8
    private val FIELD_NAME = Regex("^[a-z][a-z0-9_]{0,63}$")
    private val NODE_HANDLE = Regex("^node_[1-9][0-9]*$")
    private val PACKAGE_NAME = Regex("^[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+$")
}

/**
 * Exact synthetic values remain inside the Adapter process. Accessibility text
 * and matching screenshot nodes are masked before they cross the model plane.
 */
object PersonalProfileProtection {
    @Volatile private var protectedValues: List<String> = emptyList()

    fun install(values: Collection<String>) {
        protectedValues = values
            .map(String::trim)
            .filter { it.length >= 4 }
            .distinct()
            .sortedByDescending(String::length)
    }

    fun redact(input: String): String {
        var output = input
        for (value in protectedValues) {
            output = Regex(Regex.escape(value), RegexOption.IGNORE_CASE)
                .replace(output, "<redacted:PERSONAL_PROFILE>")
        }
        return output
    }

    fun contains(input: String): Boolean = redact(input) != input
}
