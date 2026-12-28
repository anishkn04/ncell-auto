package com.ncell.mod.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import android.widget.ImageView
import com.ncell.mod.core.Async
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Tiny zero-dependency remote Bitmap loader with a 4 MB in-memory LRU cache,
 * downsampling (`inSampleSize`), HTTPS-only guard, and stale-View tag protection.
 */
object RemoteImage {
    private const val MAX_BYTES = 2 * 1024 * 1024 // 2 MB cap per image
    private const val TAG_KEY = 0x5F4E434C // unique tag id ("_NCL")

    private val cache = object : LruCache<String, Bitmap>(4 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    fun load(
        target: ImageView,
        rawUrl: String?,
        maxW: Int,
        maxH: Int,
        onResult: ((Boolean) -> Unit)? = null,
    ) {
        val url = rawUrl?.trim().orEmpty()
        if (!url.startsWith("https://")) {
            onResult?.invoke(false)
            return
        }
        val key = "$url#${maxW}x$maxH"
        target.setTag(TAG_KEY, key)

        cache.get(key)?.let { cached ->
            target.setImageBitmap(cached)
            onResult?.invoke(true)
            return
        }

        Async.run(
            work = { fetchScaled(url, maxW, maxH) },
            onSuccess = { bmp ->
                if (bmp != null) cache.put(key, bmp)
                if (target.getTag(TAG_KEY) != key) return@run
                if (bmp != null) {
                    target.alpha = 0f
                    target.setImageBitmap(bmp)
                    target.animate().alpha(1f).setDuration(160L).setInterpolator(Anim.appleEase).start()
                    onResult?.invoke(true)
                } else {
                    onResult?.invoke(false)
                }
            },
            onError = {
                if (target.getTag(TAG_KEY) == key) onResult?.invoke(false)
            },
        )
    }

    private fun fetchScaled(url: String, maxW: Int, maxH: Int): Bitmap? {
        val conn = (URL(url).openConnection() as? HttpURLConnection) ?: return null
        conn.connectTimeout = 5_000
        conn.readTimeout = 8_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("Accept", "image/*")
        return try {
            if (conn.responseCode !in 200..299) return null
            val bytes = conn.inputStream.use { input ->
                val out = ByteArrayOutputStream(16 * 1024)
                val buf = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n <= 0) break
                    total += n
                    if (total > MAX_BYTES) return null
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
            if (bytes.isEmpty()) return null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

            var sample = 1
            while ((bounds.outWidth / (sample * 2)) >= maxW && (bounds.outHeight / (sample * 2)) >= maxH) {
                sample *= 2
            }
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        } catch (_: Throwable) {
            null
        } finally {
            conn.disconnect()
        }
    }
}
