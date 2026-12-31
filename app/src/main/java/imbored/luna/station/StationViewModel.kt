package imbored.luna.station

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.net.Uri
import android.os.SystemClock
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import imbored.luna.station.audio.ClipPlayer
import imbored.luna.station.audio.Recorder
import imbored.luna.station.audio.Wav
import imbored.luna.station.camera.Snapshot
import imbored.luna.station.station.LunaCa
import imbored.luna.station.station.NotPairedError
import imbored.luna.station.station.PairLink
import imbored.luna.station.station.Pairing
import imbored.luna.station.station.PortraitFiles
import imbored.luna.station.station.StationClient
import imbored.luna.station.station.StationError
import imbored.luna.station.station.StationStore
import imbored.luna.station.ui.Prefs
import imbored.luna.station.ui.clearPortraitCookie
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withContext

/**
 * Which screen is showing, the pairing behind it, and the conversation. Survives rotation;
 * the conversation lives only here (no history kept on the device).
 *
 * Two modes (Settings, "Used as"), and the PC's per-device switches (GET /info) on top:
 * - Room station: whoever is in the room. Its camera, if the PC allows: a "who's here" picture
 *   when someone talks to it, and a picture when Luna asks for one (her portrait stream). Only
 *   its own turns in the chat.
 * - Phone: the owner's. The whole conversation, the PC's too (chat sync), if the PC allows; the
 *   camera is never used for Luna (no presence pictures, her picture requests aren't answered).
 */
class StationViewModel(app: Application) : AndroidViewModel(app) {

    sealed interface Screen {
        data class Unpaired(val note: String? = null) : Screen
        data object Scanning : Screen
        /** Keeps what was typed, so a failed attempt doesn't clear the boxes. */
        data class Typing(val note: String? = null, val address: String = "", val code: String = "") : Screen
        data class Working(val step: String) : Screen
        data class Paired(val host: String, val fingerprint: String, val link: Link) : Screen
    }

    /** How the paired PC is doing, as far as this device can tell. */
    sealed interface Link {
        data object Checking : Link
        data object Connected : Link
        data object Removed : Link           // unpaired on the PC
        data class Down(val why: String) : Link
    }

    /** One bubble. [waiting]: shown as "…" until the words arrive. [cut]: stopped part way. */
    data class Message(
        val id: Int, val mine: Boolean, val text: String, val waiting: Boolean = false, val cut: Boolean = false,
        val file: String? = null,            // the name of a file sent with it
        // chat sync (ChatMerge): the line's id in Luna's chat log, this device's turn it belongs
        // to, whether her reply is still being written, and where a line from elsewhere was said
        val srv: Long? = null, val turn: String? = null, val partial: Boolean = false, val from: String? = null,
        val failed: Boolean = false,         // never reached Luna: marked "Not sent"
    )

    /** A file picked to go with the next message (its bytes stay in the view model). */
    data class Picked(val name: String, val size: Long, val image: Boolean)

    data class Chat(
        val messages: List<Message> = emptyList(),
        val busy: Boolean = false,           // a turn is running: her bubble shows Stop, the mic and attach are off
        val recording: Boolean = false,
        val status: String = "",
        val note: String? = null,            // the last thing that went wrong
        val ask: StationClient.Ask? = null,
        val attachments: StationClient.Attachments? = null,   // what this Luna takes; null: no attach button
        val picked: Picked? = null,
        val unsent: String? = null,          // words that couldn't be sent, on their way back to the text box
        val pc: StationClient.Info? = null,  // what the PC allows this device (camera, chat); null: not known yet
        val camera: Boolean = false,         // a picture is being taken right now: the on-screen mark
        val needCamera: Boolean = false,     // the camera is wanted and Android hasn't allowed it yet
        val synced: Boolean = false,         // showing the owner's whole conversation (Phone mode, chat sync)
    )

    private val store = StationStore(app)
    private var pairing: Pairing? = store.load()
    private val _screen = MutableStateFlow<Screen>(pairing?.let { paired(it, Link.Checking) } ?: Screen.Unpaired())
    val screen = _screen.asStateFlow()
    private val _chat = MutableStateFlow(Chat())
    val chat = _chat.asStateFlow()

    private val player = ClipPlayer { turn, n ->
        val p = pairing ?: return@ClipPlayer
        viewModelScope.launch(Dispatchers.IO) { runCatching { StationClient.playing(p, turn, n) } }
    }
    private var recorder: Recorder? = null
    private var turnJob: Job? = null
    private var turnId: String? = null
    private var retry: Job? = null          // the next quiet check, while the PC can't be reached
    private var checking = false            // all of these are only touched on the main thread
    private var nextId = 0
    private var file: StationClient.Attachment? = null    // the picked file's bytes, sent with the next message
    private var voice = Prefs(app).voice                  // play her voice here (Settings); off: text only
    private var room = Prefs(app).roomStation             // Used as: Room station (true) or Phone
    private var front = false                             // the app is on screen (ChatScreen's resume/pause)
    private var info: StationClient.Info? = null          // GET /info, refreshed on every check
    private var presenceOff = false                       // a 403 camera_off: no presence pictures until /info says on
    @Volatile private var portraitEvents: StationClient.Events? = null   // her requests for a picture
    @Volatile private var chatEvents: StationClient.Events? = null       // chat sync
    private val own = mutableSetOf<String>()              // this device's turn ids, for chat sync
    private var pending: Int? = null                      // a sent bubble still waiting for its turn id
    private var olderDone = false                         // scrolled back to the start of the chat log
    private var loadingOlder = false
    private val camera = Mutex()                          // one picture at a time

    // --- pairing -------------------------------------------------------------------------

    fun scan() { _screen.value = Screen.Scanning }
    fun type() { _screen.value = Screen.Typing() }
    fun back() { _screen.value = Screen.Unpaired() }
    fun noCamera(why: String = "No camera to scan with. Type the address and code instead.") {
        _screen.value = Screen.Unpaired(why)
    }

    fun cameraDenied() {
        _screen.value = Screen.Unpaired(
            "Luna isn't allowed to use the camera. Allow it in Settings, Apps, Luna, Permissions, or type the address and code instead."
        )
    }

    fun scanned(text: String) {
        val link = PairLink.parse(text)
        if (link == null) {
            _screen.value = Screen.Unpaired("That QR code isn't a Luna pairing code (or her PC isn't on a home address).")
            return
        }
        pair(link) { Screen.Unpaired(it) }
    }

    fun typed(address: String, code: String) {
        val link = PairLink.typed(address, code)
        if (link == null) {
            _screen.value = Screen.Typing("Check the address (a home address like 192.168.1.20) and the code.", address, code)
            return
        }
        pair(link) { Screen.Typing(it, address, code) }
    }

    private fun pair(link: PairLink, onError: (String) -> Screen) {
        if (_screen.value is Screen.Working) return
        viewModelScope.launch {
            try {
                _screen.value = Screen.Working("Getting Luna's certificate from ${link.host}")
                val ca = withContext(Dispatchers.IO) { StationClient.fetchCa(link) }
                _screen.value = Screen.Working("Pairing")
                val token = withContext(Dispatchers.IO) { StationClient.pair(link, ca) }
                val p = Pairing(link.host, link.stationPort, ca, token)
                withContext(Dispatchers.IO) { store.save(p) }
                pairing = p
                _chat.value = Chat()
                _screen.value = paired(p, Link.Connected)
            } catch (e: StationError) {
                _screen.value = onError(e.message ?: "Pairing failed.")
            } catch (e: Exception) {
                _screen.value = onError("Pairing failed: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    /** Called whenever the conversation comes to the front, and from the info box. */
    fun check() {
        front = true
        streams()                  // back on screen: reopen what was open, with what /info said last
        check(quiet = false)
    }

    /**
     * Is the PC there, and what does it allow? While it isn't, and the app is on screen, this
     * asks again every [RETRY_MS]: a tablet on a stand finds the PC by itself when it comes back.
     * [quiet]: the app's own retry, so the screen doesn't flip to "Checking" each time.
     */
    private fun check(quiet: Boolean) {
        val p = pairing ?: return
        if (checking || !front) return
        retry?.cancel()
        checking = true
        val before = (_screen.value as? Screen.Paired)?.link
        if (!quiet) _screen.value = paired(p, Link.Checking)
        viewModelScope.launch {
            val link = try {
                when (val r = withContext(Dispatchers.IO) { StationClient.check(p) }) {
                    StationClient.Check.Connected -> Link.Connected
                    StationClient.Check.Unpaired -> Link.Removed
                    is StationClient.Check.Unreachable -> Link.Down(r.why)
                }
            } catch (e: Exception) {
                Link.Down("Couldn't check: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                checking = false
            }
            // paired anew while this one was out: the new PC's own check was turned away, so do it now
            if (pairing != p) return@launch check(quiet = true)
            _screen.value = paired(p, link)
            // back after being away: "Can't reach Luna" under the chat isn't true any more
            if (link == Link.Connected && before is Link.Down) _chat.update { it.copy(note = null) }
            val learned = link != Link.Connected || learn(p)
            if (front && pairing == p && (link is Link.Down || !learned)) {
                retry?.cancel()
                retry = viewModelScope.launch { delay(RETRY_MS); check(quiet = true) }
            }
        }
    }

    /**
     * What this Luna can take (GET /info). An older Luna: no attach button. False when the
     * asking failed: what she said last stays, and [check] tries again.
     */
    private suspend fun learn(p: Pairing): Boolean {
        val info = try {
            withContext(Dispatchers.IO) { StationClient.info(p) }.also {
                // logcat (tag LunaStation): why there is or isn't a paperclip
                android.util.Log.i("LunaStation", if (it == null) "GET /info: 404, an older Luna (no attachments)" else "GET /info: $it")
            }
        } catch (e: Exception) {
            android.util.Log.w("LunaStation", "GET /info failed: ${e.message ?: e.javaClass.simpleName}")
            return false
        }
        if (pairing != p) return true
        this.info = info
        if (info?.presence == true) presenceOff = false
        _chat.update { it.copy(attachments = info?.attachments, pc = info, needCamera = cameraWanted() && !cameraAllowed()) }
        streams()
        return true
    }

    // --- the two modes, and the streams they keep open ----------------------------------------

    /** Settings, "Used as": a room station (true) or a phone. */
    fun setRoom(on: Boolean) {
        room = on
        _chat.update { it.copy(needCamera = cameraWanted() && !cameraAllowed()) }
        streams()
    }

    /**
     * Opens or closes the event streams to match the mode, the PC's switches and whether the
     * app is on screen: her portrait stream for picture requests (Room station, "pictures" on),
     * the chat stream for chat sync (Phone, "Chat" on). Nothing stays open in the background.
     */
    private fun streams() {
        val p = pairing
        val i = info
        val wantPictures = p != null && front && room && i?.look == true
        val wantChat = p != null && front && !room && i?.chat == true
        if (wantPictures && portraitEvents == null) listenForPictures(p!!)
        if (!wantPictures) portraitEvents?.let { it.stop(); portraitEvents = null }
        if (wantChat && chatEvents == null) sync(p!!)
        if (!wantChat) {
            chatEvents?.let { it.stop(); chatEvents = null }
            // the owner's conversation isn't left on screen when sync goes (Room station, switch off);
            // only in the background, still a synced phone, it stays and catches up on return
            val paused = !front && !room && i?.chat == true
            if (_chat.value.synced && !paused) unsync()
        }
    }

    /** A stream that keeps itself open: reconnects after a drop, slower each time, up to 30 s apart. */
    private fun keepOpen(events: StationClient.Events, isCurrent: () -> Boolean, before: suspend () -> Unit, onEvent: (org.json.JSONObject) -> Unit) {
        viewModelScope.launch {
            var wait = 1000L
            while (isCurrent()) {
                val started = System.currentTimeMillis()
                try {
                    before()
                    withContext(Dispatchers.IO) { events.run(onEvent) }
                } catch (e: NotPairedError) {
                    problem(e)
                    return@launch
                } catch (e: StationError) {
                    if (e.code == "chat_off") {
                        info = info?.copy(chat = false)
                        _chat.update { it.copy(pc = info) }
                        streams()
                        return@launch
                    }
                } catch (e: Exception) {
                    // a dropped connection: try again
                }
                if (!isCurrent()) return@launch
                if (System.currentTimeMillis() - started > 60_000) wait = 1000L
                delay(wait)
                wait = minOf(wait * 2, 30_000L)
            }
        }
    }

    // --- the camera (Room station) ----------------------------------------------------------

    private fun cameraWanted() = room && info.let { it != null && (it.presence || it.look) }
    private fun cameraAllowed() =
        ContextCompat.checkSelfPermission(getApplication(), Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    /** Android said yes or no to the camera (ChatScreen asked). */
    fun cameraAnswered() {
        _chat.update { it.copy(needCamera = cameraWanted() && !cameraAllowed()) }
    }

    /** One picture, with the on-screen mark up while it's taken; null when it can't be. */
    private suspend fun picture(): ByteArray? {
        if (!cameraAllowed()) {
            _chat.update { it.copy(needCamera = true) }
            return null
        }
        return camera.withLock {
            _chat.update { it.copy(camera = true) }
            try {
                Snapshot.take(getApplication())
            } catch (e: Exception) {
                android.util.Log.w("LunaStation", "camera: ${e.message ?: e.javaClass.simpleName}")
                null
            } finally {
                _chat.update { it.copy(camera = false) }
            }
        }
    }

    /** "Who's here": one picture as someone starts talking to a room station (POST /look). */
    private fun presence(p: Pairing) {
        if (!room || info?.presence != true || presenceOff) return
        viewModelScope.launch {
            val jpeg = picture() ?: return@launch
            try {
                withContext(Dispatchers.IO) { StationClient.look(p, jpeg) }
            } catch (e: StationError) {
                if (e.code == "camera_off") presenceOff = true
                android.util.Log.i("LunaStation", "presence picture: ${e.message}")
            } catch (e: Exception) {
                android.util.Log.i("LunaStation", "presence picture: ${e.message}")
            }
        }
    }

    /** Her portrait stream, kept open for her requests for a picture ({"t": "camera", "id"}). */
    private fun listenForPictures(p: Pairing) {
        val events = StationClient.Events(p, "/portrait/events")
        portraitEvents = events
        keepOpen(events, isCurrent = { portraitEvents === events && pairing == p }, before = {}) { e ->
            if (e.optString("t") == "camera") e.optString("id").takeIf { it.isNotEmpty() }?.let { id ->
                viewModelScope.launch(Dispatchers.Main) { pictureFor(p, id) }
            }
        }
    }

    /** Her request for a picture: answered within the PC's 12 seconds, or not at all. */
    private suspend fun pictureFor(p: Pairing, id: String) {
        if (!room || info?.look != true) return
        withTimeoutOrNull(11_000) {
            val jpeg = picture() ?: return@withTimeoutOrNull
            try {
                withContext(Dispatchers.IO) { StationClient.look(p, jpeg, id) }
            } catch (e: Exception) {
                android.util.Log.i("LunaStation", "picture for $id: ${e.message}")   // "expired": she stopped waiting
            }
        }
    }

    // --- chat sync (Phone) ------------------------------------------------------------------

    /** The owner's conversation: the newest lines, then everything new as it happens. */
    private fun sync(p: Pairing) {
        val events = StationClient.Events(p, "/chat/events")
        chatEvents = events
        keepOpen(events, isCurrent = { chatEvents === events && pairing == p }, before = { catchUp(p) }) { e ->
            viewModelScope.launch(Dispatchers.Main) { if (chatEvents === events) onChat(e) }
        }
    }

    /** Before the stream (re)opens: the newest lines the first time, after that what was missed. */
    private suspend fun catchUp(p: Pairing) {
        val first = !_chat.value.synced
        var after = if (first) null else ChatMerge.newest(_chat.value.messages)
        do {
            val lines = withContext(Dispatchers.IO) { StationClient.chat(p, after = after) }
            lines.forEach { merge(it) }
            after = lines.lastOrNull()?.id ?: after
        } while (!first && lines.size >= 50)
        if (first) {
            olderDone = false
            _chat.update { it.copy(synced = true) }
        }
    }

    private fun onChat(e: org.json.JSONObject) {
        when (e.optString("t")) {
            "message" -> merge(StationClient.chatLine(e))
            "delta" -> _chat.update { it.copy(messages = ChatMerge.delta(it.messages, e.optLong("id"), e.optString("text"), turnId)) }
            "gone" -> _chat.update { it.copy(messages = ChatMerge.gone(it.messages, e.optLong("id"))) }
            "clear" -> _chat.update { it.copy(messages = ChatMerge.clear(it.messages)) }
        }
    }

    private fun merge(line: StationClient.ChatLine) {
        _chat.update { it.copy(messages = ChatMerge.upsert(it.messages, line, { nextId++ }, own, turnId, pending)) }
        // the pending bubble found its synced copy: it's this device's line, whatever its turn id
        if (pending != null && _chat.value.messages.any { it.id == pending && it.srv != null }) {
            _chat.value.messages.firstOrNull { it.id == pending }?.turn?.let { own += it }
        }
    }

    /** Scrolled to the top of a synced chat: the 50 lines before it. */
    fun older() {
        val p = pairing ?: return
        if (!_chat.value.synced || olderDone || loadingOlder) return
        val oldest = ChatMerge.oldest(_chat.value.messages) ?: return
        loadingOlder = true
        viewModelScope.launch {
            try {
                val lines = withContext(Dispatchers.IO) { StationClient.chat(p, before = oldest) }
                if (lines.size < 50) olderDone = true
                lines.forEach { merge(it) }
            } catch (e: Exception) {
                // try again on the next scroll
            } finally {
                loadingOlder = false
            }
        }
    }

    /** Sync off: back to this device's own turns. */
    private fun unsync() {
        _chat.update { it.copy(messages = ChatMerge.prune(it.messages, own), synced = false) }
    }

    fun forget() {
        leave()
        stop()
        turnJob?.cancel()          // the old turn must not write into the cleared conversation
        finish(null)
        store.clear()
        clearPortraitCookie()
        viewModelScope.launch(Dispatchers.IO) { PortraitFiles.clearCache(getApplication()) }
        file = null
        pending = null
        pairing = null
        info = null
        presenceOff = false
        own.clear()
        streams()
        _chat.value = Chat()
        _screen.value = Screen.Unpaired()
    }

    // --- talking to her ------------------------------------------------------------------

    fun send(text: String) {
        val words = text.trim()
        val p = pairing ?: return
        val f = file
        if ((words.isEmpty() && f == null) || _chat.value.busy || recorder != null) return
        player.hush()
        file = null
        val picked = _chat.value.picked
        _chat.update { it.copy(picked = null) }
        begin(
            Message(nextId++, mine = true, text = words, file = f?.name),
            unsent = {
                // back where they came from, to send again
                if (file == null) { file = f; _chat.update { it.copy(picked = picked) } }
                _chat.update { it.copy(unsent = words.ifEmpty { null }) }
            },
        ) {
            if (f == null) StationClient.say(p, words) else StationClient.say(p, words, f)
        }
    }

    /** The text box has the unsent words back (ChatScreen). */
    fun tookUnsent() = _chat.update { it.copy(unsent = null) }

    /**
     * A file picked to go with the next message. Checked here against what Luna said she takes
     * (type and size), so a no is instant and in plain words; she checks again on her side.
     */
    fun attach(uri: Uri) {
        val rules = _chat.value.attachments ?: return
        val resolver = getApplication<Application>().contentResolver
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    var name = "file"
                    var size = -1L
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            c.getString(0)?.let { name = it }
                            if (!c.isNull(1)) size = c.getLong(1)
                        }
                    }
                    val type = typeOf(resolver.getType(uri), name, rules)
                        ?: return@runCatching "Luna can't take that kind of file. Pictures (JPEG, PNG, WebP), text, Markdown or PDF."
                    val max = rules.maxBytes(type)
                    if (size > max) return@runCatching tooBig(name, max)
                    val bytes = resolver.openInputStream(uri)?.use { readUpTo(it, max + 1) }
                        ?: return@runCatching "Couldn't open $name."
                    if (bytes.size > max) return@runCatching tooBig(name, max)
                    StationClient.Attachment(name, type, bytes)
                }.getOrElse { "Couldn't read that file: ${it.message ?: it.javaClass.simpleName}" }
            }
            when (result) {
                is StationClient.Attachment -> {
                    file = result
                    val image = rules.isImage(result.type)
                    _chat.update {
                        it.copy(
                            picked = Picked(result.name, result.bytes.size.toLong(), image),
                            note = if (image && rules.canSee == false) "Luna can't see pictures with the model she has loaded now." else null,
                        )
                    }
                }
                is String -> _chat.update { it.copy(note = result) }
            }
        }
    }

    /** Settings, Play her voice: off stops what's playing now and skips her clips from here on. */
    fun setVoice(on: Boolean) {
        voice = on
        if (!on) player.hush()
    }

    /** The x on the picked file. */
    fun detach() {
        file = null
        _chat.update { it.copy(picked = null) }
    }

    /** The file's type as Luna names it: what Android says, or else its extension. */
    private fun typeOf(said: String?, name: String, rules: StationClient.Attachments): String? {
        if (said != null && rules.allows(said)) return said
        val byName = when (name.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"; "png" -> "image/png"; "webp" -> "image/webp"
            "txt" -> "text/plain"; "md", "markdown" -> "text/markdown"; "pdf" -> "application/pdf"
            else -> null
        }
        return byName?.takeIf { rules.allows(it) }
    }

    private fun tooBig(name: String, max: Long) =
        "$name is too big for Luna (up to ${if (max >= 1 shl 20) "${max shr 20} MB" else "${max shr 10} KB"})."

    private fun readUpTo(input: java.io.InputStream, limit: Long): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(64 * 1024)
        while (out.size() < limit) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), limit - out.size()).toInt())
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** The mic button: start listening, or (while listening) send what was said. */
    fun talk() {
        val p = pairing ?: return
        recorder?.let { it.finish(); return }
        if (_chat.value.busy) return
        player.hush()
        val r = Recorder()
        recorder = r
        presence(p)                    // a room station: who's talking (the camera mark shows)
        _chat.update { it.copy(recording = true, status = "Listening. Tap the mic to send.", note = null) }
        viewModelScope.launch {
            val pcm = try {
                withContext(Dispatchers.IO) { r.record() }
            } catch (e: Exception) {
                _chat.update { it.copy(note = e.message ?: "The microphone failed.") }
                null
            } finally {
                recorder = null
                _chat.update { it.copy(recording = false, status = "") }
            }
            if (pcm == null) {
                if (_chat.value.note == null) _chat.update { it.copy(status = "Didn't hear anything.") }
                return@launch
            }
            val wav = Wav.encode(pcm, Recorder.RATE)
            begin(Message(nextId++, mine = true, text = "…", waiting = true)) { StationClient.talk(p, wav) }
        }
    }

    /** The app went to the background: never leave the mic open behind the user's back. */
    fun leave() {
        recorder?.cancel()
        front = false
        retry?.cancel()
        streams()
    }

    /** Stop: she stops writing and talking; the reply so far stays, marked as stopped. */
    fun stop() {
        player.hush()
        val p = pairing ?: return
        val id = turnId ?: return
        _chat.update { it.copy(status = "Stopping") }
        viewModelScope.launch(Dispatchers.IO) { runCatching { StationClient.stop(p, id) } }
    }

    fun answer(allow: Boolean) {
        val p = pairing ?: return
        val id = turnId ?: return
        _chat.update { it.copy(ask = null) }
        viewModelScope.launch(Dispatchers.IO) { runCatching { StationClient.answer(p, id, allow) } }
    }

    /** Sends one message and follows her answer. [unsent]: called when it didn't get there. */
    private fun begin(mine: Message, unsent: () -> Unit = {}, start: () -> String) {
        val p = pairing ?: return
        // an earlier one marked "Not sent" goes now: its words went back to the box
        _chat.update { it.copy(messages = it.messages.filterNot { m -> m.failed } + mine, busy = true, status = "Sending", note = null) }
        pending = mine.id
        turnJob = viewModelScope.launch {
            val id = try {
                withContext(Dispatchers.IO) { start() }
            } catch (e: CancellationException) {
                throw e                    // Forget: nothing of it goes into the cleared conversation
            } catch (e: Exception) {
                pending = null
                // chat sync already brought it back: it did get there, only the answer to it was lost
                if (_chat.value.messages.none { it.id == mine.id && it.srv != null }) {
                    edit(mine.id) { it.copy(text = if (it.waiting) "(voice message)" else it.text, waiting = false, failed = true) }
                    unsent()
                }
                finish(problem(e))
                if (e !is NotPairedError) check(quiet = true)      // is the PC gone? Then keep looking for it
                return@launch
            }
            pending = null
            // it got through, so she's there: get the paperclip and chat sync back too
            if ((_screen.value as? Screen.Paired)?.link is Link.Down) check(quiet = true)
            own += id
            _chat.update { it.copy(messages = ChatMerge.adopt(it.messages, mine.id, id)) }
            turnId = id
            follow(p, id, mine.id)
        }
    }

    /** Poll the turn like the web station does, playing her clips as they come. */
    private suspend fun follow(p: Pairing, id: String, mineId: Int) {
        var played = 0
        var lost = 0
        var answered = SystemClock.elapsedRealtime()     // the last time the PC answered
        var herId: Int? = null
        while (viewModelScope.isActive) {
            delay(350)
            val t = try {
                withContext(Dispatchers.IO) { StationClient.poll(p, id) }
            } catch (e: NotPairedError) {
                return finish(problem(e))
            } catch (e: Exception) {
                // by the clock: with the PC off, one failed poll can take 5 s. And never on the first
                // few, which is all there is to see after the phone was asleep.
                if (++lost > 3 && SystemClock.elapsedRealtime() - answered > LOST_MS) {
                    finish("Lost touch with Luna. Is the PC awake?")
                    return check(quiet = true)
                }
                continue
            }
            lost = 0
            answered = SystemClock.elapsedRealtime()
            if (t == null) return finish(null)        // forgotten on the PC: nothing more to show
            t.heard?.let { heard ->
                edit(mineId) { if (it.waiting) it.copy(text = heard.ifEmpty { "(didn't catch that)" }, waiting = false) else it }
            }
            if (t.reply.isNotEmpty() || t.state == "thinking") {
                // chat sync may have brought her reply's bubble already: the same turn id
                val her = herId ?: (_chat.value.messages.firstOrNull { !it.mine && it.turn == id }?.id ?: nextId++.also { new ->
                    _chat.update { it.copy(messages = it.messages + Message(new, mine = false, text = "…", waiting = true, turn = id)) }
                }).also { herId = it }
                if (t.reply.isNotEmpty()) edit(her) { it.copy(text = t.reply, waiting = false) }
            }
            if (t.stopped) herId?.let { her -> edit(her) { it.copy(cut = true) } }
            if (t.error.isNotEmpty() && !t.error.startsWith("no voice")) return finish(t.error)
            _chat.update {
                it.copy(
                    status = when (t.state) {
                        "hearing" -> "Listening to you"; "thinking" -> "Thinking"; "speaking" -> "Speaking"; else -> it.status
                    },
                    ask = t.ask,
                )
            }
            // voice off: her clips are skipped, not fetched (no download, no sound, her portrait's mouth stays still)
            if (!voice) played = maxOf(played, t.clips)
            if (!t.stopped) while (played < t.clips) {
                val n = played
                withContext(Dispatchers.IO) { runCatching { StationClient.clip(p, id, n) }.getOrNull() }?.let { player.add(it, id, n) }
                played++
            }
            if (t.state == "done" && (t.stopped || played >= t.clips)) {
                if (!t.stopped) while (!player.idle) delay(100)
                return finish(null)
            }
        }
    }

    /** The turn is over, however it ended: no "…" bubble is left waiting forever. */
    private fun finish(note: String?) {
        turnId = null
        turnJob = null
        _chat.update { c ->
            c.copy(
                messages = c.messages
                    .filterNot { !it.mine && it.waiting && it.srv == null }   // a synced one is the log's: "gone" removes it
                    .map { if (it.mine && it.waiting) it.copy(text = "(not heard)", waiting = false) else it },
                busy = false, status = "", ask = null, note = note,
            )
        }
    }

    private fun problem(e: Exception): String {
        if (e is NotPairedError) pairing?.let { _screen.value = paired(it, Link.Removed) }
        return e.message ?: e.javaClass.simpleName
    }

    private fun edit(id: Int, change: (Message) -> Message) =
        _chat.update { c -> c.copy(messages = c.messages.map { if (it.id == id) change(it) else it }) }

    /** What her portrait's WebView needs: where she is, the token and the CA to trust. */
    fun portraitPairing(): Pairing? = pairing

    private fun paired(p: Pairing, link: Link) = Screen.Paired(p.host, LunaCa.fingerprint(p.ca), link)

    override fun onCleared() {
        recorder?.cancel()
        player.close()
    }

    private companion object {
        /** Between two looks for a PC that's off. A failed look takes up to 5 s itself. */
        const val RETRY_MS = 15_000L

        /** A turn is given up after this long without a word from the PC. */
        const val LOST_MS = 30_000L
    }
}
