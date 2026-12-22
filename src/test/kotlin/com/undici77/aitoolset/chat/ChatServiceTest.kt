package com.undici77.aitoolset.chat

import com.intellij.openapi.application.PathManager
import com.intellij.openapi.components.service
import com.intellij.openapi.ui.TestDialog
import com.intellij.openapi.ui.TestDialogManager
import com.intellij.testFramework.HeavyPlatformTestCase
import com.intellij.testFramework.PlatformTestUtil
import com.intellij.util.ui.UIUtil
import com.sun.net.httpserver.HttpServer
import com.undici77.aitoolset.config.AiToolsetSettings
import com.undici77.aitoolset.config.FeatureId
import com.undici77.aitoolset.config.ProviderState
import com.undici77.aitoolset.llm.Role
import java.awt.Dimension
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseEvent
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.JTextArea
import javax.swing.JTextField
import javax.swing.KeyStroke

/** The real service and panel against a local fake server that streams "partial", then waits, then " done". */
class ChatServiceTest : HeavyPlatformTestCase() {
    private lateinit var server: HttpServer
    private val pool = Executors.newCachedThreadPool()
    private var gate = CountDownLatch(1)
    private lateinit var svc: ChatService
    private lateinit var panel: ChatPanel

    override fun setUp() {
        super.setUp()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = pool
            createContext("/v1/chat/completions") { ex ->
                ex.requestBody.readAllBytes()
                ex.responseHeaders.add("Content-Type", "text/event-stream")
                ex.sendResponseHeaders(200, 0)
                fun chunk(s: String) { ex.responseBody.write("data: {\"choices\":[{\"delta\":{\"content\":\"$s\"}}]}\n\n".toByteArray()); ex.responseBody.flush() }
                runCatching {
                    chunk("partial")
                    gate.await(20, TimeUnit.SECONDS)
                    chunk(" done")
                    ex.responseBody.write("data: [DONE]\n\n".toByteArray())
                }
                ex.close()
            }
            start()
        }
        val st = AiToolsetSettings.get()
        st.state.providers.clear()
        st.state.providers.add(ProviderState().apply { id = "fake"; name = "Fake"; baseUrl = "http://127.0.0.1:${server.address.port}/v1"; defaultModel = "m1" })
        st.feature(FeatureId.CHAT).apply { providerId = "fake"; model = "m1" }
        svc = project.service()
        svc.deleteAll()
        panel = ChatPanel(project, testRootDisposable)
    }

    override fun tearDown() {
        try {
            gate.countDown()
            svc.deleteAll()
            waitFor("chat files deleted") { files().isEmpty() }
            server.stop(0); pool.shutdownNow()
        } finally { super.tearDown() }
    }

    private fun waitFor(what: String, cond: () -> Boolean) = PlatformTestUtil.waitWithEventsDispatching("Timed out: $what", { cond() }, 10)
    private val dir: Path get() = PathManager.getConfigDir().resolve("local-ai-toolset/chats").resolve(project.locationHash)
    private fun files(): List<Path> = if (Files.isDirectory(dir)) Files.newDirectoryStream(dir, "*.json").use { it.toList() } else emptyList()
    private fun texts() = UIUtil.findComponentsOfType(panel, JTextArea::class.java).filter { !it.isEditable }.map { it.text }
    private val input get() = UIUtil.findComponentsOfType(panel, JTextArea::class.java).single { it.isEditable }

    /** Sends [q] and waits until the first part of the answer has arrived. */
    private fun ask(q: String): ChatSession {
        svc.send(q)
        val s = svc.active
        waitFor("first part of $q") { s.live?.text?.toString() == "partial" }
        return s
    }

    fun testAnswerGoesToTheChatThatAskedWhileAnotherIsOpen() {
        val a = ask("question a")
        svc.newChat()
        val b = ask("question b")
        assertNotSame(a, b)
        assertTrue(a.isRunning && b.isRunning)
        assertTrue("question b" in texts())
        assertFalse("question a" in texts())
        gate.countDown()
        waitFor("both answers") { !a.isRunning && !b.isRunning && a.live == null && b.live == null }
        for (s in listOf(a, b)) {
            assertEquals(listOf(Role.USER, Role.ASSISTANT), s.history.map { it.role })
            assertEquals("partial done", s.history[1].content)
            assertEquals("m1", s.history[1].model)
        }
        svc.open(a)
        assertTrue("question a" in texts())
    }

    fun testDeletingARunningChatDropsItsAnswerAndItsFile() {
        val a = ask("question a")
        waitFor("saved") { files().size == 1 }
        svc.delete(a)
        assertFalse(a.isRunning)
        gate.countDown()
        waitFor("file deleted") { files().isEmpty() }
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        assertEquals(1, a.history.size) // no late answer
        assertTrue(svc.active.isEmpty)
        assertFalse("question a" in texts())
    }

    fun testStopKeepsThePartialAnswerAndSavesIt() {
        val a = ask("question a")
        svc.stop()
        waitFor("stopped") { a.live == null }
        assertEquals("partial", a.history.last().content)
        waitFor("saved") { files().singleOrNull()?.let { ChatStore.decode(Files.readString(it)).messages.size } == 2 }
    }

    fun testUnsentTextStaysWithItsChat() {
        gate.countDown()
        val a = svc.active
        svc.send("question a")
        waitFor("answer") { a.history.size == 2 && a.live == null }
        input.text = "draft a"
        svc.newChat()
        assertEquals("", input.text)
        input.text = "draft b"
        svc.open(a)
        assertEquals("draft a", input.text)
        svc.newChat()
        assertEquals("draft b", input.text)
    }

    fun testAViewCreatedDuringAnAnswerShowsIt() {
        val a = ask("question a")
        val late = ChatPanel(project, testRootDisposable)
        gate.countDown()
        waitFor("answer") { a.live == null }
        PlatformTestUtil.dispatchAllEventsInIdeEventQueue()
        val views = UIUtil.findComponentsOfType(late, MessageView::class.java)
        assertEquals(2, views.size)
        assertEquals("partial done", views.last().currentText)
    }

    fun testSameQuestionTwiceKeepsBothMessages() {
        gate.countDown()
        val a = svc.active
        repeat(2) { n -> svc.send("same"); waitFor("answer $n") { a.history.size == 2 * (n + 1) && a.live == null } }
        assertEquals(listOf("same", "partial done", "same", "partial done"), a.history.map { it.content })
    }

    fun testChatsAreBackAfterARestart() {
        val a = ask("question a")
        svc.rename(a, "My title")
        val f = createTempVirtualFile("a.txt", null, "one\ntwo\n", Charsets.UTF_8)
        svc.addContext(listOf(ContextItem(f, 1..2)))
        gate.countDown()
        waitFor("answer") { a.live == null }
        svc.newChat()
        svc.removeContext(svc.active.context.single())
        svc.send("question b")
        val b = svc.active
        waitFor("answer b") { b.live == null }
        waitFor("saved") { files().size == 2 && files().all { ChatStore.decode(Files.readString(it)).messages.size == 2 } }

        val again = ChatService(project) // reads the same folder, as after a restart
        waitFor("loaded") { again.sessions.count { !it.isEmpty } == 2 }
        assertEquals(listOf("question b", "My title"), again.sessions.map { it.title })
        assertEquals(b.id, again.active.id)
        val a2 = again.sessions.last()
        assertEquals(a.history, a2.history)
        assertEquals(listOf(ContextItem(f, 1..2)), a2.context)
    }

    private fun answered(q: String): ChatSession {
        svc.newChat()
        val s = svc.active
        svc.send(q)
        waitFor("answer to $q") { s.live == null && s.history.size == 2 }
        return s
    }

    private fun press(c: JComponent, key: Int) {
        val ks = KeyStroke.getKeyStroke(key, 0)
        c.actionMap.get(c.getInputMap(JComponent.WHEN_FOCUSED).get(ks)).actionPerformed(ActionEvent(c, ActionEvent.ACTION_PERFORMED, ""))
    }

    private fun click(l: JList<*>, row: Int, fromRight: Int) {
        val b = l.getCellBounds(row, row)
        l.dispatchEvent(MouseEvent(l, MouseEvent.MOUSE_RELEASED, 0, 0, b.x + b.width - fromRight, b.y + b.height / 2, 1, false, MouseEvent.BUTTON1))
    }

    fun testChatListSearchesOpensAndDeletes() {
        gate.countDown()
        val a = answered("Why does the parser crash?"); val b = answered("Explain the build file"); val c = answered("Rename this class")
        val content = ChatListPopup(project, svc, JPanel()).createContent()
        content.size = Dimension(360, 200)
        content.doLayout(); UIUtil.uiTraverser(content).forEach { it.doLayout() }
        val list = UIUtil.findComponentOfType(content, JList::class.java)!!
        val field = UIUtil.findComponentOfType(content, JTextField::class.java)!!
        fun rows() = (0 until list.model.size).map { (list.model.getElementAt(it) as ChatSession).title }
        assertEquals(listOf(c, b, a).map { it.title }, rows())
        assertSame(c, list.selectedValue)

        field.text = "PARSER"
        assertEquals(listOf(a.title), rows())
        press(field, KeyEvent.VK_ENTER)
        assertSame(a, svc.active)
        field.text = ""

        // Row click opens; the trash area asks first.
        click(list, 1, 200)
        assertSame(b, svc.active)
        TestDialogManager.setTestDialog(TestDialog.NO)
        try {
            click(list, 0, 10)
            assertTrue(c in svc.sessions)
            TestDialogManager.setTestDialog(TestDialog.YES)
            click(list, 0, 10)
            assertFalse(c in svc.sessions)
            assertSame(b, svc.active)
            press(field, KeyEvent.VK_DOWN); press(field, KeyEvent.VK_DOWN)
            press(field, KeyEvent.VK_DELETE)
            assertFalse(a in svc.sessions)
        } finally { TestDialogManager.setTestDialog(TestDialog.DEFAULT) }
        waitFor("files deleted") { files().size == 1 }
    }
}
