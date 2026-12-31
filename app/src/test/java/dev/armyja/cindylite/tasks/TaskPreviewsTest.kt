package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.LocalizedTest
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TaskPreviewsTest : LocalizedTest() {
    private val task = Task("s", "title", null, "codex", "model", 42, false, "", activityAt = 41)
    private val key = RecentHistory.Key("owner", "device", task.id)

    @Test fun onlyReusesTheSameActivityWithinTheSameAccountAndDevice() {
        val previews = TaskPreviews()
        previews.resolve(key, task.copy(preview = "last"))
        assertEquals("last", previews.resolve(key, task).preview)
        assertEquals("", previews.resolve(key.copy(source = "other"), task).preview)
        assertEquals("", previews.resolve(key.copy(owner = "other"), task).preview)
        assertEquals("", previews.resolve(key, task.copy(activityAt = 45)).preview)
        previews.resolve(key, task.copy(preview = "last"))
        assertEquals("", previews.resolve(key, task.copy(clearedAt = 41)).preview)
    }

    @Test fun avoidsToolsSummariesAndClientMetadata() {
        val cache = TaskPreviews()
        val history = listOf(
            Message("user", "user", "hi", 41),
            Message("answer", "assistant", "first\nsecond", 42),
            Message("tool", "system", "使用工具 · Test", 43),
            Message("pending/1", "user", "not sent", 44)
        )
        assertEquals("first second", cache.resolve(key, task, history).preview)
        assertEquals("stream", cache.resolve(key, task.copy(running = true), history, "stream").preview)
        assertEquals("", JSONObject("""{"id":"s","summary":"wrong"}""").task().preview)
        assertEquals("hello", previewLine("[客户端说明] hidden\n\nhello"))
        assertEquals("［互动内容］", previewLine("```cindy-ui\n{}\n```"))
    }

    @Test fun evictionAndLogoutRemoveCachedText() {
        val cache = TaskPreviews(1)
        cache.resolve(key, task.copy(preview = "first"))
        cache.resolve(key.copy(id = "j"), task.copy(id = "j", preview = "second"))
        assertEquals("", cache.resolve(key, task).preview)
        cache.clear()
        assertEquals("", cache.resolve(key.copy(id = "j"), task.copy(id = "j")).preview)
    }
}
