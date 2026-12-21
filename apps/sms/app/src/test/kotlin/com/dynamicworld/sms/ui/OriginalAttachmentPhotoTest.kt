package com.dynamicworld.sms.ui

import com.dynamicworld.sms.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OriginalAttachmentPhotoTest {
    @Test
    fun trustedScopedHandlesResolveExactOriginalPhotos() {
        assertEquals(
            R.drawable.messages_room_atlas_generated,
            originalAttachmentPhoto("file_priya_room_atlas")?.drawableRes,
        )
        assertEquals(
            "atlas_lounge",
            originalAttachmentPhoto("file_priya_breakout_lounge")?.assetKey,
        )
    }

    @Test
    fun filenameOrUnknownHandleCannotResolveBundledPhoto() {
        assertNull(originalAttachmentPhoto("room-atlas.jpg"))
        assertNull(originalAttachmentPhoto("remote_user_file_42"))
        assertNull(originalAttachmentPhoto(""))
    }
}
