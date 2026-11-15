package com.victoragbara.imno_phone_receiver

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class RtspAddressTest {
    @Test
    fun addsSchemeToHostAndPath() {
        assertEquals(
            "rtsp://192.168.1.50:8554/live",
            RtspAddress.normalize("192.168.1.50:8554/live")
        )
    }

    @Test
    fun preservesValidRtspUrl() {
        assertEquals(
            "rtsp://192.168.1.50:554/stream",
            RtspAddress.normalize("rtsp://192.168.1.50:554/stream")
        )
    }

    @Test
    fun rejectsOtherSchemesAndMalformedAddresses() {
        assertNull(RtspAddress.normalize("http://192.168.1.50/video"))
        assertNull(RtspAddress.normalize("://"))
        assertNull(RtspAddress.normalize("rtsp://:8554/live"))
        assertNull(RtspAddress.normalize("rtsp://192.168.1.50:70000/live"))
    }

    @Test
    fun rejectsBlankInput() {
        assertNull(RtspAddress.normalize("   "))
    }
}
