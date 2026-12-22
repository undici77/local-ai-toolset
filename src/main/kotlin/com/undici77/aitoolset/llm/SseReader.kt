package com.undici77.aitoolset.llm

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.UncheckedIOException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/** One SSE event: `event:` name (nullable) and the joined `data:` payload. */
data class SseEvent(val event: String?, val data: String)

/** Feed lines one at a time; returns a completed event when a blank line terminates it. */
class SseParser {
    private var event: String? = null
    private val data = StringBuilder()

    fun feed(line: String): SseEvent? {
        if (line.isEmpty()) {
            if (data.isEmpty() && event == null) return null
            val ev = SseEvent(event, data.toString())
            event = null
            data.setLength(0)
            return ev
        }
        if (line.startsWith(":")) return null // comment
        val idx = line.indexOf(':')
        val field = if (idx < 0) line else line.substring(0, idx)
        var value = if (idx < 0) "" else line.substring(idx + 1)
        if (value.startsWith(" ")) value = value.substring(1)
        when (field) {
            "event" -> event = value
            "data" -> {
                if (data.isNotEmpty()) data.append('\n')
                data.append(value)
            }
        }
        return null
    }

    fun flush(): SseEvent? = feed("")
}

/** [onOpen] runs once the server answered 2xx. [onEvent] returns false to stop reading. */
suspend fun HttpClient.streamSse(request: HttpRequest, onOpen: suspend () -> Unit = {}, onEvent: suspend (SseEvent) -> Boolean) {
    val resp = sendAsync(request, HttpResponse.BodyHandlers.ofLines()).await()
    val code = resp.statusCode()
    val stream = resp.body()
    if (code !in 200..299) {
        val body = withContext(Dispatchers.IO) {
            val sb = StringBuilder()
            stream.use { s ->
                val it = s.iterator()
                while (it.hasNext() && sb.length < 2000) sb.append(it.next()).append('\n')
            }
            sb.toString().take(2000).trim()
        }
        throw httpError(code, body)
    }
    try {
        coroutineScope {
            // Reading a line blocks and ignores cancellation: closing the stream ends it at once, and tells the server to stop.
            val closer = launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { stream.close() } }
            try {
                onOpen()
                withContext(Dispatchers.IO) { readEvents(stream.iterator(), onEvent) }
            } catch (e: IOException) {
                ensureActive() // closed by a cancellation: report that, not a read error
                throw e
            } finally { closer.cancel() }
        }
    } finally { stream.close() }
}

private suspend fun readEvents(lines: Iterator<String>, onEvent: suspend (SseEvent) -> Boolean) {
    val parser = SseParser()
    while (true) {
        val line = try {
            if (!lines.hasNext()) break
            lines.next()
        } catch (e: UncheckedIOException) {
            currentCoroutineContext().ensureActive()
            throw e.cause ?: e
        }
        currentCoroutineContext().ensureActive()
        if (line.startsWith("{")) { // NDJSON without the `data:` prefix
            if (!onEvent(SseEvent(null, line))) return
            continue
        }
        val ev = parser.feed(line)
        if (ev != null && !onEvent(ev)) return
    }
    currentCoroutineContext().ensureActive()
    parser.flush()?.let { onEvent(it) }
}
