package imbored.luna.station

import imbored.luna.station.StationViewModel.Message
import imbored.luna.station.station.StationClient.ChatLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatMergeTest {
    private var next = 100
    private val newId = { next++ }

    private fun line(id: Long, user: Boolean, text: String, source: String = "pc", turn: String? = null, partial: Boolean = false) =
        ChatLine(id, user, text, source, turn, partial)

    @Test fun `a line from the desk is a new bubble, labelled`() {
        val out = ChatMerge.upsert(emptyList(), line(1, true, "hi"), newId, emptySet(), null, null)
        assertEquals(1, out.size)
        assertEquals("at the PC", out[0].from)
        assertEquals(1L, out[0].srv)
    }

    @Test fun `this device's own line joins its bubble by turn id`() {
        val mine = Message(1, mine = true, text = "hello", turn = "T1")
        val out = ChatMerge.upsert(listOf(mine), line(5, true, "hello", "phone", "T1"), newId, setOf("T1"), "T1", null)
        assertEquals(1, out.size)
        assertEquals(5L, out[0].srv)
        assertNull(out[0].from)
    }

    @Test fun `a sent line still waiting for its turn id joins the pending bubble`() {
        val mine = Message(1, mine = true, text = "hello")
        val out = ChatMerge.upsert(listOf(mine), line(5, true, "hello", "phone", "T1"), newId, emptySet(), null, pending = 1)
        assertEquals(1, out.size)
        assertEquals("T1", out[0].turn)
    }

    @Test fun `a line said elsewhere while sending doesn't take the pending bubble`() {
        val mine = Message(1, mine = true, text = "hello")
        val out = ChatMerge.upsert(listOf(mine), line(5, true, "hi from the desk"), newId, emptySet(), null, pending = 1)
        assertEquals(2, out.size)
        assertNull(out.first { it.id == 1 }.srv)
    }

    @Test fun `adopt joins a synced copy that came first`() {
        var list = listOf(Message(1, mine = true, text = "…", waiting = true))
        list = ChatMerge.upsert(list, line(5, true, "heard words", "kitchen", "T1"), newId, emptySet(), null, null)
        assertEquals(2, list.size)
        list = ChatMerge.adopt(list, 1, "T1")
        assertEquals(1, list.size)
        assertEquals("heard words", list[0].text)
        assertEquals(5L, list[0].srv)
    }

    @Test fun `deltas append, except to the running turn's own reply`() {
        var list = ChatMerge.upsert(emptyList(), line(7, false, "", turn = null, partial = true), newId, emptySet(), null, null)
        assertTrue(list[0].waiting)
        list = ChatMerge.delta(list, 7, "Hel", null)
        list = ChatMerge.delta(list, 7, "lo", null)
        assertEquals("Hello", list[0].text)
        val own = listOf(Message(2, mine = false, text = "polled", srv = 8, turn = "T1"))
        assertEquals("polled", ChatMerge.delta(own, 8, "x", "T1")[0].text)
    }

    @Test fun `the closing message fixes a missed delta`() {
        var list = ChatMerge.upsert(emptyList(), line(7, false, "", partial = true), newId, emptySet(), null, null)
        list = ChatMerge.delta(list, 7, "Hel", null)
        list = ChatMerge.upsert(list, line(7, false, "Hello there"), newId, emptySet(), null, null)
        assertEquals("Hello there", list[0].text)
    }

    @Test fun `gone, clear and prune`() {
        val list = listOf(
            Message(1, mine = true, text = "desk", srv = 1),
            Message(2, mine = true, text = "mine", srv = 2, turn = "T1"),
            Message(3, mine = true, text = "unsynced"),
        )
        assertEquals(2, ChatMerge.gone(list, 1).size)
        assertEquals(listOf(3), ChatMerge.clear(list).map { it.id })
        assertEquals(listOf(2, 3), ChatMerge.prune(list, setOf("T1")).map { it.id })
    }

    @Test fun `synced lines sort by id, unsynced stay last`() {
        var list = listOf(Message(1, mine = true, text = "sending"))
        list = ChatMerge.upsert(list, line(9, true, "later"), newId, emptySet(), null, null)
        list = ChatMerge.upsert(list, line(3, true, "earlier"), newId, emptySet(), null, null)
        assertEquals(listOf("earlier", "later", "sending"), list.map { it.text })
    }
}
