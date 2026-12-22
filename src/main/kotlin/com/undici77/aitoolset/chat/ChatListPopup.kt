package com.undici77.aitoolset.chat

import com.intellij.icons.AllIcons
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.ui.popup.JBPopup
import com.intellij.openapi.ui.popup.JBPopupFactory
import com.intellij.ui.AnimatedIcon
import com.intellij.ui.CollectionListModel
import com.intellij.ui.DocumentAdapter
import com.intellij.ui.SearchTextField
import com.intellij.ui.components.JBLabel
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBScrollPane
import com.intellij.util.text.DateFormatUtil
import com.intellij.util.ui.EmptyIcon
import com.intellij.util.ui.JBUI
import com.intellij.util.ui.UIUtil
import java.awt.BorderLayout
import java.awt.Component
import java.awt.Font
import java.awt.Point
import java.awt.event.ActionEvent
import java.awt.event.KeyEvent
import java.awt.event.MouseAdapter
import java.awt.event.MouseEvent
import javax.swing.AbstractAction
import javax.swing.JComponent
import javax.swing.JList
import javax.swing.JPanel
import javax.swing.KeyStroke
import javax.swing.ListCellRenderer
import javax.swing.ListSelectionModel
import javax.swing.event.DocumentEvent

/** Asks, then deletes [s] for good. Returns true when it was deleted. */
fun confirmDelete(project: Project, svc: ChatService, s: ChatSession): Boolean {
    val running = if (s.isRunning) " Its answer is still running and will be stopped." else ""
    if (Messages.showYesNoDialog(
            project, "Delete \"${s.title}\"? This cannot be undone.$running", "Delete Chat",
            "Delete", "Cancel", Messages.getWarningIcon(),
        ) != Messages.YES
    ) return false
    svc.delete(s)
    return true
}

/** Searchable list of the project's chats: Enter or click opens one, the trash icon or Delete deletes it. */
class ChatListPopup(private val project: Project, private val svc: ChatService, private val anchor: JComponent) {
    private val model = CollectionListModel(svc.sessions)
    private val list = JBList(model).apply {
        selectionMode = ListSelectionModel.SINGLE_SELECTION
        cellRenderer = Row(svc)
        putClientProperty(AnimatedIcon.ANIMATION_IN_RENDERER_ALLOWED, true)
        emptyText.text = "No chats found"
        visibleRowCount = 12
    }
    private val search = SearchTextField(false)
    private var popup: JBPopup? = null

    fun show() {
        val p = JBPopupFactory.getInstance().createComponentPopupBuilder(createContent(), search.textEditor)
            .setTitle("Chats").setRequestFocus(true).setFocusable(true).setMovable(true).setResizable(true)
            .setAdText("Enter opens, Delete deletes")
            .createPopup()
        popup = p
        p.showUnderneathOf(anchor)
        list.ensureIndexIsVisible(list.selectedIndex)
    }

    internal fun createContent(): JComponent {
        list.selectedIndex = model.getElementIndex(svc.active).coerceAtLeast(0)
        list.addMouseListener(object : MouseAdapter() {
            override fun mouseReleased(e: MouseEvent) {
                if (e.button != MouseEvent.BUTTON1) return
                val i = rowAt(e.point) ?: return
                val s = model.getElementAt(i)
                if (onTrash(e.point, i)) delete(s) else open(s)
            }
        })
        list.addMouseMotionListener(object : MouseAdapter() {
            override fun mouseMoved(e: MouseEvent) {
                val i = rowAt(e.point) ?: return
                list.selectedIndex = i
                list.toolTipText = if (onTrash(e.point, i)) "Delete chat" else null
            }
        })
        bind(list, KeyEvent.VK_ENTER) { list.selectedValue?.let(::open) }
        bind(list, KeyEvent.VK_DELETE) { list.selectedValue?.let(::delete) }
        bind(list, KeyEvent.VK_BACK_SPACE) { list.selectedValue?.let(::delete) }

        // The focus stays in the search field; these keys act on the list.
        val field = search.textEditor
        field.emptyText.text = "Search chats"
        bind(field, KeyEvent.VK_ENTER) { list.selectedValue?.let(::open) }
        bind(field, KeyEvent.VK_DOWN) { move(1) }
        bind(field, KeyEvent.VK_UP) { move(-1) }
        // Delete edits the search text when there is some, otherwise it deletes the selected chat.
        val forward = field.actionMap.get(javax.swing.text.DefaultEditorKit.deleteNextCharAction)
        bind(field, KeyEvent.VK_DELETE) { e -> if (field.text.isEmpty()) list.selectedValue?.let(::delete) else forward?.actionPerformed(e) }
        search.addDocumentListener(object : DocumentAdapter() {
            override fun textChanged(e: DocumentEvent) = filter()
        })

        return JPanel(BorderLayout()).apply {
            add(search, BorderLayout.NORTH)
            add(JBScrollPane(list).apply { border = JBUI.Borders.empty() }, BorderLayout.CENTER)
            preferredSize = java.awt.Dimension(JBUI.scale(360), preferredSize.height)
        }
    }

    private fun bind(c: JComponent, key: Int, run: (ActionEvent) -> Unit) {
        val name = "ai-chats-$key"
        c.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key, 0), name)
        c.actionMap.put(name, object : AbstractAction() { override fun actionPerformed(e: ActionEvent) = run(e) })
    }

    private fun move(by: Int) {
        if (model.size == 0) return
        list.selectedIndex = (list.selectedIndex + by).coerceIn(0, model.size - 1)
        list.ensureIndexIsVisible(list.selectedIndex)
    }

    private fun filter() {
        val q = search.text.trim()
        model.replaceAll(svc.sessions.filter { it.title.contains(q, ignoreCase = true) })
        if (model.size > 0) list.selectedIndex = 0
    }

    private fun rowAt(p: Point): Int? = list.locationToIndex(p).takeIf { it >= 0 && list.getCellBounds(it, it).contains(p) }

    private fun onTrash(p: Point, row: Int): Boolean {
        val b = list.getCellBounds(row, row)
        return p.x >= b.x + b.width - JBUI.scale(TRASH_WIDTH)
    }

    private fun open(s: ChatSession) { popup?.closeOk(null); svc.open(s) }

    /** The question closes the popup (it takes the focus), so the list is shown again for the next one. */
    private fun delete(s: ChatSession) {
        popup?.cancel()
        confirmDelete(project, svc, s)
        if (anchor.isShowing && svc.sessions.any { !it.isEmpty }) ChatListPopup(project, svc, anchor).show()
    }

    private class Row(private val svc: ChatService) : JPanel(BorderLayout(JBUI.scale(8), 0)), ListCellRenderer<ChatSession> {
        private val title = JBLabel()
        private val time = JBLabel().apply { font = JBUI.Fonts.smallFont() }
        private val trash = JBLabel(EmptyIcon.ICON_16)

        init {
            border = JBUI.Borders.empty(4, 8)
            add(title, BorderLayout.CENTER)
            add(JPanel(BorderLayout(JBUI.scale(8), 0)).apply { isOpaque = false; add(time, BorderLayout.CENTER); add(trash, BorderLayout.EAST) }, BorderLayout.EAST)
        }

        override fun getListCellRendererComponent(list: JList<out ChatSession>, s: ChatSession, index: Int, selected: Boolean, focused: Boolean): Component {
            background = UIUtil.getListBackground(selected, true)
            title.foreground = UIUtil.getListForeground(selected, true)
            time.foreground = if (selected) title.foreground else UIUtil.getContextHelpForeground()
            title.font = if (s === svc.active) UIUtil.getLabelFont().deriveFont(Font.BOLD) else UIUtil.getLabelFont()
            title.text = s.title.replace("<html>", "< html>") // a label would render it
            title.icon = if (s.isRunning) AnimatedIcon.Default.INSTANCE else null
            time.text = if (s.isEmpty) "" else DateFormatUtil.formatPrettyDateTime(s.updatedAt)
            trash.icon = if (selected) AllIcons.Actions.GC else EmptyIcon.ICON_16 // same width: the time does not move
            getAccessibleContext().accessibleName = "${s.title}, ${time.text}"
            return this
        }
    }

    private companion object { const val TRASH_WIDTH = 32 }
}
