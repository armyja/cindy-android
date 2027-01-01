package dev.armyja.cindylite.ui

import dev.armyja.cindylite.tasks.TaskAttachment
import org.junit.Assert.*
import org.junit.Test

class ChatFileSaveTest {
    @Test fun saveTargetOnlyAcceptsContentUrisWithAnAuthority() {
        assertTrue(validChatSaveUri("content://com.android.externalstorage.documents/document/primary%3ADownload%2Freport.pdf"))
        assertTrue(validChatSaveUri("content://com.example.provider/reports/1"))
        for (bad in listOf("file:///sdcard/report.pdf", "https://example.org/report.pdf",
            "content:///report.pdf", "content://", "content://authority", "content://authority/path\n",
            "content://authority/path\u202E")) {
            assertFalse(bad, validChatSaveUri(bad))
        }
    }

    @Test fun savedFileMustHaveSafeNameBytesAndMime() {
        val base = TaskAttachment("report.pdf", "application/pdf", "%PDF".toByteArray())
        assertTrue(safeChatFile(base))
        for (bad in listOf(
            base.copy(name = "../report.pdf"), base.copy(name = "a/b.pdf"),
            base.copy(name = "a\\b.pdf"), base.copy(name = "report:1.pdf"),
            base.copy(name = "report\u202E.pdf"), base.copy(name = "report\n.pdf"),
            base.copy(name = "\u2066report.pdf"), base.copy(name = "."), base.copy(name = ""),
            base.copy(bytes = byteArrayOf()),
            base.copy(bytes = ByteArray(TaskAttachment.MAX_BYTES + 1)),
            base.copy(mime = "application/pdf; bad\n"),
            base.copy(mime = "a".repeat(513))
        )) {
            assertFalse(bad.toString(), safeChatFile(bad))
        }
    }
}
