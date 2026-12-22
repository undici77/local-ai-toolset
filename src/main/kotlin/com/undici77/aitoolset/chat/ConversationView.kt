package com.undici77.aitoolset.chat

import com.undici77.aitoolset.config.ui.AiToolsetConfigurable
import com.undici77.aitoolset.llm.ChatMessage
import com.undici77.aitoolset.llm.Role
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.Project
import com.intellij.ui.JBColor
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import java.awt.BorderLayout
import javax.swing.JPanel
import javax.swing.SwingUtilities
import javax.swing.TransferHandler

/**
 * The messages of one chat. It keeps receiving its run's events while another chat is shown, so nothing
 * is rebuilt when the user comes back. [modelName] is the model selected for the chat, shown until the run reports its own.
 */
class ConversationView(
    private val project: Project,
    private val svc: ChatService,
    private val session: ChatSession,
    private val modelName: () -> String?,
    drop: TransferHandler,
) {
    private val messages = JPanel(VerticalLayout(JBUI.scale(14))).apply { border = JBUI.Borders.empty(8); transferHandler = drop }
    private val scroll = JBScrollPane(WidthTrackingPanel().apply { add(messages, BorderLayout.NORTH) }).apply {
        border = JBUI.Borders.empty()
        horizontalScrollBarPolicy = javax.swing.ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER
        transferHandler = drop
    }
    val component: javax.swing.JComponent get() = scroll
    private val hint = JBLabel("<html><center>Ask anything. Add files with right-click → Add to AI Chat, or drag them here.</center></html>", javax.swing.SwingConstants.CENTER)
        .apply { foreground = JBColor.GRAY; border = JBUI.Borders.empty(24) }

    /** Answer bubble of the active run, and that run's id. */
    private var runView: MessageView? = null
    private var runId = 0L
    private var lastUserView: MessageView? = null
    /** While a run is active: applies buffered deltas and refreshes the status once per frame (~20 fps). */
    private val ticker = javax.swing.Timer(FRAME_MS) { frame() }
    /** Whether the end of the chat was visible when it was last on screen. */
    private var atBottom = true

    init {
        messages.add(hint)
        session.history.forEach { replay(it) }
        // Created in the middle of an answer: show what has already arrived.
        session.live?.let { live ->
            runStarted(live.id, live.phase)
            if (live.reasoning.isNotEmpty()) reasoningDelta(live.id, live.reasoning.toString())
            if (live.text.isNotEmpty()) textDelta(live.id, live.text.toString())
        }
    }

    fun shown() {
        // The size is known only after the layout that follows.
        if (atBottom) SwingUtilities.invokeLater { scrollToBottomIf(true) }
    }

    fun hidden() { atBottom = isAtBottom() }

    fun dispose() { ticker.stop() }

    private fun isAtBottom(): Boolean {
        if (!scroll.isShowing) return atBottom
        val sb = scroll.verticalScrollBar
        return sb.value + sb.visibleAmount >= sb.maximum - JBUI.scale(24)
    }

    /** Lays out now and scrolls in the same pass, so the content never shows a frame at the old position. */
    private fun scrollToBottomIf(stick: Boolean) {
        if (!stick || !scroll.isShowing) return
        scroll.validate()
        scroll.verticalScrollBar.value = scroll.verticalScrollBar.maximum
    }

    private fun addView(v: MessageView) {
        val stick = isAtBottom() || v.isUser
        if (hint.parent === messages) messages.remove(hint)
        messages.add(v); messages.revalidate(); messages.repaint()
        scrollToBottomIf(stick)
    }

    private fun replay(m: ChatMessage) {
        val v = MessageView(project, m.role == Role.USER)
        if (m.role == Role.USER) { v.setPlain(m.content); lastUserView = v } else { m.model?.let(v::setModel); v.render(m.content) }
        addView(v)
    }

    // ---- events of this chat ----

    fun messageAdded(m: ChatMessage) { if (m.role == Role.USER) replay(m) }

    fun runStarted(runId: Long, phase: RunPhase) {
        this.runId = runId
        val v = MessageView(project, false)
        // Best guess until the run reports the model it actually uses (features may use another one).
        modelName()?.let { v.setModel(it) }
        runView = v
        v.startRun(phase)
        addView(v)
        ticker.start()
    }

    private fun activeView(id: Long): MessageView? = if (id == runId) runView else null

    fun contextSent(runId: Long, summary: ContextSummary) {
        if (runId == this.runId) lastUserView?.addNote(summary.text, summary.tooltip)
    }

    fun runPhase(runId: Long, phase: RunPhase) { activeView(runId)?.setPhase(phase) }

    fun reasoningDelta(runId: Long, text: String) { activeView(runId)?.appendReasoning(text) }

    fun textDelta(runId: Long, text: String) { activeView(runId)?.appendStreaming(text) }

    private fun frame() {
        val v = runView ?: return
        val stick = isAtBottom()
        v.tick()
        if (v.flush()) scrollToBottomIf(stick)
    }

    fun runEnded(runId: Long, outcome: RunOutcome) {
        val v = activeView(runId) ?: return
        val user = lastUserView
        val stick = isAtBottom()
        ticker.stop()
        runView = null
        v.endRun(
            outcome,
            onRetry = { retry(user, v) },
            onContinue = { if (!session.isRunning) svc.continueAnswer(session) },
            onSettings = { ShowSettingsUtil.getInstance().showSettingsDialog(project, AiToolsetConfigurable::class.java) },
        )
        scrollToBottomIf(stick)
    }

    /** Replaces the failed exchange (question + error bubble) with a new attempt. Only for the latest exchange. */
    private fun retry(user: MessageView?, failed: MessageView) {
        if (session.isRunning) return
        val n = messages.componentCount
        if (n == 0 || messages.getComponent(n - 1) !== failed) return
        messages.remove(failed)
        user?.let { messages.remove(it) }
        messages.revalidate(); messages.repaint()
        svc.retryLast(session)
    }
}

/** Scroll view that always matches the viewport width, so text wraps instead of being clipped on resize. */
private class WidthTrackingPanel : JPanel(BorderLayout()), javax.swing.Scrollable {
    override fun getPreferredScrollableViewportSize(): java.awt.Dimension = preferredSize
    override fun getScrollableUnitIncrement(r: java.awt.Rectangle, orientation: Int, direction: Int) = JBUI.scale(16)
    override fun getScrollableBlockIncrement(r: java.awt.Rectangle, orientation: Int, direction: Int) =
        if (orientation == javax.swing.SwingConstants.VERTICAL) r.height else r.width
    override fun getScrollableTracksViewportWidth() = true
    override fun getScrollableTracksViewportHeight() = false
}

private const val FRAME_MS = 50
