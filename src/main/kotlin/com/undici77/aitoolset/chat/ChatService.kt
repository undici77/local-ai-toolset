package com.undici77.aitoolset.chat

import com.undici77.aitoolset.config.AiToolsetSettings
import com.undici77.aitoolset.config.EffectiveFeature
import com.undici77.aitoolset.config.FeatureId
import com.undici77.aitoolset.config.FeatureResolver
import com.undici77.aitoolset.config.ProjectOverrides
import com.undici77.aitoolset.core.AiScope
import com.undici77.aitoolset.core.Notifier
import com.undici77.aitoolset.llm.ChatMessage
import com.undici77.aitoolset.llm.ChatRequest
import com.undici77.aitoolset.llm.Endpoint
import com.undici77.aitoolset.llm.FinishReason
import com.undici77.aitoolset.llm.StreamEvent
import com.undici77.aitoolset.llm.LlmClients
import com.undici77.aitoolset.llm.Role
import com.undici77.aitoolset.prompt.TemplateEngine
import com.intellij.openapi.Disposable
import com.intellij.openapi.application.EDT
import com.intellij.openapi.application.PathManager
import com.intellij.openapi.application.readAction
import com.intellij.openapi.components.Service
import com.intellij.openapi.diagnostic.logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.roots.ProjectFileIndex
import com.intellij.openapi.util.Disposer
import com.intellij.openapi.vfs.VfsUtilCore
import com.intellij.openapi.vfs.VirtualFile
import com.intellij.openapi.vfs.VirtualFileManager
import com.intellij.util.concurrency.AppExecutorUtil
import com.intellij.util.containers.ContainerUtil
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

@Service(Service.Level.PROJECT)
class ChatService(private val project: Project) {
    /** All callbacks run on the EDT. Run callbacks carry the chat and the id given by [runStarted]. */
    interface Listener {
        /** The attached files of the open chat changed. */
        fun contextChanged() {}
        /** Another chat was opened. */
        fun activeChanged() {}
        /** Chats were added, renamed or deleted, or their order changed. */
        fun sessionsChanged() {}
        fun messageAdded(s: ChatSession, m: ChatMessage) {}
        fun runStarted(s: ChatSession, runId: Long, phase: RunPhase) {}
        /** The context actually sent with the run's user message (chat only, when files are attached). */
        fun contextSent(s: ChatSession, runId: Long, summary: ContextSummary) {}
        fun runPhase(s: ChatSession, runId: Long, phase: RunPhase) {}
        fun reasoningDelta(s: ChatSession, runId: Long, text: String) {}
        fun textDelta(s: ChatSession, runId: Long, text: String) {}
        fun runEnded(s: ChatSession, runId: Long, outcome: RunOutcome) {}
        fun prefill(text: String) {}
        fun runningChanged() {}
    }

    /** EDT-only access. */
    private val chats = ChatSessions()
    val active: ChatSession get() = chats.active
    /** Most recent first. */
    val sessions: List<ChatSession> get() = chats.all

    private val listeners = ContainerUtil.createLockFreeCopyOnWriteList<Listener>()
    private var runSeq = 0L

    // Never inside the project folder, so a chat cannot be committed by mistake.
    private val store = ChatStore(PathManager.getConfigDir().resolve("local-ai-toolset").resolve("chats").resolve(project.locationHash))
    /** One thread: a delete always runs after the saves requested before it. Not tied to the project, so closing it loses nothing. */
    private val storeExecutor = AppExecutorUtil.createBoundedApplicationPoolExecutor("AI Chat Store", 1)

    init { load() }

    fun addListener(l: Listener, parent: Disposable) {
        listeners.add(l)
        Disposer.register(parent) { listeners.remove(l) }
    }

    private fun fire(f: Listener.() -> Unit) = listeners.forEach { it.f() }

    // ---- chats ----

    /** Opens an empty chat and keeps the others. */
    fun newChat() = switch { chats.newChat() }

    fun open(s: ChatSession) = switch { chats.open(s) }

    fun rename(s: ChatSession, title: String) {
        s.customTitle = title.trim()
        save(s)
        fire { sessionsChanged() }
    }

    /** Deletes [s] for good, also from disk. A run in progress is cancelled and its late events are ignored. */
    fun delete(s: ChatSession) {
        switch { chats.delete(s) }
        deleteFiles(listOf(s.id))
    }

    fun deleteAll() {
        val ids = chats.all.map { it.id }
        switch { chats.deleteAll() }
        deleteFiles(ids)
    }

    private fun switch(change: () -> Unit) {
        val before = active
        change()
        fire { sessionsChanged() }
        if (active !== before) fire { activeChanged() }
    }

    // ---- storage ----

    private fun load() {
        AiScope.get(project).cs.launch(Dispatchers.IO) {
            val loaded = try {
                store.loadAll { f, e -> LOG.warn("Cannot read chat $f", e) }.map(::restore)
            } catch (e: IOException) { LOG.warn("Cannot read the saved chats", e); return@launch }
            if (loaded.isNotEmpty()) withContext(Dispatchers.EDT) { switch { chats.addLoaded(loaded) } }
        }
    }

    private fun restore(c: StoredChat) = ChatSession(c.id, c.createdAt).also { s ->
        s.updatedAt = c.updatedAt
        s.customTitle = c.customTitle
        if (c.providerId != null && c.model != null) s.modelOverride = c.providerId to c.model
        s.history += c.messages
        // Files that no longer exist are left out.
        for (f in c.files) VirtualFileManager.getInstance().findFileByUrl(f.url)?.let { vf ->
            s.context += ContextItem(vf, if (f.firstLine != null && f.lastLine != null) f.firstLine..f.lastLine else null)
        }
    }

    /** Saves [s] in the background. Empty chats are not written. */
    private fun save(s: ChatSession) {
        if (s.isEmpty || s !in chats) return
        val copy = StoredChat(
            s.id, s.customTitle, s.createdAt, s.updatedAt, s.modelOverride?.first, s.modelOverride?.second,
            s.context.map { StoredFile(it.file.url, it.lines?.first, it.lines?.last) }, s.history.toList(),
        )
        storeExecutor.execute {
            try { store.save(copy) } catch (e: IOException) { LOG.warn("Cannot save chat ${copy.id}", e) }
        }
    }

    private fun deleteFiles(ids: List<String>) = storeExecutor.execute {
        val failed = ids.count { id ->
            try { store.delete(id); false } catch (e: IOException) { LOG.warn("Cannot delete chat $id", e); true }
        }
        // The user must know when something they deleted is still on disk.
        if (failed > 0 && !project.isDisposed) {
            Notifier.warning(project, "Chat not deleted from disk", "$failed chat file(s) could not be deleted and will be back after a restart. See the IDE log.")
        }
    }

    // ---- open chat ----

    fun addContext(items: List<ContextItem>) {
        val s = active
        var changed = false
        for (i in items) if (s.context.none { it.file == i.file && it.lines == i.lines }) { s.context.add(i); changed = true }
        if (changed) { save(s); fire { contextChanged() } }
    }

    fun removeContext(item: ContextItem) {
        if (active.context.remove(item)) { save(active); fire { contextChanged() } }
    }

    fun setModel(providerId: String, model: String) {
        active.modelOverride = providerId to model
        save(active)
    }

    fun prefill(text: String) = fire { prefill(text) }

    fun stop(s: ChatSession = active) { s.job?.cancel() }

    /** Re-sends the last user message after an error: drops it from history and sends it again. */
    fun retryLast(s: ChatSession) {
        if (s.isRunning) return
        val last = s.history.lastOrNull() ?: return
        if (last.role != Role.USER) return
        s.history.removeAt(s.history.size - 1)
        send(last.content, s.lastFeature, s.lastVars, last.apiContent, s.lastLoadVars, s.lastPreparing, s)
    }

    /** Asks the model to go on after an answer was cut off by the token limit. */
    fun continueAnswer(s: ChatSession) =
        send("Continue exactly where you stopped. Do not repeat what you already wrote.", session = s)

    /**
     * [loadVars], when given, runs off the EDT as the first step of the run (e.g. reading a commit), so the
     * answer bubble shows [preparing] at once and a failure is reported in the chat with Retry.
     */
    fun send(
        userText: String,
        feature: FeatureId = FeatureId.CHAT,
        vars: Map<String, String> = emptyMap(),
        apiContent: String? = null,
        loadVars: (suspend () -> Map<String, String>)? = null,
        preparing: String? = null,
        session: ChatSession = active,
    ) {
        val s = session
        if (s.isRunning || s !in chats) return
        s.lastFeature = feature
        s.lastVars = vars
        s.lastLoadVars = loadVars
        s.lastPreparing = preparing
        val userMsg = ChatMessage(Role.USER, userText, apiContent)
        s.history.add(userMsg)
        s.updatedAt = System.currentTimeMillis()
        save(s)
        fire { messageAdded(s, userMsg) }
        val snapshotContext = if (feature == FeatureId.CHAT) s.context.toList() else emptyList()
        val snapshotHistory = s.history.toList()
        val override = s.modelOverride
        val runId = ++runSeq
        val t0 = System.nanoTime()
        fun ms() = (System.nanoTime() - t0) / 1_000_000
        var providerId: String? = null
        var model = ""
        var firstOutputMs: Long? = null
        var phase: RunPhase = RunPhase.Preparing(
            preparing ?: if (snapshotContext.isEmpty()) "Preparing request…"
            else "Reading ${snapshotContext.size} file${if (snapshotContext.size == 1) "" else "s"}…",
        )
        val live = LiveRun(runId, phase)
        s.live = live
        val acc = StringBuilder()
        var reasoningChars = 0
        var reportedTokens: Int? = null
        fun stats() = RunStats(
            model, ms(), firstOutputMs,
            reportedTokens ?: ((acc.length + reasoningChars + 3) / 4), reportedTokens == null,
        )
        /** Delivers [f] on the EDT, only while this run is still the active one. */
        suspend fun onEdt(f: () -> Unit) = withContext(Dispatchers.EDT) { if (s.live === live) f() }
        suspend fun enter(p: RunPhase) {
            if (p == phase) return
            phase = p
            onEdt { live.phase = p; fire { runPhase(s, runId, p) } }
        }
        /** Ends the run: records the partial/complete answer, clears the job, notifies. */
        fun finishOnEdt(keepAnswer: Boolean, outcome: RunOutcome) {
            if (s.live !== live) return // the chat was deleted
            if (keepAnswer && acc.isNotEmpty()) s.history.add(ChatMessage(Role.ASSISTANT, acc.toString(), model = model.ifBlank { null }))
            s.job = null
            s.live = null
            s.updatedAt = System.currentTimeMillis()
            save(s)
            fire { runEnded(s, runId, outcome) }
            fire { runningChanged() }
            fire { sessionsChanged() }
        }
        fire { runStarted(s, runId, phase) }
        s.job = AiScope.get(project).cs.launch {
            try {
                val prepared = withContext(Dispatchers.IO) {
                    val settings = AiToolsetSettings.get()
                    var eff: EffectiveFeature = FeatureResolver.resolve(
                        settings.feature(feature), ProjectOverrides.of(project)?.read(feature), settings.state.providers,
                    )
                    if (override != null && feature == FeatureId.CHAT) {
                        val p = settings.provider(override.first)
                        if (p != null) eff = eff.copy(provider = p, endpointType = com.undici77.aitoolset.llm.ProviderType.fromKey(p.type), model = override.second)
                    }
                    providerId = eff.provider.id
                    model = eff.model
                    val (ctx, summary) = if (feature == FeatureId.CHAT) buildContext(snapshotContext, eff.maxContextChars) else "" to null
                    val allVars = vars + loadVars?.invoke().orEmpty() + ("context" to ctx)
                    val system = TemplateEngine.render(eff.systemPrompt, allVars)
                    val messages = snapshotHistory.toMutableList()
                    val lastIdx = messages.lastIndex
                    var renderedApi: String? = null
                    if (eff.userTemplate.isNotBlank() && lastIdx >= 0 && messages[lastIdx].role == Role.USER) {
                        val rendered = TemplateEngine.render(eff.userTemplate, allVars + ("input" to userText))
                        messages[lastIdx] = messages[lastIdx].copy(apiContent = rendered)
                        renderedApi = rendered
                    }
                    Prepared(
                        ChatRequest(eff.model, system.ifBlank { null }, messages, eff.temperature, eff.maxTokens, eff.reasoningEffort),
                        FeatureResolver.endpoint(eff.provider), renderedApi, eff.provider.name.ifBlank { eff.provider.id }, summary,
                    )
                }
                prepared.renderedApi?.let { api ->
                    // Keep the rendered content in history so follow-up questions still see it (e.g. the commit diff).
                    withContext(Dispatchers.EDT) {
                        // By identity: an older question may have the same text.
                        val idx = s.history.indexOfLast { it === userMsg }
                        if (idx >= 0) s.history[idx] = userMsg.copy(apiContent = api)
                    }
                }
                prepared.summary?.let { sum -> onEdt { fire { contextSent(s, runId, sum) } } }
                enter(RunPhase.Connecting(prepared.providerName))
                var finish = FinishReason.UNKNOWN
                LlmClients.create(prepared.endpoint).streamEvents(prepared.request) { ev ->
                    when (ev) {
                        StreamEvent.Connected -> enter(RunPhase.Waiting(model))
                        is StreamEvent.Reasoning -> {
                            if (firstOutputMs == null) firstOutputMs = ms()
                            reasoningChars += ev.text.length
                            enter(RunPhase.Thinking)
                            onEdt { live.reasoning.append(ev.text); fire { reasoningDelta(s, runId, ev.text) } }
                        }
                        is StreamEvent.Text -> {
                            if (firstOutputMs == null) firstOutputMs = ms()
                            acc.append(ev.text)
                            enter(RunPhase.Writing)
                            onEdt { live.text.append(ev.text); fire { textDelta(s, runId, ev.text) } }
                        }
                        is StreamEvent.Finished -> { finish = ev.reason; reportedTokens = ev.outputTokens }
                    }
                }
                val st = stats()
                withContext(Dispatchers.EDT) {
                    finishOnEdt(true, if (finish == FinishReason.LENGTH) RunOutcome.Truncated(st) else RunOutcome.Done(st))
                }
            } catch (e: CancellationException) {
                val st = if (model.isEmpty()) null else stats()
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.EDT) { finishOnEdt(true, RunOutcome.Stopped(st)) }
                throw e
            } catch (e: Throwable) {
                val msg = Notifier.describe(e, providerId)
                val st = if (model.isEmpty()) null else stats()
                // A failed partial answer is not kept: Retry re-sends the question.
                withContext(Dispatchers.EDT) { finishOnEdt(false, RunOutcome.Failed(msg, Notifier.isSettingsFixable(e), st)) }
            }
        }
        fire { runningChanged() }
        fire { sessionsChanged() }
    }

    private class Prepared(
        val request: ChatRequest, val endpoint: Endpoint, val renderedApi: String?, val providerName: String, val summary: ContextSummary?,
    )

    /** Reads files off the EDT. Items that do not fit the budget are replaced by an "omitted" line. */
    private suspend fun buildContext(items: List<ContextItem>, budget: Int): Pair<String, ContextSummary?> {
        if (items.isEmpty()) return "" to null
        val sb = StringBuilder()
        val sent = mutableListOf<String>()
        val omitted = mutableListOf<String>()
        for (item in items) {
            val block = readAction { render(item) } ?: continue
            if (sb.length + block.length > budget) { sb.append("[omitted: ${item.label}, too large]\n"); omitted += item.label }
            else { sb.append(block); sent += item.label }
        }
        val text = sb.toString().trimEnd()
        return text to ContextSummary(sent, omitted, text.length).takeIf { sent.isNotEmpty() || omitted.isNotEmpty() }
    }

    private fun render(item: ContextItem): String? {
        val f: VirtualFile = item.file
        if (!f.isValid) return null
        val text = runCatching { VfsUtilCore.loadText(f) }.getOrNull() ?: return null
        val body = item.lines?.let { r ->
            val lines = text.lines()
            lines.subList((r.first - 1).coerceIn(0, lines.size), r.last.coerceIn(0, lines.size)).joinToString("\n")
        } ?: text
        val rel = ProjectFileIndex.getInstance(project).getContentRootForFile(f)?.let { VfsUtilCore.getRelativePath(f, it) } ?: f.name
        val range = item.lines?.let { " (lines ${it.first}-${it.last})" }.orEmpty()
        return "## $rel$range\n```${f.extension.orEmpty()}\n$body\n```\n"
    }

    private companion object {
        val LOG = logger<ChatService>()
    }
}
