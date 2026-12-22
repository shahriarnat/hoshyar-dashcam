package com.phanoos.hoshyardashcam

import com.phanoos.hoshyardashcam.net.hostOnly
import com.phanoos.hoshyardashcam.net.withUserInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class NetHelpersTest {
    @Test
    fun hostOnlyStripsPortAndScheme() {
        assertEquals("192.168.1.254", hostOnly("192.168.1.254"))
        assertEquals("127.0.0.1", hostOnly("127.0.0.1:8080"))
        assertEquals("192.168.0.1", hostOnly("http://192.168.0.1:80/cgi"))
    }

    @Test
    fun loginGoesIntoRtspUrl() {
        assertEquals("rtsp://admin:1234@192.168.1.254/xxx.mov", withUserInfo("rtsp://192.168.1.254/xxx.mov", "admin", "1234"))
        assertEquals("rtsp://admin:pw@10.0.0.1", withUserInfo("rtsp://10.0.0.1", "admin", "pw"))
    }

    @Test
    fun specialCharactersAreEncoded() {
        assertEquals(
            "rtsp://my%20user:p%40ss%3Aw%2Frd@192.168.1.254:554/live",
            withUserInfo("rtsp://192.168.1.254:554/live", "my user", "p@ss:w/rd"),
        )
    }

    @Test
    fun existingLoginAndEmptyUserAreLeftAlone() {
        assertEquals("rtsp://a:b@host/x", withUserInfo("rtsp://a:b@host/x", "admin", "1234"))
        assertEquals("rtsp://host/x", withUserInfo("rtsp://host/x", "", "1234"))
        // An "@" in the path is not a login.
        assertEquals("rtsp://u:p@host/a@b", withUserInfo("rtsp://host/a@b", "u", "p"))
    }
}
