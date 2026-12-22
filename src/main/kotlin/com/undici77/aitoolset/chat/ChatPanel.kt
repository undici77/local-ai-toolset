package com.undici77.aitoolset.chat

import com.undici77.aitoolset.config.AiToolsetSettings
import com.undici77.aitoolset.config.FeatureId
import com.undici77.aitoolset.config.FeatureResolver
import com.undici77.aitoolset.config.ProjectOverrides
import com.undici77.aitoolset.core.AiScope
import com.undici77.aitoolset.llm.ChatMessage
import com.intellij.icons.AllIcons
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.service
import com.intellij.openapi.fileEditor.FileEditorManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.ComboBox
import com.intellij.openapi.ui.SimpleToolWindowPanel
import com.intellij.openapi.vfs.LocalFileSystem
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.JBColor
import com.intellij.ui.RoundedLineBorder
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBScrollPane
import com.intellij.ui.components.JBTextArea
import com.intellij.ui.components.panels.VerticalLayout
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.WrapLayout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.BorderLayout
import java.awt.FlowLayout
import java.awt.datatransfer.DataFlavor
import java.awt.event.ActionEvent
import java.awt.event.InputEvent
import java.awt.event.KeyEvent
import java.io.File
import javax.swing.AbstractAction
import javax.swing.DefaultComboBoxModel
import javax.swing.JButton
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.TransferHandler
import javax.swing.event.DocumentEvent

private data class ModelChoice(val providerId: String, val providerName: String, val model: String) {
    override fun toString() = "$providerName · $model"
}

class ChatPanel(private val project: Project, parent: Disposable) :
    SimpleToolWindowPanel(true, true), ChatService.Listener, Disposable {

    private val svc = project.service<ChatService>()
    /** Views of the chats opened so far, by chat id. */
    private val views = HashMap<String, ConversationView>()
    /** The chat on screen. */
    private var shown = svc.active
    private val center = JPanel(BorderLayout())
    private val chips = JPanel(WrapLayout(FlowLayout.LEFT, 4, 2))
    private val tokens = JBLabel("").apply { foreground = JBColor.GRAY }
    private val input = JBTextArea(3, 20).apply { lineWrap = true; wrapStyleWord = true }
    private val modelBox = ComboBox<ModelChoice>()
    private val sendBtn = JButton("Send")

    private var ignoreModelEvents = false

    /** Files dropped on the chat are attached to it. */
    private val dropHandler: TransferHandler = object : TransferHandler() {
        override fun canImport(support: TransferSupport) = support.isDataFlavorSupported(DataFlavor.javaFileListFlavor)

        @Suppress("UNCHECKED_CAST")
        override fun importData(support: TransferSupport): Boolean {
            if (!canImport(support)) return false
            val files = runCatching { support.transferable.getTransferData(DataFlavor.javaFileListFlavor) as List<File> }.getOrNull() ?: return false
            val out = mutableListOf<ContextItem>()
            for (f in files) {
                val vf = LocalFileSystem.getInstance().findFileByIoFile(f) ?: continue
                if (vf.isDirectory) vf.children.filter { !it.isDirectory && !it.fileType.isBinary }.take(20).forEach { out += ContextItem(it) }
                else if (!vf.fileType.isBinary) out += ContextItem(vf)
            }
            svc.addContext(out)
            return out.isNotEmpty()
        }
    }

    init {
        val inputScroll = JBScrollPane(input).apply { preferredSize = java.awt.Dimension(0, JBUI.scale(70)) }
        val controls = JPanel(BorderLayout(6, 0)).apply { add(modelBox, BorderLayout.CENTER); add(sendBtn, BorderLayout.EAST) }
        val bottom = JPanel(VerticalLayout(JBUI.scale(4))).apply {
            border = JBUI.Borders.empty(6)
            add(chips); add(inputScroll); add(controls)
        }
        center.add(bottom, BorderLayout.SOUTH)
        setContent(center)
        transferHandler = dropHandler
        input.transferHandler = dropHandler
        chips.transferHandler = dropHandler

        rebuildChips()
        rebuildModels()
        sendBtn.addActionListener { if (svc.active.isRunning) svc.stop() else send() }
        modelBox.addActionListener {
            if (ignoreModelEvents) return@addActionListener
            (modelBox.selectedItem as? ModelChoice)?.let { svc.setModel(it.providerId, it.model) }
        }
        bindKeys()
        // Kept up to date while typing, so the text is still there when the user comes back to the chat.
        input.document.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) { shown.draft = input.text }
        })
        svc.addListener(this, this)
        Disposer_register(parent, this)
        showActive()
    }

    private fun Disposer_register(parent: Disposable, child: Disposable) =
        com.intellij.openapi.util.Disposer.register(parent, child)

    override fun addNotify() {
        super.addNotify()
        rebuildModels() // pick up settings changes; reads settings only, never secrets
        applyEnterMode() // the option may have been changed from another project's chat
    }

    override fun dispose() { views.values.forEach { it.dispose() } }

    // ---- input ----

    private fun send() {
        val t = input.text.trim()
        if (t.isEmpty() || svc.active.isRunning) return
        input.text = ""
        svc.send(t)
        input.requestFocusInWindow()
    }

    private fun bindKeys() {
        val im = input.inputMap; val am = input.actionMap
        val sendAction = object : AbstractAction() { override fun actionPerformed(e: ActionEvent?) = send() }
        am.put("ai-send", sendAction)
        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.CTRL_DOWN_MASK), "ai-send")
        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.META_DOWN_MASK), "ai-send")
        am.put("ai-stop", object : AbstractAction() { override fun actionPerformed(e: ActionEvent?) { if (svc.active.isRunning) svc.stop() } })
        im.put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "ai-stop")
        am.put("ai-new-line", object : AbstractAction() { override fun actionPerformed(e: ActionEvent?) = input.replaceSelection("\n") })
        applyEnterMode()
    }

    private val enterSends get() = AiToolsetSettings.get().state.enterSends
    private val sendKeyHint get() = if (enterSends) "Enter" else "Ctrl+Enter"

    /** Binds Enter / Shift+Enter in the input from the "Enter to send" option. Ctrl/Cmd+Enter always sends. */
    fun applyEnterMode() {
        val im = input.inputMap
        val enter = KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0)
        val shiftEnter = KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK)
        if (enterSends) {
            im.put(enter, "ai-send")
            im.put(shiftEnter, "ai-new-line")
            input.emptyText.text = "Ask… (Enter to send, Shift+Enter for a new line)"
        } else {
            // Removing the bindings falls back to the text area's default: insert a new line.
            im.remove(enter)
            im.remove(shiftEnter)
            input.emptyText.text = "Ask… (Ctrl+Enter to send)"
        }
        runningChanged()
        input.repaint()
    }

    private fun rebuildModels() {
        val settings = AiToolsetSettings.get()
        val choices = mutableListOf<ModelChoice>()
        for (p in settings.state.providers) if (p.defaultModel.isNotBlank()) {
            choices += ModelChoice(p.id, p.name.ifBlank { p.id }, p.defaultModel)
        }
        val resolved = runCatching {
            FeatureResolver.resolve(settings.feature(FeatureId.CHAT), ProjectOverrides.of(project)?.read(FeatureId.CHAT), settings.state.providers)
        }.getOrNull()
        if (resolved != null) {
            val c = ModelChoice(resolved.provider.id, resolved.provider.name.ifBlank { resolved.provider.id }, resolved.model)
            if (choices.none { it == c }) choices.add(0, c)
        }
        ignoreModelEvents = true
        try {
            modelBox.model = DefaultComboBoxModel(choices.toTypedArray())
            val ov = svc.active.modelOverride
            val selected = if (ov != null) choices.firstOrNull { it.providerId == ov.first && it.model == ov.second } else null
            val pick = selected ?: resolved?.let { r -> choices.firstOrNull { it.providerId == r.provider.id && it.model == r.model } }
            if (pick != null) modelBox.selectedItem = pick
        } finally { ignoreModelEvents = false }
        modelBox.isEnabled = choices.isNotEmpty() && !svc.active.isRunning
        if (choices.isEmpty()) modelBox.toolTipText = "No provider configured. Open Settings → Tools → Local AI Toolset."
    }

    // ---- context chips ----

    private fun rebuildChips() {
        chips.removeAll()
        for (item in svc.active.context) {
            val chip = JPanel(FlowLayout(FlowLayout.LEFT, 4, 0)).apply {
                border = javax.swing.BorderFactory.createCompoundBorder(RoundedLineBorder(JBColor.border(), 10), JBUI.Borders.empty(1, 4))
                add(JBLabel(item.label, item.file.fileType.icon, javax.swing.SwingConstants.LEFT))
                add(ActionLink("×") { svc.removeContext(item) })
            }
            chips.add(chip)
        }
        chips.add(ActionLink("+ Add current file") { addCurrentFile() })
        chips.add(tokens)
        chips.revalidate(); chips.repaint()
        updateTokens()
    }

    private fun addCurrentFile() {
        val f = FileEditorManager.getInstance(project).selectedFiles.firstOrNull() ?: return
        svc.addContext(listOf(ContextItem(f)))
    }

    private fun updateTokens() {
        val s = svc.active
        val items = s.context.toList()
        if (items.isEmpty()) { tokens.text = ""; return }
        AiScope.get(project).cs.launch(Dispatchers.Default) {
            val chars = readAction {
                items.sumOf { i ->
                    if (!i.file.isValid) 0L else {
                        val len = runCatching { VfsUtilCore.loadText(i.file) }.getOrDefault("")
                        (i.lines?.let { r -> len.lines().drop(r.first - 1).take(r.count()).sumOf { it.length + 1 } } ?: len.length).toLong()
                    }
                }
            }
            withContext(Dispatchers.EDT) { if (svc.active === s && s.context == items) tokens.text = "~${chars / 4} tokens" }
        }
    }

    // ---- listener ----

    private fun view(s: ChatSession) = views.getOrPut(s.id) {
        ConversationView(project, svc, s, { if (svc.active === s) (modelBox.selectedItem as? ModelChoice)?.model else s.modelOverride?.second }, dropHandler)
    }

    /** Puts the open chat on screen: messages, unsent text, files and model. */
    private fun showActive() {
        views[shown.id]?.hidden()
        shown = svc.active
        input.text = shown.draft
        input.caretPosition = input.document.length
        rebuildChips()
        rebuildModels()
        val v = view(shown)
        (center.layout as BorderLayout).getLayoutComponent(BorderLayout.CENTER)?.let(center::remove)
        center.add(v.component, BorderLayout.CENTER)
        center.revalidate(); center.repaint()
        v.shown()
        runningChanged()
    }

    override fun contextChanged() = rebuildChips()

    override fun activeChanged() {
        val focus = input.isFocusOwner
        showActive()
        if (focus) input.requestFocusInWindow()
    }

    /** Forgets the views of deleted chats. */
    override fun sessionsChanged() {
        val ids = svc.sessions.mapTo(HashSet()) { it.id }
        views.entries.removeIf { (id, v) -> (id !in ids).also { gone -> if (gone) v.dispose() } }
    }

    // A chat without a view yet reads its history and its running answer when the view is created.
    override fun messageAdded(s: ChatSession, m: ChatMessage) { views[s.id]?.messageAdded(m) }
    override fun runStarted(s: ChatSession, runId: Long, phase: RunPhase) { views[s.id]?.runStarted(runId, phase) }
    override fun contextSent(s: ChatSession, runId: Long, summary: ContextSummary) { views[s.id]?.contextSent(runId, summary) }
    override fun runPhase(s: ChatSession, runId: Long, phase: RunPhase) { views[s.id]?.runPhase(runId, phase) }
    override fun reasoningDelta(s: ChatSession, runId: Long, text: String) { views[s.id]?.reasoningDelta(runId, text) }
    override fun textDelta(s: ChatSession, runId: Long, text: String) { views[s.id]?.textDelta(runId, text) }
    override fun runEnded(s: ChatSession, runId: Long, outcome: RunOutcome) { views[s.id]?.runEnded(runId, outcome) }

    override fun runningChanged() {
        val running = svc.active.isRunning
        sendBtn.text = if (running) "Stop" else "Send"
        sendBtn.icon = if (running) AllIcons.Actions.Suspend else null
        sendBtn.toolTipText = if (running) "Stop generating (Esc)" else "Send ($sendKeyHint)"
        // The model is chosen per run: switching it mid-answer would not apply and only confuse.
        modelBox.isEnabled = !running && modelBox.itemCount > 0
    }

    override fun prefill(text: String) {
        input.text = text
        input.caretPosition = input.document.length
        input.requestFocusInWindow()
    }
}
