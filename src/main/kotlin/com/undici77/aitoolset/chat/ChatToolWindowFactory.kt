package com.undici77.aitoolset.chat

import com.undici77.aitoolset.config.ui.AiToolsetConfigurable
import com.intellij.icons.AllIcons
import com.intellij.openapi.actionSystem.ActionUpdateThread
import com.intellij.openapi.actionSystem.AnAction
import com.intellij.openapi.actionSystem.Separator
import com.intellij.openapi.project.DumbAwareToggleAction
import com.undici77.aitoolset.config.AiToolsetSettings
import com.intellij.openapi.actionSystem.AnActionEvent
import com.intellij.openapi.actionSystem.DefaultActionGroup
import com.intellij.openapi.components.service
import com.intellij.openapi.options.ShowSettingsUtil
import com.intellij.openapi.project.DumbAware
import com.intellij.openapi.project.DumbAwareAction
import com.intellij.openapi.project.Project
import com.intellij.openapi.ui.Messages
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowFactory
import com.intellij.ui.content.ContentFactory
import javax.swing.JComponent

class ChatToolWindowFactory : ToolWindowFactory, DumbAware {
    override fun createToolWindowContent(project: Project, toolWindow: ToolWindow) {
        val panel = ChatPanel(project, toolWindow.disposable)
        val content = ContentFactory.getInstance().createContent(panel, "", false).apply { isCloseable = false }
        toolWindow.contentManager.addContent(content)
        val settings = object : DumbAwareAction("Settings…", "Open Local AI Toolset settings", AllIcons.General.GearPlain) {
            override fun actionPerformed(e: AnActionEvent) {
                ShowSettingsUtil.getInstance().showSettingsDialog(project, AiToolsetConfigurable::class.java)
            }
        }
        val svc = project.service<ChatService>()
        val newChat = object : DumbAwareAction("New Chat", "Open an empty chat and keep the others", AllIcons.General.Add) {
            override fun actionPerformed(e: AnActionEvent) = svc.newChat()
        }
        val chats = object : DumbAwareAction("Chats…", "Open or delete a chat", AllIcons.Vcs.History) {
            override fun actionPerformed(e: AnActionEvent) =
                ChatListPopup(project, svc, e.inputEvent?.component as? JComponent ?: panel).show()
        }
        toolWindow.setTitleActions(listOf<AnAction>(newChat, chats, settings))

        // The open chat's title next to the tool window name.
        fun showTitle() { content.displayName = if (svc.active.isEmpty) "" else svc.active.title }
        svc.addListener(object : ChatService.Listener {
            override fun activeChanged() = showTitle()
            override fun sessionsChanged() = showTitle()
        }, panel)
        showTitle()

        val rename = object : DumbAwareAction("Rename Chat…") {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) { e.presentation.isEnabled = !svc.active.isEmpty }
            override fun actionPerformed(e: AnActionEvent) {
                val s = svc.active
                Messages.showInputDialog(project, "Title (empty: use the first question):", "Rename Chat", null, s.title, null)?.let { svc.rename(s, it) }
            }
        }
        val delete = object : DumbAwareAction("Delete Chat…") {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) { e.presentation.isEnabled = !svc.active.isEmpty }
            override fun actionPerformed(e: AnActionEvent) { confirmDelete(project, svc, svc.active) }
        }
        val deleteAll = object : DumbAwareAction("Delete All Chats…") {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun update(e: AnActionEvent) { e.presentation.isEnabled = svc.sessions.any { !it.isEmpty } }
            override fun actionPerformed(e: AnActionEvent) {
                val n = svc.sessions.count { !it.isEmpty }
                if (Messages.showYesNoDialog(
                        project, "Delete all the chats of this project ($n)? This cannot be undone. Running answers are stopped.", "Delete All Chats",
                        "Delete All", "Cancel", Messages.getWarningIcon(),
                    ) == Messages.YES
                ) svc.deleteAll()
            }
        }
        val enterSends = object : DumbAwareToggleAction("Enter to Send", "Enter sends the message, Shift+Enter inserts a new line. Off: Ctrl+Enter sends.", null) {
            override fun getActionUpdateThread() = ActionUpdateThread.EDT
            override fun isSelected(e: AnActionEvent) = AiToolsetSettings.get().state.enterSends
            override fun setSelected(e: AnActionEvent, state: Boolean) {
                AiToolsetSettings.get().state.enterSends = state
                panel.applyEnterMode()
            }
        }
        // Tool window options (⋮) menu.
        toolWindow.setAdditionalGearActions(DefaultActionGroup(rename, delete, deleteAll, Separator.getInstance(), enterSends, Separator.getInstance(), settings))
    }
}
