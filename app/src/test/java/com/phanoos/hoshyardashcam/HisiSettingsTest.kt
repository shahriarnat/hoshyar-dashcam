package com.phanoos.hoshyardashcam

import com.phanoos.hoshyardashcam.cam.HisiCam
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

class HisiSettingsTest {
    @get:Rule
    internal val skip = SkipReservedPorts()

    @Test
    fun settingsAreReadAndChanged() = runBlocking {
        FakeHisi("127.0.0.93", emptyList(), emptyList()).use { fake ->
            val cam = HisiCam("127.0.0.93") { null }
            val all = cam.settings().associateBy { it.key }
            // Exactly the ones this camera has, the others are refused.
            assertEquals(fake.values.keys, all.keys)
            assertEquals(listOf("1MIN", "2MIN", "3MIN"), all["Rec_Split_Time"]!!.options.map { it.value })
            assertEquals("LOW", all["GSR_SENSITIVITY"]!!.current)
            // A switch without a list of values.
            assertEquals(listOf("0" to "Off", "1" to "On"), all["AUDIO"]!!.options.map { it.value to it.label })
            assertEquals(listOf("OFF" to "Off", "ON" to "On"), all["WDR"]!!.options.map { it.value to it.label })

            assertTrue(cam.applySetting("AUDIO", "0"))
            assertEquals("0", fake.values["AUDIO"])
            // Only possible while the camera does not record; it has to record again afterwards.
            assertTrue(cam.applySetting("MEDIAMODE", "1920X1080P30"))
            assertEquals("1920X1080P30", fake.values["MEDIAMODE"])
            assertTrue(fake.recording)
            assertFalse(cam.applySetting("ADAS", "1"))
            assertTrue(fake.recording)
        }
    }
}