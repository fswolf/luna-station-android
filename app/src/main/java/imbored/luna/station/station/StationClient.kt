package imbored.luna.station.station

import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URL
import java.security.cert.X509Certificate
import org.json.JSONObject
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

/**
 * Talks to Luna's station server (web/station.py). Blocking: call it off the main thread.
 *
 * Plain HttpURLConnection for now; the turn loop in the next phase may move to OkHttp.
 */
object StationClient {
    const val COOKIE = "luna_station"       // the pairing token's name, for the portrait too
    private const val MAX_CA_BYTES = 64 * 1024
    private const val MAX_CLIP_BYTES = 16 * 1024 * 1024
    private const val MAX_TEXT_BYTES = 4 * 1024 * 1024      // a turn or a page of the chat log

    /** Step 1: the authority's certificate, from the plain-HTTP setup port. */
    fun fetchCa(link: PairLink): X509Certificate {
        val conn = URL("http://${urlHost(link.host)}:${link.setupPort}/luna-ca.crt").openConnection() as HttpURLConnection
        return network(link.host) {
            conn.connectTimeout = 5000
            conn.readTimeout = 10000
            conn.instanceFollowRedirects = false
            conn.useCaches = false           // PortraitFiles' cache is for the whole app: never for this
            try {
                if (conn.responseCode != 200) throw StationError("Luna's setup page answered ${conn.responseCode}. Is \"Relay stations\" switched on?")
                val bytes = conn.inputStream.use { readCapped(it, MAX_CA_BYTES + 1) }
                if (bytes.size > MAX_CA_BYTES) throw StationError("That isn't Luna's certificate (far too big).")
                LunaCa.parse(bytes)
            } finally {
                conn.disconnect()
            }
        }
    }

    /** Step 2: trade the one-time code for this device's token. */
    fun pair(link: PairLink, ca: X509Certificate): String {
        val conn = open(link.host, link.stationPort, ca, "/pair?code=${java.net.URLEncoder.encode(link.code, "UTF-8")}", null)
        return network(link.host) {
            try {
                when (conn.responseCode) {
                    303 -> tokenFrom(conn) ?: throw StationError("Luna paired, but didn't send a token back.")
                    403 -> throw StationError("That pairing code is used up or too old. Make a new one on the PC.")
                    else -> throw StationError("Pairing failed: Luna answered ${conn.responseCode}.")
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    sealed interface Check {
        data object Connected : Check
        data object Unpaired : Check
        data class Unreachable(val why: String) : Check
    }

    /**
     * Is this device still paired, and can it reach her? Asks for a turn that can't
     * exist: a paired device gets 404 (no such turn), an unpaired one 401. Cheap, and
     * no turn is started. Luna has GET /info now (info() below), but an older Luna doesn't,
     * and this works with both.
     */
    fun check(p: Pairing): Check = try {
        val conn = open(p.host, p.port, p.ca, "/turn/check", p.token)
        network(p.host) {
            try {
                when (conn.responseCode) {
                    404 -> Check.Connected
                    401 -> Check.Unpaired
                    else -> Check.Unreachable("Luna answered ${conn.responseCode}.")
                }
            } finally {
                conn.disconnect()
            }
        }
    } catch (e: StationError) {
        Check.Unreachable(e.message ?: "Can't reach Luna.")
    }

    // --- what this Luna can do ------------------------------------------------------------

    /** What she takes as attachments (GET /info, docs/station-api.md in the Luna repo). */
    data class Attachments(
        val maxFiles: Int,
        val imageTypes: List<String>,
        val imageMaxBytes: Long,
        val canSee: Boolean?,          // false: no vision model loaded; null: Luna can't tell
        val docTypes: List<String>,
        val docMaxBytes: Long,
    ) {
        fun allows(type: String) = type in imageTypes || type in docTypes
        fun isImage(type: String) = type in imageTypes
        fun maxBytes(type: String) = if (isImage(type)) imageMaxBytes else docMaxBytes
    }

    /**
     * [presence], [look]: which camera uses the PC has switched on for this device (api 3);
     * [chat]: whether it may read the owner's conversation (chat sync, api 4). All off on a
     * Luna too old to know them.
     */
    data class Info(
        val api: Int, val maxTyped: Int, val attachments: Attachments?,
        val presence: Boolean = false, val look: Boolean = false, val chat: Boolean = false,
    )

    /** GET /info, or null from a Luna older than it (404): then there's no attach button. */
    fun info(p: Pairing): Info? {
        val conn = open(p.host, p.port, p.ca, "/info", p.token)
        return network(p.host) {
            try {
                when (val code = conn.responseCode) {
                    200 -> json(conn).let { j ->
                        val features = j.optJSONArray("features")?.let { a -> List(a.length()) { a.optString(it) } }.orEmpty()
                        val a = j.optJSONObject("attachments")?.takeIf { "attachments" in features }
                        val cam = j.optJSONObject("camera")?.takeIf { "camera" in features }
                        Info(
                            api = j.optInt("api", 1),
                            maxTyped = j.optInt("max_typed", 2000),
                            attachments = a?.let {
                                val img = it.optJSONObject("images") ?: JSONObject()
                                val doc = it.optJSONObject("documents") ?: JSONObject()
                                Attachments(
                                    maxFiles = it.optInt("max_files", 1),
                                    imageTypes = types(img, "image/"),
                                    imageMaxBytes = img.optLong("max_bytes", 10L shl 20),   // her default, if missing
                                    canSee = if (!img.has("can_see") || img.isNull("can_see")) null else img.optBoolean("can_see"),
                                    docTypes = types(doc, ""),
                                    docMaxBytes = doc.optLong("max_bytes", 2L shl 20),   // her default, if missing
                                )
                            },
                            presence = cam?.optBoolean("presence") == true,
                            look = cam?.optBoolean("look") == true,
                            chat = "chat" in features && j.optBoolean("chat"),
                        )
                    }
                    404 -> null
                    401 -> throw NotPairedError()
                    else -> throw StationError("Luna answered $code.")
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    /** A list of types, as full MIME types ("jpeg" in the images list means image/jpeg). */
    private fun types(o: JSONObject, prefix: String): List<String> =
        o.optJSONArray("types")?.let { a -> List(a.length()) { i -> a.optString(i).let { t -> if ('/' in t) t else prefix + t } } }.orEmpty()

    // --- the camera (api 3) ---------------------------------------------------------------

    /**
     * One camera picture (a JPEG): with [forId], the answer to Luna's request for a picture
     * (it goes to the model); without, "who's here" when someone starts talking (matched
     * against her face prints on the PC and dropped). Fails with a StationError carrying the
     * station's code: "camera_off" (presence switched off), "expired" (a 404: the request is
     * gone), "too_big", "not_jpeg".
     */
    fun look(p: Pairing, jpeg: ByteArray, forId: String? = null) {
        val path = if (forId == null) "/look" else "/look?for=${java.net.URLEncoder.encode(forId, "UTF-8")}"
        val conn = post(p, path, "image/jpeg", jpeg)
        network(p.host) {
            try {
                conn.outputStream.use { it.write(jpeg) }
                when (val code = conn.responseCode) {
                    200 -> Unit
                    401 -> throw NotPairedError()
                    else -> {
                        val j = json(conn)
                        throw StationError(
                            j.optString("error").ifEmpty { "Luna answered $code." },
                            j.optString("code").takeIf { it.isNotEmpty() } ?: if (code == 404) "expired" else null,
                        )
                    }
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    // --- chat sync (api 4) ----------------------------------------------------------------

    /**
     * One line of the owner's conversation, as Luna's chat log has it (GET /chat, /chat/events).
     * [id] only goes up, in the order lines start; [source] is "pc" for the desk or a station's
     * name; [turn] links a station's own /say or /talk (and the reply to it) to its turn id.
     */
    data class ChatLine(
        val id: Long, val user: Boolean, val text: String, val source: String,
        val turn: String?, val partial: Boolean,
    )

    fun chatLine(j: JSONObject) = ChatLine(
        id = j.optLong("id"),
        user = j.optString("role") == "user",
        text = j.optString("text"),
        source = j.optString("source"),
        turn = if (j.isNull("turn")) null else j.optString("turn").ifEmpty { null },
        partial = j.optBoolean("partial") || (j.has("done") && !j.optBoolean("done")),
    )

    /** GET /chat: the newest lines, or those [before] or [after] an id, oldest first. */
    fun chat(p: Pairing, before: Long? = null, after: Long? = null, limit: Int = 50): List<ChatLine> {
        val q = listOfNotNull(before?.let { "before=$it" }, after?.let { "after=$it" }, "limit=$limit").joinToString("&")
        val conn = open(p.host, p.port, p.ca, "/chat?$q", p.token)
        return network(p.host) {
            try {
                when (val code = conn.responseCode) {
                    200 -> json(conn, MAX_TEXT_BYTES).optJSONArray("messages")?.let { a ->
                        List(a.length()) { chatLine(a.getJSONObject(it)) }
                    }.orEmpty()
                    401 -> throw NotPairedError()
                    else -> json(conn).let { j ->
                        throw StationError(j.optString("error").ifEmpty { "Luna answered $code." }, j.optString("code").takeIf { it.isNotEmpty() })
                    }
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    /**
     * A server-sent events stream from the station: GET /portrait/events (her portrait's
     * events, and Luna's requests for a camera picture) or /chat/events. [run] blocks, calling
     * its handler with each event's JSON on this thread, until the stream ends; [stop] (from any
     * thread) closes it. The station pings every 10 seconds, so 30 seconds of silence is a
     * dropped connection.
     */
    class Events(private val p: Pairing, private val path: String) {
        @Volatile private var conn: HttpURLConnection? = null
        @Volatile var stopped = false
            private set

        fun stop() {
            stopped = true
            conn?.disconnect()
        }

        fun run(onEvent: (JSONObject) -> Unit) {
            if (stopped) return
            val c = StationClient.open(p.host, p.port, p.ca, path, p.token).apply {
                readTimeout = 30000
                setRequestProperty("Accept", "text/event-stream")
            }
            conn = c
            StationClient.network(p.host) {
                try {
                    when (val code = c.responseCode) {
                        200 -> Unit
                        401 -> throw NotPairedError()
                        else -> StationClient.json(c).let { j ->
                            throw StationError(j.optString("error").ifEmpty { "Luna answered $code." }, j.optString("code").takeIf { it.isNotEmpty() })
                        }
                    }
                    c.inputStream.bufferedReader(Charsets.UTF_8).use { r ->
                        val data = StringBuilder()
                        while (!stopped) {
                            val line = r.readLine() ?: break
                            when {
                                line.isEmpty() -> if (data.isNotEmpty()) {
                                    val event = try { JSONObject(data.toString()) } catch (e: Exception) { null }
                                    data.clear()
                                    event?.let(onEvent)
                                }
                                line.startsWith("data:") -> {
                                    if (data.isNotEmpty()) data.append('\n')
                                    data.append(line.removePrefix("data:").removePrefix(" "))
                                }
                                // ": ping" comments and any other field: nothing to do
                            }
                        }
                    }
                } finally {
                    c.disconnect()
                }
            }
        }
    }

    // --- turns ---------------------------------------------------------------------------

    /** A permission question she's waiting on (write a file, run a command...). */
    data class Ask(val title: String, val body: String, val warn: Boolean)

    /** One look at a running turn: GET /turn/<id> (web/station.py Turn.view()). */
    data class Turn(
        val state: String,           // hearing, thinking, speaking, done
        val heard: String?,          // what Whisper heard (or the typed text); null until known
        val reply: String,           // her words so far
        val clips: Int,              // reply audio clips ready to fetch
        val ask: Ask?,
        val error: String,
        val stopped: Boolean,
    )

    /** Typed words. Returns the turn id. */
    fun say(p: Pairing, text: String): String =
        start(p, "/say", "application/json", JSONObject().put("text", text).toString().toByteArray())

    /** One file sent with a message: a picture or a document, for that turn only. */
    class Attachment(val name: String, val type: String, val bytes: ByteArray)

    /**
     * Words and a file in one message: POST /say as multipart/form-data, a "text" field (may be
     * empty) and one "file" part. Returns the turn id; a file she won't take comes back as a
     * StationError with Luna's own plain reason ("too big", "can't see pictures"...).
     */
    fun say(p: Pairing, text: String, file: Attachment): String {
        val boundary = "luna-" + java.util.UUID.randomUUID().toString()
        val name = file.name.replace(Regex("[\"\\r\\n]"), "_")
        val body = java.io.ByteArrayOutputStream().apply {
            write("--$boundary\r\nContent-Disposition: form-data; name=\"text\"\r\n\r\n".toByteArray())
            write(text.toByteArray())
            write("\r\n--$boundary\r\nContent-Disposition: form-data; name=\"file\"; filename=\"$name\"\r\nContent-Type: ${file.type}\r\n\r\n".toByteArray())
            write(file.bytes)
            write("\r\n--$boundary--\r\n".toByteArray())
        }.toByteArray()
        return start(p, "/say", "multipart/form-data; boundary=$boundary", body)
    }

    /** A recording (a RIFF WAV). Returns the turn id. */
    fun talk(p: Pairing, wav: ByteArray): String = start(p, "/talk", "audio/wav", wav)

    private fun start(p: Pairing, path: String, type: String, body: ByteArray): String {
        val conn = post(p, path, type, body)
        return network(p.host) {
            try {
                conn.outputStream.use { it.write(body) }
                val code = conn.responseCode
                val json = json(conn)
                when (code) {
                    200 -> json.optString("turn").ifEmpty { throw StationError("Luna didn't start a turn.") }
                    401 -> throw NotPairedError()
                    409 -> throw StationError("She's still answering the last one.")
                    503 -> throw StationError("Relay stations are switched off on the PC.")
                    else -> throw StationError(json.optString("error").ifEmpty { "Luna answered $code." })
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    /** The turn so far, or null once Luna has forgotten it (finished turns go after 5 minutes). */
    fun poll(p: Pairing, id: String): Turn? {
        val conn = open(p.host, p.port, p.ca, "/turn/$id", p.token)
        return network(p.host) {
            try {
                when (val code = conn.responseCode) {
                    // a long reply is far over the usual 64 KB (Python sends non-Latin letters as 6 bytes)
                    200 -> json(conn, MAX_TEXT_BYTES).let { j ->
                        Turn(
                            // no state: an answer that couldn't be read. An error, so the turn ends
                            // after enough of them instead of waiting forever.
                            state = j.optString("state").ifEmpty { throw StationError("Couldn't read Luna's answer.") },
                            heard = if (j.isNull("heard")) null else j.optString("heard"),
                            reply = j.optString("reply"),
                            clips = j.optInt("clips"),
                            ask = j.optJSONObject("ask")?.let { a ->
                                Ask(a.optString("title"), a.optString("body"), a.optBoolean("warn"))
                            },
                            error = if (j.isNull("error")) "" else j.optString("error"),
                            stopped = j.optBoolean("stopped"),
                        )
                    }
                    404 -> null
                    401 -> throw NotPairedError()
                    else -> throw StationError("Luna answered $code.")
                }
            } finally {
                conn.disconnect()
            }
        }
    }

    /** Reply clip n as WAV bytes, or null if it isn't there. */
    fun clip(p: Pairing, id: String, n: Int): ByteArray? {
        val conn = open(p.host, p.port, p.ca, "/clip/$id/$n", p.token)
        return network(p.host) {
            try {
                if (conn.responseCode != 200) null
                else conn.inputStream.use { readCapped(it, MAX_CLIP_BYTES) }
            } finally {
                conn.disconnect()
            }
        }
    }

    /** Clip n of a turn is starting to play here: her portrait's mouth moves with it. */
    fun playing(p: Pairing, id: String, n: Int) = fire(p, "/playing/$id/$n", "application/json", ByteArray(0))

    /** The Stop button: she stops writing and talking (and her portrait's mouth closes). */
    fun stop(p: Pairing, id: String) = fire(p, "/stop/$id", "application/json", ByteArray(0))

    /** Allow or deny the question she asked on this device. */
    fun answer(p: Pairing, id: String, allow: Boolean) =
        fire(p, "/answer/$id", "application/json", JSONObject().put("allow", allow).toString().toByteArray())

    private fun fire(p: Pairing, path: String, type: String, body: ByteArray) {
        val conn = post(p, path, type, body)
        network(p.host) {
            try {
                conn.outputStream.use { it.write(body) }
                conn.responseCode
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun post(p: Pairing, path: String, type: String, body: ByteArray) =
        open(p.host, p.port, p.ca, path, p.token).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", type)
            setFixedLengthStreamingMode(body.size)
            readTimeout = 30000          // a recording upload over weak Wi-Fi
        }

    private fun json(conn: HttpURLConnection, max: Int = 64 * 1024): JSONObject {
        val stream = (if (conn.responseCode >= 400) conn.errorStream else conn.inputStream) ?: return JSONObject()
        val text = stream.use { String(readCapped(it, max)) }
        return try { JSONObject(text) } catch (e: Exception) { JSONObject() }
    }

    // --- plumbing --------------------------------------------------------------------

    private fun open(host: String, port: Int, ca: X509Certificate, path: String, token: String?): HttpsURLConnection =
        (URL("https://${urlHost(host)}:$port$path").openConnection() as HttpsURLConnection).apply {
            sslSocketFactory = LunaCa.socketFactory(ca)
            connectTimeout = 5000
            readTimeout = 10000
            instanceFollowRedirects = false
            useCaches = false
            if (token != null) setRequestProperty("Cookie", "$COOKIE=$token")
        }

    private fun tokenFrom(conn: HttpURLConnection): String? =
        conn.headerFields.entries.filter { it.key.equals("Set-Cookie", ignoreCase = true) }
            .flatMap { it.value }
            .firstNotNullOfOrNull { header ->
                header.split(';').first().trim().split('=', limit = 2)
                    .takeIf { it.size == 2 && it[0] == COOKIE && it[1].isNotEmpty() }?.get(1)
            }

    /** Turn network failures into something to say, the same way every time. */
    private inline fun <T> network(host: String, block: () -> T): T = try {
        block()
    } catch (e: StationError) {
        throw e
    } catch (e: SSLException) {
        throw StationError("Luna's certificate didn't check out. Check the date and time on this device; if the PC made a new certificate, forget this PC and pair again.")
    } catch (e: SocketTimeoutException) {
        throw StationError("Luna at $host isn't answering. Is the PC awake?")
    } catch (e: ConnectException) {
        throw StationError("Can't reach Luna at $host. Is she running, with Relay stations on, and the firewall open?")
    } catch (e: NoRouteToHostException) {
        throw StationError("Can't reach $host from here. Is this device on the same Wi-Fi as the PC?")
    } catch (e: IOException) {
        throw StationError("Couldn't talk to Luna at $host: ${e.message ?: e.javaClass.simpleName}")
    }

    /** Up to [limit] bytes (InputStream.readNBytes needs API 33; this app starts at 30). */
    private fun readCapped(input: java.io.InputStream, limit: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (out.size() < limit) {
            val n = input.read(buf, 0, minOf(buf.size, limit - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    private fun urlHost(host: String) = if (host.contains(':')) "[$host]" else host
}
