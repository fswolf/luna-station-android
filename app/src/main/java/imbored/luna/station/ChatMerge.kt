package imbored.luna.station

import imbored.luna.station.StationViewModel.Message
import imbored.luna.station.station.StationClient.ChatLine

/**
 * How lines from Luna's chat log (GET /chat, /chat/events: chat sync, Phone mode) fold into
 * the chat on screen. A line this device sent itself is already on screen (it shows the moment
 * you send, and its turn is polled for her voice), so a synced copy joins that bubble instead
 * of adding a second one: matched by the turn id, or, before /say has answered with one, as
 * the bubble still waiting for it ([pending]). Everything else is a new bubble, labelled with
 * where it was said.
 *
 * Plain functions over the list, so they're tested on their own (ChatMergeTest).
 */
object ChatMerge {

    /**
     * A whole line: from GET /chat, or a {"t": "message"} event (a reply starting, with no
     * text yet, or a finished line). [own]: this device's turns; [active]: the one running now,
     * whose reply text comes from polling the turn, so a still-partial copy doesn't overwrite it.
     */
    fun upsert(
        list: List<Message>, line: ChatLine, newId: () -> Int,
        own: Set<String>, active: String?, pending: Int?,
    ): List<Message> {
        val out = list.toMutableList()
        val text = line.text
        val i = out.indexOfFirst { it.srv == line.id }
        if (i >= 0) {
            val m = out[i]
            out[i] = when {
                text.isEmpty() -> m.copy(partial = line.partial)
                line.partial && line.turn != null && line.turn == active -> m.copy(partial = true)
                else -> m.copy(text = text, waiting = false, partial = line.partial)
            }
            return sorted(out)
        }
        // the pending bubble: only a station's line (it has a turn) that isn't another known turn,
        // and for typed words the same words, so a line said elsewhere at that moment can't take it
        val j = out.indexOfFirst {
            it.srv == null && (
                (line.turn != null && it.turn == line.turn && it.mine == line.user) ||
                    (line.user && pending != null && it.id == pending && line.turn != null && line.turn !in own &&
                        (it.waiting || it.text.trim() == text.trim() || (it.file != null && it.text.isEmpty()))))
        }
        if (j >= 0) {
            val m = out[j]
            val fill = text.isNotEmpty() && (m.waiting || !line.partial)
            out[j] = m.copy(
                srv = line.id, turn = m.turn ?: line.turn, partial = line.partial,
                text = if (fill && !(m.mine && m.file != null && m.text.isEmpty())) text else m.text,
                waiting = if (fill) false else m.waiting,
            )
            return sorted(out)
        }
        out += Message(
            newId(), mine = line.user,
            // an empty reply is one starting; an empty line of the user's was a file on its own
            text = text.ifEmpty { if (line.user) "(a file)" else "…" }, waiting = text.isEmpty() && !line.user,
            srv = line.id, turn = line.turn, partial = line.partial,
            from = if (line.user && (line.turn == null || line.turn !in own)) place(line.source) else null,
        )
        return sorted(out)
    }

    /**
     * /say or /talk answered with [turn] for the bubble [id]. If its synced copy came first and
     * didn't join it (the pending rules above are strict), the two become one here.
     */
    fun adopt(list: List<Message>, id: Int, turn: String): List<Message> {
        val copy = list.firstOrNull { it.srv != null && it.mine && it.turn == turn && it.id != id }
            ?: return list.map { if (it.id == id && it.turn == null) it.copy(turn = turn) else it }
        return sorted(list.filterNot { it.id == copy.id }.map {
            if (it.id != id) it
            else it.copy(srv = copy.srv, turn = turn, text = if (it.waiting) copy.text else it.text, waiting = false)
        })
    }

    /** {"t": "delta"}: the next piece of a reply. The running turn's own reply is left to polling. */
    fun delta(list: List<Message>, id: Long, piece: String, active: String?): List<Message> =
        if (piece.isEmpty()) list else list.map { m ->
            when {
                m.srv != id || (m.turn != null && m.turn == active) -> m
                m.waiting -> m.copy(text = piece, waiting = false)
                else -> m.copy(text = m.text + piece)
            }
        }

    /** {"t": "gone"}: a reply that ended empty. */
    fun gone(list: List<Message>, id: Long): List<Message> = list.filterNot { it.srv == id }

    /** {"t": "clear"}: /clear on the PC. Only this device's bubbles not yet synced stay. */
    fun clear(list: List<Message>): List<Message> = list.filter { it.srv == null }

    /** Sync turned off (Room station, the PC's Chat switch): back to this device's own turns. */
    fun prune(list: List<Message>, own: Set<String>): List<Message> =
        list.filter { it.srv == null || (it.turn != null && it.turn in own) }

    /** The newest synced id, for catching up after a reconnect; the oldest, for scrolling back. */
    fun newest(list: List<Message>): Long? = list.mapNotNull { it.srv }.maxOrNull()
    fun oldest(list: List<Message>): Long? = list.mapNotNull { it.srv }.minOrNull()

    /** Where a line was said, for the label on its bubble. */
    fun place(source: String): String? = when (source) {
        "" -> null
        "pc" -> "at the PC"
        else -> "from $source"
    }

    /** Synced lines in the log's order; this device's not yet synced ones stay at the end. */
    private fun sorted(list: List<Message>) = list.sortedBy { it.srv ?: Long.MAX_VALUE }
}
