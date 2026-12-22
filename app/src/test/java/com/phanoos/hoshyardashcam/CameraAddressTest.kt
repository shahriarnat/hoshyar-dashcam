package com.phanoos.hoshyardashcam

import com.phanoos.hoshyardashcam.net.CameraAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CameraAddressTest {
    @Test
    fun singleAddresses() {
        assertEquals(listOf("192.168.0.1"), CameraAddress.expand(" 192.168.0.1 "))
        assertEquals(listOf("192.168.0.1:8080"), CameraAddress.expand("http://192.168.0.1:8080/index"))
        assertEquals(listOf("192.168.0.7"), CameraAddress.expand("192.168.0.7/32"))
        assertEquals(emptyList<String>(), CameraAddress.expand("  "))
        assertEquals(emptyList<String>(), CameraAddress.expand(null))
    }

    @Test
    fun persianAndArabicDigits() {
        assertEquals(listOf("192.168.0.1"), CameraAddress.expand("۱۹۲٫۱۶۸٫۰٫۱"))
        assertEquals(listOf("192.168.0.1"), CameraAddress.expand("١٩٢.١٦٨.٠.١"))
    }

    @Test
    fun wholeNetworkStartsWithTheUsualCameraAddresses() {
        for (typed in listOf("192.168.0.0/24", "192.168.0.1/24", "192.168.0.x", "192.168.0.*", "192.168.0.0", "192.168.0.0/16")) {
            val all = CameraAddress.expand(typed)
            assertEquals(typed, 254, all.toSet().size)
            assertEquals(typed, listOf("192.168.0.1", "192.168.0.254", "192.168.0.2"), all.take(3))
            assertTrue(CameraAddress.isRange(typed))
        }
        assertFalse(CameraAddress.isRange("192.168.0.1"))
    }

    @Test
    fun smallerRanges() {
        assertEquals((1..6).map { "10.0.0.$it" }, CameraAddress.expand("10.0.0.0/29"))
        assertEquals(listOf("10.0.0.5", "10.0.0.6", "10.0.0.7"), CameraAddress.expand("10.0.0.5-7"))
        assertEquals(listOf("10.0.0.5", "10.0.0.6"), CameraAddress.expand("10.0.0.5-10.0.0.6"))
    }

    @Test
    fun subnetOfPhone() {
        assertEquals(254, CameraAddress.subnetOf("192.168.0.23").size)
        assertEquals(emptyList<String>(), CameraAddress.subnetOf(null))
    }
}