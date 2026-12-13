package home.kiosk

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class LiveCameraTest {
    private val jpegA = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 1, 2, 3, 0xFF.toByte(), 0xD9.toByte())
    private val jpegB = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 9, 0xFF.toByte(), 0xD9.toByte())

    private fun part(out: ByteArrayOutputStream, jpeg: ByteArray, withLength: Boolean) {
        out.write("--frame\r\nContent-Type: image/jpeg\r\n".toByteArray())
        if (withLength) out.write("Content-Length: ${jpeg.size}\r\n".toByteArray())
        out.write("\r\n".toByteArray()); out.write(jpeg); out.write("\r\n".toByteArray())
    }

    @Test fun readsFramesWithAndWithoutContentLength() {
        val out = ByteArrayOutputStream()
        part(out, jpegA, withLength = true)
        part(out, jpegB, withLength = false)
        val r = MjpegReader(ByteArrayInputStream(out.toByteArray()))
        assertArrayEquals(jpegA, r.next())
        assertArrayEquals(jpegB, r.next())
        assertNull(r.next())
    }

    @Test fun streamUrlFromEntityPicture() {
        assertEquals("http://ha:8123/api/camera_proxy_stream/camera.esterna?token=abc",
            streamUrl("http://ha:8123/", "/api/camera_proxy/camera.esterna?token=abc"))
        assertNull(streamUrl("http://ha:8123", ""))
    }
}
