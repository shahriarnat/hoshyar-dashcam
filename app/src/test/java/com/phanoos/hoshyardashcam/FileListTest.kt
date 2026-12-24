package com.phanoos.hoshyardashcam

import com.phanoos.hoshyardashcam.cam.appApiBytes
import com.phanoos.hoshyardashcam.cam.queryPath
import com.phanoos.hoshyardashcam.data.sameSize
import com.phanoos.hoshyardashcam.net.previewForLog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FileListTest {
    @Test
    fun appApiCamerasListSizesInKilobytes() {
        assertEquals(153_600L * 1024, appApiBytes(153_600))
        // No dashcam clip is larger than 4 GB: such a number can only be bytes.
        assertEquals(157_286_400L, appApiBytes(157_286_400))
        assertEquals(0L, appApiBytes(0))
        assertEquals(0L, appApiBytes(-1))
    }

    @Test
    fun downloadedFileIsRecognisedAlthoughTheCameraRoundsItsSize() {
        assertTrue(sameSize(300_000, 292 * 1024))
        assertTrue(sameSize(300_000, 293 * 1024))
        assertFalse(sameSize(150_000_000, 292 * 1024))
        // An exact size in the list is compared exactly.
        assertTrue(sameSize(300_001, 300_001))
        assertFalse(sameSize(300_000, 300_001))
        assertTrue("unknown size", sameSize(300_000, 0))
    }

    @Test
    fun pathsKeepTheirSlashesInRequests() {
        // Simple camera web servers do not decode %2F.
        assertEquals("/mnt/sdcard/front/a%20b.mp4", queryPath("/mnt/sdcard/front/a b.mp4"))
    }

    @Test
    fun passwordsAreLeftOutOfTheLog() {
        for (s in listOf(
            "var wifissid=\"Car\"; var wifikey=\"top;secret\";",
            "{\"ssid\":\"Car\",\"wifi_pwd\":\"secret\",\"uuid\":\"secret1\"}",
            "<SSID>Car</SSID><PASSPHRASE>secret</PASSPHRASE>",
            "Net.WIFI_AP.SSID=Car\nNet.WIFI_AP.CryptoKey=secret\n",
        )) {
            val line = previewForLog(s)
            assertFalse(line, "secret" in line)
            assertTrue(line, "Car" in line && '\n' !in line)
        }
    }
}
