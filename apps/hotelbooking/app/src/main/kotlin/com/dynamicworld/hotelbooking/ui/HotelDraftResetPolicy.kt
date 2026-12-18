package com.dynamicworld.hotelbooking.ui

/** Pure reset-fence policy shared by GUI draft restore and persistence. */
internal fun mayPersistGuiDraft(
    expectedGeneration: Long,
    currentGeneration: Long?,
    resetInProgress: Boolean,
): Boolean =
    expectedGeneration >= 0L &&
        currentGeneration == expectedGeneration &&
        !resetInProgress

internal fun mayRestoreGuiDraft(
    restoreGeneration: Long,
    uiGeneration: Long,
    currentGeneration: Long?,
    resetInProgress: Boolean,
): Boolean =
    mayPersistGuiDraft(restoreGeneration, currentGeneration, resetInProgress) &&
        (uiGeneration < 0L || uiGeneration == restoreGeneration)
