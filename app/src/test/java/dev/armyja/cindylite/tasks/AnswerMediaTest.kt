package dev.armyja.cindylite.tasks

import org.junit.Assert.*
import org.junit.Test

class AnswerMediaTest {
    @Test fun controlsAreRejectedBeforeTrimmingWhileSchemesAreCaseInsensitive() {
        for (value in listOf("doc.png\n", "\timage.png", "doc\u200b.png", "a\u2028.mp4",
            "https://host/a b", "blob:xxx", "content://media", "http://", "javascript:noop")) {
            assertNull(answerSource(value))
        }
        assertEquals("cindy-media://blobs/Key.webp", answerSource(" CINDY-MeDiA://blobs/Key.webp "))
        assertEquals("my file.png", answerSource("my file.png"))
    }

    @Test fun workspaceContainmentIsIdenticalForEveryMediaType() {
        for (leaf in listOf("test.png", "demo.mp4", "file.mp3")) {
            val unix = requireNotNull(AnswerWorkspaceFile.resolve("/project", "./my files/$leaf"))
            assertEquals("/project/my files/$leaf", unix.fullPath)
            assertEquals("/project/my files", unix.parent)
            val win = requireNotNull(AnswerWorkspaceFile.resolve("D:\\project", "assets\\$leaf"))
            assertEquals("D:\\project\\assets\\$leaf", win.fullPath)
            assertEquals("D:\\project\\assets", win.parent)
            assertEquals(leaf, win.name)
            assertFalse(win.toString().contains("project"))
            for (bad in listOf("../", "C:/", "/", "~/", "a//", "a/./", "a/../", "x://", "a/%2e/", "a/\u202e", ".ssh/")) {
                assertNull(bad, AnswerWorkspaceFile.resolve("/project", bad + leaf))
            }
            assertNull(AnswerWorkspaceFile.resolve("D:\\project", "CON/$leaf"))
            assertNull(AnswerWorkspaceFile.resolve(null, leaf))
        }
    }
}
