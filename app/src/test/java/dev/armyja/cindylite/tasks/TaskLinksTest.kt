package dev.armyja.cindylite.tasks

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TaskLinksTest {
    @Test fun acceptsOfficialAndLegacyDestinations() {
        val expected = TaskReference("task_123-abc")
        assertEquals(expected, parseTaskReference("cindy://session/task_123-abc"))
        assertEquals(expected, parseTaskReference("xdt-maker://session/task_123-abc/"))
        assertEquals(expected, parseTaskReference("cindy://session/task_123-abc?message=&device=#top"))
    }

    @Test fun preservesDeviceAndMessageRegardlessOfQueryOrder() {
        val expected = TaskReference("s", "mac/1", messageId = "input+42")
        assertEquals(expected, parseTaskReference("cindy://session/s?device=mac%2F1&message=input%2B42"))
        assertEquals(expected, parseTaskReference("xdt-maker://session/s?message=input%2B42&device=mac%2F1#top"))
        assertEquals(TaskReference("s", "mac"), parseTaskReference("cindy://session/s?message=%ZZ&device=mac"))
    }

    @Test fun decodesComponentsOnceAndNeverTakesLabelFromUrl() {
        val url = "cindy://session/a%2Fb%20%F0%9F%90%B3?device=mac%252F1&label=wrong&message=m%26x%3D2"
        assertEquals(TaskReference("a/b 🐳", "mac%2F1", messageId = "m&x=2"), parseTaskReference(url))
    }

    @Test fun requiresExactInternalLinkAndUnambiguousRoute() {
        val link = "cindy://session/ok"
        listOf(
            "ok", "[[task:ok]]", "[任务]($link)", "see $link", "$link more", "$link\n",
            "https://session/ok", "https://example.org/?next=$link", "intent://session/ok",
            "cindy://session.example/ok", "cindy://session@other/ok", "cindy://project/ok",
            "cindy://session/", "cindy://session//ok", "$link/extra", "cindy://session/%2E%2E",
            "$link%ZZ", "$link%00", "$link%0D%0A", "$link%C0%80", "$link%E2%80%AE",
            "$link?device=%ZZ", "$link?device=a&device=b", "$link?device=a%0A",
            "$link?device=a&redirect=https://example.org", link + "a".repeat(8192)
        ).forEach { url -> assertNull(url, parseTaskReference(url)) }
    }
}
