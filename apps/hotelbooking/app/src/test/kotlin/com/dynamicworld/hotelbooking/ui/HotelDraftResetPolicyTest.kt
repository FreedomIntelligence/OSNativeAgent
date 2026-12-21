package com.dynamicworld.hotelbooking.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HotelDraftResetPolicyTest {
    @Test
    fun coldStartMayRestoreOnlyTheCurrentEpisodeDraft() {
        assertTrue(mayRestoreGuiDraft(12L, -1L, 12L, resetInProgress = false))
        assertTrue(mayRestoreGuiDraft(12L, 12L, 12L, resetInProgress = false))
        assertFalse(mayRestoreGuiDraft(12L, 13L, 13L, resetInProgress = false))
        assertFalse(mayRestoreGuiDraft(12L, -1L, 13L, resetInProgress = false))
        assertFalse(mayRestoreGuiDraft(12L, -1L, 12L, resetInProgress = true))
    }

    @Test
    fun pendingDraftWriteCannotCrossAResetFence() {
        assertTrue(mayPersistGuiDraft(21L, 21L, resetInProgress = false))
        assertFalse(mayPersistGuiDraft(21L, 22L, resetInProgress = false))
        assertFalse(mayPersistGuiDraft(21L, 21L, resetInProgress = true))
        assertFalse(mayPersistGuiDraft(-1L, -1L, resetInProgress = false))
    }
}
