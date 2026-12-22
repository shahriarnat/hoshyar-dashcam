package com.phanoos.hoshyardashcam

import com.phanoos.hoshyardashcam.data.isWrongFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WrongFileTest {
    private val mb = 1024L * 1024

    @Test
    fun `the video itself is accepted`() {
        assertFalse(isWrongFile(100 * mb, "mp4", 0, 100 * mb))
        assertFalse(isWrongFile(100 * mb, null, 0, 0)) // size not in the camera's list
        assertFalse(isWrongFile(-1, "octet-stream", 0, 100 * mb)) // camera sends no length
        assertFalse(isWrongFile(97 * mb, "mp4", 0, 100 * mb)) // rounded size in the list
        assertFalse(isWrongFile(100 * mb, "mp4", 40 * mb, 100 * mb)) // resume not supported: starts again
        assertFalse(isWrongFile(100 * mb, "html", 0, 0)) // camera with a careless content type
    }

    @Test
    fun `a web page of another device is refused`() {
        assertTrue(isWrongFile(600, "html", 0, 100 * mb))
        assertTrue(isWrongFile(600, "html", 0, 0))
        assertTrue(isWrongFile(-1, "html", 40 * mb, 0))
        assertTrue(isWrongFile(600, "plain", 0, 100 * mb))
        assertTrue(isWrongFile(600, null, 40 * mb, 0))
    }
}