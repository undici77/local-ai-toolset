package com.undici77.aitoolset.chat

import com.undici77.aitoolset.llm.ChatMessage
import com.undici77.aitoolset.llm.Role
import kotlinx.coroutines.Job
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatSessionsTest {
    private var clock = 0L
    private val chats = ChatSessions { ++clock }

    private fun ask(s: ChatSession, text: String) { s.history += ChatMessage(Role.USER, text); s.updatedAt = ++clock }
    private fun chat(text: String) = chats.newChat().also { ask(it, text) }

    @Test fun newChatKeepsTheOldOne() {
        val a = chat("a")
        val b = chats.newChat()
        assertNotSame(a, b)
        assertSame(b, chats.active)
        assertTrue(a in chats)
    }

    @Test fun newChatOnAnEmptyChatStaysThere() {
        val a = chats.active
        assertSame(a, chats.newChat())
        assertEquals(1, chats.all.size)
    }

    @Test fun newChatReusesAnEmptyChatWithADraft() {
        val a = chat("a")
        val b = chats.newChat().also { it.draft = "half a question" }
        chats.open(a)
        assertSame(b, chats.newChat())
        assertEquals(2, chats.all.size)
    }

    @Test fun newChatTakesTheModelOfTheOpenOne() {
        chat("a").modelOverride = "p" to "m"
        assertEquals("p" to "m", chats.newChat().modelOverride)
    }

    @Test fun leavingAnUntouchedChatDropsIt() {
        val a = chat("a")
        val b = chats.newChat()
        chats.open(a)
        assertFalse(b in chats)
    }

    @Test fun mostRecentFirst() {
        val a = chat("a"); val b = chat("b")
        assertEquals(listOf(b, a), chats.all)
        ask(a, "again")
        assertEquals(listOf(a, b), chats.all)
    }

    @Test fun deletingTheOpenChatOpensTheMostRecentOther() {
        val a = chat("a"); val b = chat("b"); val c = chat("c")
        ask(a, "again")
        chats.open(c)
        chats.delete(c)
        assertSame(a, chats.active)
        assertEquals(listOf(a, b), chats.all)
    }

    @Test fun deletingAnotherChatKeepsTheOpenOne() {
        val a = chat("a"); val b = chat("b")
        chats.delete(a)
        assertSame(b, chats.active)
    }

    @Test fun deletingTheLastChatOpensANewOne() {
        val a = chat("a")
        chats.delete(a)
        assertNotSame(a, chats.active)
        assertTrue(chats.active.isEmpty)
        assertEquals(1, chats.all.size)
    }

    @Test fun deletingStopsTheRunningAnswer() {
        val a = chat("a")
        val job = Job()
        a.job = job
        a.live = LiveRun(1, RunPhase.Writing)
        chats.delete(a)
        assertTrue(job.isCancelled)
        assertNull(a.live) // late events are ignored
    }

    @Test fun deleteAllStopsEveryRunAndLeavesOneEmptyChat() {
        val jobs = listOf(chat("a"), chat("b")).map { s -> Job().also { s.job = it } }
        chats.deleteAll()
        assertTrue(jobs.all { it.isCancelled })
        assertEquals(1, chats.all.size)
        assertTrue(chats.active.isEmpty)
    }

    private fun saved(id: String, updated: Long) = ChatSession(id, 0).also { ask(it, id); it.updatedAt = updated }

    @Test fun loadedChatsOpenTheMostRecent() {
        chats.addLoaded(listOf(saved("old", 100), saved("new", 200)))
        assertEquals("new", chats.active.id)
        assertEquals(listOf("new", "old"), chats.all.map { it.id })
    }

    @Test fun loadedChatsDoNotReplaceWhatTheUserStarted() {
        val a = chats.active.also { it.draft = "typing" }
        chats.addLoaded(listOf(saved("old", 100)))
        assertSame(a, chats.active)
        assertEquals(2, chats.all.size)
    }

    @Test fun titles() {
        assertEquals("New Chat", ChatSession(createdAt = 0).title)
        assertEquals("Why does it crash?", ChatSession.autoTitle("\n  Why  does\tit crash? \nmore"))
        assertEquals("New Chat", ChatSession.autoTitle(" \n "))
        val long = ChatSession.autoTitle("x".repeat(80))
        assertEquals(50, long.length)
        assertTrue(long.endsWith("…"))
        val s = ChatSession(createdAt = 0).also { ask(it, "question") }
        assertEquals("question", s.title)
        s.customTitle = "Mine"
        assertEquals("Mine", s.title)
    }
}
