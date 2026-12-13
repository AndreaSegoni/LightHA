package home.kiosk

import android.graphics.BitmapFactory
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * Live video from HA's MJPEG proxy (`/api/camera_proxy_stream/<camera>`). It takes the same short-lived token as the
 * snapshot in `entity_picture`, needs no admin and no stream integration, and works on Android 5: HA sends real video
 * for cameras with an MJPEG/RTSP source and a fast still loop for the rest.
 */
fun streamUrl(base: String, entityPicture: String): String? {
    if (entityPicture.isEmpty() || entityPicture == "null" || "/api/camera_proxy/" !in entityPicture) return null
    return base.trimEnd('/') + entityPicture.replace("/api/camera_proxy/", "/api/camera_proxy_stream/")
}

private val streamHttp = OkHttpClient.Builder().readTimeout(20, TimeUnit.SECONDS).connectTimeout(10, TimeUnit.SECONDS).build()

/** Reads one multipart/x-mixed-replace MJPEG stream; [onFrame] gets each JPEG. Returns when the stream ends. */
class MjpegReader(input: InputStream) {
    private val input = BufferedInputStream(input, 64 * 1024)

    /** The next JPEG, or null at the end of the stream. Uses Content-Length when the part has one, else the JPEG markers. */
    fun next(): ByteArray? {
        var length = -1
        // Part headers: skip the boundary and blank lines, read until the blank line after the headers.
        var sawHeader = false
        while (true) {
            val line = readLine() ?: return null
            if (line.isEmpty()) { if (sawHeader) break else continue }
            if (line.startsWith("--")) continue
            val colon = line.indexOf(':')
            if (colon > 0) {
                sawHeader = true
                if (line.substring(0, colon).trim().equals("content-length", ignoreCase = true)) length = line.substring(colon + 1).trim().toIntOrNull() ?: -1
            } else if (line.length >= 2 && line[0].code == 0xFF && line[1].code == 0xD8) {
                return null // no headers at all: not a stream we understand
            }
        }
        return if (length > 0) readExactly(length) else readJpeg()
    }

    private fun readLine(): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            sb.append(b.toChar())
            if (sb.length > 1024) return sb.toString() // binary garbage: give up on this line
        }
    }

    private fun readExactly(n: Int): ByteArray? {
        val buf = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(buf, off, n - off)
            if (r < 0) return null
            off += r
        }
        return buf
    }

    /** From the start-of-image marker to the end-of-image marker. */
    private fun readJpeg(): ByteArray? {
        var prev = -1
        while (true) { // find FF D8
            val b = input.read()
            if (b < 0) return null
            if (prev == 0xFF && b == 0xD8) break
            prev = b
        }
        val out = ByteArrayOutputStream(64 * 1024).apply { write(0xFF); write(0xD8) }
        prev = -1
        while (true) {
            val b = input.read()
            if (b < 0) return null
            out.write(b)
            if (prev == 0xFF && b == 0xD9) return out.toByteArray()
            prev = b
        }
    }
}

/** Decodes a JPEG downsampled to about [maxPx] wide. */
fun decodeFrame(bytes: ByteArray, maxPx: Int): ImageBitmap? = runCatching {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= maxPx) sample *= 2
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })?.asImageBitmap()
}.getOrNull()

/**
 * Streams [camId] live while the app is on screen, at most [maxFps] decoded frames a second (0 = all of them).
 * Keeps the last frame across reconnects. If the stream keeps failing, falls back to a snapshot every [fallbackMs]
 * for a minute, then tries live again.
 */
@Composable
fun rememberLiveFrame(camId: String, entityPicture: String, base: String, maxPx: Int, maxFps: Int, fallbackMs: Long): ImageBitmap? {
    val picture by rememberUpdatedState(entityPicture)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return produceState<ImageBitmap?>(null, camId, maxPx, maxFps, lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var failures = 0
            while (true) {
                val url = streamUrl(base, picture)
                if (url == null) { delay(2_000); continue }
                var frames = 0
                val ok = runCatching {
                    withContext(Dispatchers.IO) {
                        streamHttp.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                            if (!resp.isSuccessful) error("HTTP ${resp.code}")
                            val reader = MjpegReader(resp.body!!.byteStream())
                            val minGap = if (maxFps > 0) 1000L / maxFps else 0L
                            var last = 0L
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val jpeg = reader.next() ?: break
                                val now = System.currentTimeMillis()
                                if (now - last < minGap) continue // read but skip: keeps up with the stream on slow tablets
                                last = now
                                decodeFrame(jpeg, maxPx)?.let { value = it; frames++ }
                            }
                        }
                    }
                }.isSuccess
                failures = if (ok && frames > 0) 0 else failures + 1
                if (failures >= 3) {
                    // Live keeps failing (old HA, proxy, camera off): snapshots for a minute, then try again.
                    val until = System.currentTimeMillis() + 60_000
                    while (System.currentTimeMillis() < until) {
                        snapshotUrl(base, picture, System.currentTimeMillis())?.let { fetchImage(it, maxPx) }?.let { value = it }
                        delay(fallbackMs)
                    }
                    failures = 0
                } else delay(if (ok) 500L else 3_000L)
            }
        }
    }.value
}
