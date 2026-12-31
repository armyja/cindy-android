package dev.armyja.cindylite.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class BuddyAvatarTest {
    private val path = "/cindy/public/avatar/owner-1/a_1.png"

    @Test fun onlyPublicGlobalImageObjectsPass() {
        listOf("hotfix", "oss").forEach { host ->
            val input = "https://$host.cindy.app$path"
            assertEquals(input, buddyAvatarUrl(input)?.toString())
        }
    }

    @Test fun rejectsOtherLocationsCredentialsAndPathTricks() {
        val origin = "https://hotfix.cindy.app"
        listOf(
            null, "", "🐈", "cindy://avatar/preset/cindy", "cindy-media://blobs/a.png",
            "http://hotfix.cindy.app$path", "file://$path", "https://127.0.0.1$path",
            "https://hotfix.cindy.app.example.invalid$path", "https://user@hotfix.cindy.app$path",
            "https://hotfix.cindy.app@example.invalid$path", "$origin:8443$path",
            "$origin$path?token=denied", "$origin$path#fragment", "$origin$path\n",
            "$origin/cindy/public/avatar/../avatar/owner/a.png",
            "$origin/cindy/public/avatar/owner%2favatar/a.png",
            "$origin/cindy/public/avatar/owner\\a.png",
            "$origin/cindy/public/avatar/owner/file.svg", "$origin/api/oss/presign-put",
            "$origin/cindy/public/avatar/" + "x".repeat(1024) + "/a.png"
        ).forEach { assertNull(it, buddyAvatarUrl(it)) }
    }
}
