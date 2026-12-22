package com.undici77.aitoolset.chat

import com.undici77.aitoolset.config.FeatureId
import com.undici77.aitoolset.llm.ChatMessage
import kotlinx.coroutines.Job
import java.util.UUID

/** The answer being generated in a chat: enough to show it again if its view is created while it runs. */
class LiveRun(val id: Long, var phase: RunPhase) {
    val text = StringBuilder()
    val reasoning = StringBuilder()
}

/** One conversation, with its own files, model, unsent text and running answer. EDT-only access. */
class ChatSession(val id: String = UUID.randomUUID().toString(), val createdAt: Long) {
    /** Last question or answer; the chat list is sorted by it. */
    var updatedAt = createdAt
    /** Set by the user with Rename; blank = [autoTitle] of the first question. */
    var customTitle = ""
    val context = mutableListOf<ContextItem>()
    /** USER/ASSISTANT only. */
    val history = mutableListOf<ChatMessage>()
    /** (providerId, model) chosen in the panel's combo box; null = feature config. */
    var modelOverride: Pair<String, String>? = null
    /** Unsent text of the input field. Not saved on disk. */
    var draft = ""

    /** What Retry needs to send the last question again. */
    var lastFeature = FeatureId.CHAT
    var lastVars: Map<String, String> = emptyMap()
    var lastLoadVars: (suspend () -> Map<String, String>)? = null
    var lastPreparing: String? = null

    @Volatile var job: Job? = null
    /** The run whose events are still delivered; null = none. */
    var live: LiveRun? = null

    val isRunning: Boolean get() = job?.isActive == true
    val isEmpty: Boolean get() = history.isEmpty()
    val title: String get() = customTitle.ifBlank { history.firstOrNull()?.let { autoTitle(it.content) } ?: NEW_CHAT }

    /** Cancels the run, if any; its late events are ignored and its answer is dropped. */
    fun abandonRun() {
        live = null
        job?.cancel()
        job = null
    }

    companion object {
        const val NEW_CHAT = "New Chat"
        private const val MAX_TITLE = 50

        /** First non-blank line of [question], at most 50 characters. */
        fun autoTitle(question: String): String {
            val line = question.lineSequence().map { it.trim().replace(Regex("\\s+"), " ") }.firstOrNull { it.isNotEmpty() } ?: return NEW_CHAT
            return if (line.length <= MAX_TITLE) line else line.take(MAX_TITLE - 1).trimEnd() + "…"
        }
    }
}

/** The chats of one project and which one is open. There is always an open chat. EDT-only access. */
class ChatSessions(private val now: () -> Long = System::currentTimeMillis) {
    private val sessions = mutableListOf<ChatSession>()

    var active: ChatSession = create()
        private set

    /** Most recent first. */
    val all: List<ChatSession> get() = sessions.sortedByDescending { it.updatedAt }

    operator fun contains(s: ChatSession) = s in sessions

    private fun create() = ChatSession(createdAt = now()).also { sessions.add(it) }

    /**
     * Opens an empty chat: the open one or another one if already empty, so empty chats never pile up.
     * A chat created here starts with the attached files and the model of the chat that was open.
     */
    fun newChat(): ChatSession {
        if (active.isEmpty) return active
        val from = active
        active = sessions.firstOrNull { it.isEmpty } ?: create().also {
            it.context += from.context
            it.modelOverride = from.modelOverride
        }
        return active
    }

    /** Opens [s]. The chat left behind is dropped when it holds nothing at all. */
    fun open(s: ChatSession) {
        if (s !in sessions || s === active) return
        val left = active
        active = s
        if (left.isEmpty && left.draft.isBlank() && left.context.isEmpty()) sessions.remove(left)
    }

    /** Removes [s] and stops its answer. If it was open, the most recent other chat opens, or a new one. */
    fun delete(s: ChatSession) {
        if (!sessions.remove(s)) return
        s.abandonRun()
        if (s === active) active = all.firstOrNull() ?: create()
    }

    fun deleteAll() {
        sessions.forEach { it.abandonRun() }
        sessions.clear()
        active = create()
    }

    /** Adds the chats read from disk. The most recent one opens unless the user already started something. */
    fun addLoaded(loaded: List<ChatSession>) {
        val known = sessions.mapTo(HashSet()) { it.id }
        sessions += loaded.filter { it.id !in known }
        val a = active
        if (a.isEmpty && a.draft.isBlank() && a.context.isEmpty()) all.firstOrNull { !it.isEmpty }?.let(::open)
    }
}
