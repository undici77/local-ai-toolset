package com.undici77.aitoolset.chat

import com.undici77.aitoolset.llm.ChatMessage
import com.undici77.aitoolset.llm.Role
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

/** An attached file: its [url] and lines, never its content. */
data class StoredFile(val url: String, val firstLine: Int? = null, val lastLine: Int? = null)

/** Immutable copy of a chat, as written on disk. */
data class StoredChat(
    val id: String,
    val customTitle: String,
    val createdAt: Long,
    val updatedAt: Long,
    val providerId: String?,
    val model: String?,
    val files: List<StoredFile>,
    val messages: List<ChatMessage>,
)

/** One JSON file per chat in [dir]. Pure java.nio; the caller runs it off the EDT, one call at a time. */
class ChatStore(private val dir: Path) {
    private fun file(id: String): Path {
        require(ID.matches(id)) { "Invalid chat id" }
        return dir.resolve("$id.json")
    }

    /** Every readable chat. [onError] gets the files that are not; they are left in place. */
    fun loadAll(onError: (Path, Exception) -> Unit = { _, _ -> }): List<StoredChat> {
        if (!Files.isDirectory(dir)) return emptyList()
        val files = Files.newDirectoryStream(dir, "*.json").use { it.toList() }
        return files.mapNotNull { f ->
            try {
                decode(Files.readString(f)).also { require(f.fileName.toString() == "${it.id}.json") { "id does not match the file name" } }
            } catch (e: Exception) { onError(f, e); null }
        }
    }

    /** Writes a temporary file, then moves it, so a crash never leaves half a chat. */
    fun save(chat: StoredChat) {
        val target = file(chat.id)
        Files.createDirectories(dir)
        val tmp = dir.resolve("${chat.id}.tmp")
        Files.writeString(tmp, encode(chat))
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    fun delete(id: String) {
        Files.deleteIfExists(file(id))
        Files.deleteIfExists(dir.resolve("$id.tmp"))
    }

    companion object {
        private val ID = Regex("[A-Za-z0-9-]{1,64}")
        private const val VERSION = 1

        fun encode(c: StoredChat): String {
            fun obj(vararg p: Pair<String, JsonElement?>) = JsonObject(p.mapNotNull { (k, v) -> v?.let { k to it } }.toMap())
            return obj(
                "format_version" to JsonPrimitive(VERSION),
                "id" to JsonPrimitive(c.id),
                "custom_title" to c.customTitle.ifBlank { null }?.let(::JsonPrimitive),
                "created_at" to JsonPrimitive(c.createdAt),
                "updated_at" to JsonPrimitive(c.updatedAt),
                "provider_id" to c.providerId?.let(::JsonPrimitive),
                "model" to c.model?.let(::JsonPrimitive),
                "files" to JsonArray(c.files.map { f ->
                    obj("url" to JsonPrimitive(f.url), "first_line" to f.firstLine?.let { JsonPrimitive(it) }, "last_line" to f.lastLine?.let { JsonPrimitive(it) })
                }),
                "messages" to JsonArray(c.messages.map { m ->
                    obj(
                        "role" to JsonPrimitive(m.role.name.lowercase()),
                        "content" to JsonPrimitive(m.content),
                        "api_content" to m.apiContent?.let(::JsonPrimitive),
                        "model" to m.model?.let(::JsonPrimitive),
                    )
                }),
            ).toString()
        }

        fun decode(json: String): StoredChat {
            val o = Json.parseToJsonElement(json) as? JsonObject ?: throw IllegalArgumentException("not a JSON object")
            fun JsonObject.prim(k: String) = this[k] as? JsonPrimitive
            fun JsonObject.str(k: String) = prim(k)?.takeIf { it.isString }?.contentOrNull
            fun JsonObject.list(k: String) = (this[k] as? JsonArray).orEmpty().filterIsInstance<JsonObject>()
            fun <T : Any> need(v: T?, k: String): T = requireNotNull(v) { "missing '$k'" }
            val version = need(o.prim("format_version")?.intOrNull, "format_version")
            require(version == VERSION) { "unsupported format_version $version" }
            return StoredChat(
                id = need(o.str("id"), "id"),
                customTitle = o.str("custom_title").orEmpty(),
                createdAt = need(o.prim("created_at")?.longOrNull, "created_at"),
                updatedAt = need(o.prim("updated_at")?.longOrNull, "updated_at"),
                providerId = o.str("provider_id"),
                model = o.str("model"),
                files = o.list("files").mapNotNull { f ->
                    f.str("url")?.let { StoredFile(it, f.prim("first_line")?.intOrNull, f.prim("last_line")?.intOrNull) }
                },
                messages = o.list("messages").map { m ->
                    ChatMessage(
                        Role.valueOf(need(m.str("role"), "role").uppercase()),
                        need(m.str("content"), "content"), m.str("api_content"), m.str("model"),
                    )
                },
            )
        }
    }
}
