package imbored.luna.station.station

import android.content.Context
import android.net.http.HttpResponseCache
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import javax.net.ssl.HttpsURLConnection
import kotlin.concurrent.thread

/**
 * Her portrait's files, fetched by the app for its WebView (ui/PortraitView.kt). The WebView
 * doesn't know Luna's authority, so every connection it makes itself is refused once before it
 * goes ahead; the app's own HTTPS trusts that authority from the start, and only that one.
 *
 * One of these per open portrait: its connections are kept and used again, and [close] ends them.
 */
class PortraitFiles(context: Context, private val p: Pairing) {
    private val app = context.applicationContext
    // one for all of them (a new one each time couldn't share connections), made off the main thread
    private val trust by lazy { LunaCa.socketFactory(p.ca) }
    private val live = ConcurrentHashMap.newKeySet<HttpsURLConnection>()
    @Volatile private var closed = false
    @Volatile private var pauseUntil = 0L
    private val pairings = forgotten       // Forget since then: this portrait is the old pairing's

    /** What Luna answered. [body] must be closed; [cached]: it came from this device, not from her. */
    class Reply(
        val status: Int, val reason: String, val type: String, val charset: String?,
        val headers: Map<String, String>, val body: InputStream, val cached: Boolean,
    )

    /**
     * GET one file. The caller has checked that [url] is Luna's own address and port. Blocks, so
     * never on the main thread. Throws when she can't be reached or her certificate doesn't check
     * out, and then also straight away for the next few seconds: a page has a hundred files, and
     * waiting out each of them in turn would keep the reason off the screen.
     */
    fun get(url: String, asked: Map<String, String>): Reply {
        if (closed || pairings != forgotten) throw IOException("the portrait was closed")
        if (SystemClock.elapsedRealtime() < pauseUntil) throw IOException("the last file failed a moment ago")
        installCache(app, pairings)
        val conn = URL(url).openConnection() as HttpsURLConnection
        live += conn
        try {
            conn.sslSocketFactory = trust
            conn.connectTimeout = 5000
            conn.readTimeout = 10000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("Cookie", "${StationClient.COOKIE}=${p.token}")
            asked.forEach { (k, v) -> if (k.lowercase() in FORWARDED) conn.setRequestProperty(k, v) }
            val status = conn.responseCode
            if (status < 100) throw IOException("not an HTTP answer")
            val stream = (if (status >= 400) conn.errorStream else conn.inputStream) ?: ByteArray(0).inputStream()
            val (type, charset) = splitType(conn.contentType)
            val fields = conn.headerFields.filterKeys { it != null }
            if (closed) throw IOException("the portrait was closed")
            return Reply(
                status, conn.responseMessage.orEmpty().ifEmpty { if (status < 400) "OK" else "Error" }, type, charset,
                headers = fields.filterKeys { it.lowercase() !in DROPPED && !it.startsWith("X-Android-") }.mapValues { it.value.joinToString(", ") },
                body = Body(stream, conn),
                cached = conn.getHeaderField("X-Android-Response-Source").orEmpty().startsWith("CACHE"),
            )
        } catch (e: Exception) {
            live -= conn
            conn.disconnect()
            if (!closed) pauseUntil = SystemClock.elapsedRealtime() + PAUSE_MS
            throw e
        }
    }

    /** The portrait closed: ends whatever is still loading. Closing a TLS connection is network, so not here on the main thread. */
    fun close() {
        closed = true
        thread(name = "portrait-close") {
            live.forEach { runCatching { it.disconnect() } }
            live.clear()
            runCatching { HttpResponseCache.getInstalled()?.flush() }     // so it's still there after a restart
        }
    }

    private inner class Body(stream: InputStream, private val conn: HttpsURLConnection) : FilterInputStream(stream) {
        // The WebView takes this for the file's whole size when a request has a Range; 0 is "don't know".
        override fun available() = 0
        override fun read() = guarded { super.read() }
        override fun read(b: ByteArray, off: Int, len: Int) = guarded { super.read(b, off, len) }
        override fun close() {
            live -= conn
            // not disconnect(): read to the end, the connection serves the next file
            runCatching { super.close() }
        }

        // Ended from another thread (the portrait closed, or Forget emptied the cache under it), a
        // read can fail with more than an IOException, and the WebView takes the app down for those.
        private inline fun guarded(step: () -> Int): Int = try {
            step()
        } catch (e: RuntimeException) {
            throw IOException("the file was cut off", e)
        }
    }

    companion object {
        private const val TAG = "LunaPortrait"
        private const val PAUSE_MS = 5000L
        private const val CACHE_BYTES = 128L * 1024 * 1024
        private val FORWARDED = setOf("accept", "cache-control", "pragma", "range")
        // The type goes to the WebView by itself (twice confuses it), the next three are about this
        // one connection, and the token's cookie is only ever set by PortraitView.
        private val DROPPED = setOf("content-type", "connection", "keep-alive", "transfer-encoding", "set-cookie")
        private val cacheLock = Any()
        @Volatile private var forgotten = 0       // how many times Forget emptied the cache

        /** "text/html; charset=utf-8" as the WebView wants it: the type, and the charset if there is one. */
        fun splitType(header: String?): Pair<String, String?> {
            val parts = header.orEmpty().split(';').map { it.trim() }
            val charset = parts.drop(1).firstOrNull { it.startsWith("charset=", ignoreCase = true) }
                ?.substringAfter('=')?.trim('"', ' ')?.ifEmpty { null }
            return parts[0].ifEmpty { "application/octet-stream" } to charset
        }

        private fun cacheDir(context: Context) = File(context.cacheDir, "portrait")

        /**
         * What the WebView's own cache did for her model, which is megabytes: it's kept for as long
         * as she says (an hour). For the whole app, but everything else asks her for no caching.
         */
        private fun installCache(context: Context, pairings: Int) {
            synchronized(cacheLock) {
                if (pairings != forgotten || HttpResponseCache.getInstalled() != null) return
                try {
                    HttpResponseCache.install(cacheDir(context), CACHE_BYTES)
                } catch (e: IOException) {
                    Log.w(TAG, "no cache for the portrait's files: ${e.message}")     // it works, only slower
                }
            }
        }

        /** Forget: nothing of hers stays on the device. Not on the main thread. */
        fun clearCache(context: Context) {
            synchronized(cacheLock) {
                forgotten++                       // first, so a portrait still closing can't fill it again
                runCatching { HttpResponseCache.getInstalled()?.delete() }
                cacheDir(context).deleteRecursively()
            }
        }
    }
}
