package com.dynamicworld.smarthome.ui

import com.dynamicworld.smarthome.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PorchCameraSceneTest {
    @Test
    fun canonicalPackageEventSelectsPackageFrame() {
        val media = porchCameraMedia("Package delivered")

        assertEquals(R.drawable.smarthome_front_porch_package_generated, media.drawableRes)
        assertEquals("front_porch_package", media.assetKey)
        assertTrue(media.contentDescription.contains("package delivered"))
    }

    @Test
    fun canonicalPersonEventSelectsPersonFrameWithoutIdentityClaim() {
        val media = porchCameraMedia("Person detected")

        assertEquals(R.drawable.smarthome_front_porch_person_generated, media.drawableRes)
        assertEquals("front_porch_person", media.assetKey)
        assertEquals(
            "Doorbell camera still: person detected at the front porch",
            media.contentDescription,
        )
    }

    @Test
    fun unknownEventUsesNeutralDescription() {
        val media = porchCameraMedia("Motion detected")

        assertEquals(R.drawable.smarthome_front_porch_package_generated, media.drawableRes)
        assertEquals("front_porch_default", media.assetKey)
        assertEquals("Doorbell camera view of the front porch", media.contentDescription)
    }
}
