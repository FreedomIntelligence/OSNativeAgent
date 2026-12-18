package com.dynamicworld.sms.domain

/** Bounded cross-App entity identity carried as provenance, never message text. */
object MessageEntityReferencePolicy {
    private val safeReference = Regex("[A-Za-z0-9_.:-]{1,160}")

    fun normalize(raw: String?): String = raw.orEmpty().trim()
        .takeIf(safeReference::matches)
        .orEmpty()
}
