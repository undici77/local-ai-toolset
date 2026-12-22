package com.undici77.aitoolset.chat

import com.undici77.aitoolset.llm.ChatMessage
import com.undici77.aitoolset.llm.Role
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files

class ChatStoreTest {
    @get:Rule val tmp = TemporaryFolder()
    private val dir by lazy { tmp.root.toPath().resolve("chats/project") }
    private val store by lazy { ChatStore(dir) }

    private fun chat(id: String = "chat-1") = StoredChat(
        id, "Título \"x\"", 10, 20, "ollama", "qwen",
        listOf(StoredFile("file:///a b.cpp"), StoredFile("file:///c.h", 3, 9)),
        listOf(
            ChatMessage(Role.USER, "line 1\nline 2 \\ 日本 😀", apiContent = "diff"),
            ChatMessage(Role.ASSISTANT, "```c\nint a;\n```", model = "qwen"),
        ),
    )

    private fun files() = Files.list(dir).use { s -> s.map { it.fileName.toString() }.toList().sorted() }

    @Test fun roundTrip() {
        store.save(chat())
        assertEquals(listOf(chat()), store.loadAll())
        assertEquals(listOf("chat-1.json"), files()) // no temporary file left
    }

    @Test fun roundTripWithoutOptionalFields() {
        val c = StoredChat("c", "", 1, 2, null, null, emptyList(), listOf(ChatMessage(Role.USER, "q")))
        assertEquals(c, ChatStore.decode(ChatStore.encode(c)))
    }

    @Test fun saveReplacesTheOldVersion() {
        store.save(chat())
        store.save(chat().copy(customTitle = "new"))
        assertEquals("new", store.loadAll().single().customTitle)
    }

    @Test fun deleteRemovesTheFile() {
        store.save(chat("a")); store.save(chat("b"))
        Files.writeString(dir.resolve("a.tmp"), "left by a crash")
        store.delete("a")
        assertEquals(listOf("b.json"), files())
        store.delete("a") // already gone: fine
    }

    @Test fun brokenFilesAreReportedAndLeftInPlace() {
        store.save(chat("good"))
        Files.writeString(dir.resolve("broken.json"), "{ \"id\": ")
        Files.writeString(dir.resolve("future.json"), ChatStore.encode(chat("future")).replace("\"format_version\":1", "\"format_version\":99"))
        Files.writeString(dir.resolve("renamed.json"), ChatStore.encode(chat("other")))
        val bad = mutableListOf<String>()
        assertEquals(listOf("good"), store.loadAll { f, _ -> bad += f.fileName.toString() }.map { it.id })
        assertEquals(listOf("broken.json", "future.json", "renamed.json"), bad.sorted())
        assertEquals(4, files().size)
    }

    @Test fun missingFolderIsEmpty() {
        assertTrue(store.loadAll().isEmpty())
        assertFalse(Files.exists(dir))
    }

    @Test fun idsCannotLeaveTheFolder() {
        assertThrows(IllegalArgumentException::class.java) { store.delete("../x") }
        assertThrows(IllegalArgumentException::class.java) { store.save(chat("a/b")) }
    }

    @Test fun longChat() {
        val c = chat().copy(messages = List(400) { ChatMessage(if (it % 2 == 0) Role.USER else Role.ASSISTANT, "x".repeat(20_000)) })
        store.save(c)
        assertEquals(c, store.loadAll().single())
    }

    @Test fun keysAreSnakeCase() {
        val keys = Regex("\"([A-Za-z_]+)\":").findAll(ChatStore.encode(chat())).map { it.groupValues[1] }.toSet()
        assertTrue(keys.toString(), keys.all { it == it.lowercase() })
    }
}
