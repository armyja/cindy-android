package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.im.CompanionActor
import dev.armyja.cindylite.net.Computer
import org.junit.Assert.*
import org.junit.Test

class BuddyRosterTest : dev.armyja.cindylite.LocalizedTest() {
    @Test fun hostActivityNeverSubstitutesForAMissingMessageTimestamp() = kotlinx.coroutines.test.runTest {
        val response = mentionRoster()
        val display = response.getJSONArray("items").getJSONObject(0).getJSONObject("display")
            .put("preview", "latest").put("timestamp", 1200L).put("lastReplyAt", 900L)
        val api = WorkspaceApi { _, _ -> response }
        assertNull(api.buddies().single().messageAt)
        display.put("teammateActivity", org.json.JSONObject().put("phase", "completed"))
        assertEquals(900L, api.buddies().single().messageAt)
        display.put("lastMessageAt", 1100L)
        assertEquals(1100L, api.buddies().single().messageAt)
        display.put("preview", "")
        assertNull(api.buddies().single().messageAt)
    }

    private val mac = Computer("mac", "MacBook", "darwin", true, true, false)
    private val other = Computer("pc", "Windows PC", "win32", true, true, false)
    private val writer = CompanionActor("cloud-1", "writer", "小安", "mac", "🐱")

    private fun buddy(
        id: String, name: String = id, session: String = "room-$id",
        unread: BuddyUnread = BuddyUnread()
    ) = Buddy(id, name, "", session, "🌿", "电脑预览", unread)

    private fun task(id: String = "task", owner: String? = "writer", extra: Task = Task("x", "", null, "", "", 0, false, "")) =
        extra.copy(id = id, buddyId = owner)

    private fun board(
        computer: Computer = mac,
        tasks: List<Task> = emptyList(),
        attention: List<Attention> = emptyList(),
        runs: Map<String, UnreadRuns> = emptyMap()
    ) = BoardSnapshot(computer, tasks, attention, unreadRuns = runs)

    private fun rows(
        cloud: List<CloudPartner> = emptyList(),
        local: Map<Computer, List<Buddy>> = emptyMap(),
        boards: List<BoardSnapshot> = emptyList(),
        account: String? = "acct",
        cloudAccount: String? = "acct"
    ) = buildBuddyRoster(cloud, local, boards, account, cloudAccount)

    @Test fun timeFollowsTheShownMessageAndNeverComesFromAnotherPreviewOrAccount() {
        val local = mapOf(mac to listOf(buddy("writer").copy(messageAt = 200)))
        val cloud = CloudPartner(writer, true, "new", messageAt = 300)
        fun merged(row: CloudPartner) = rows(listOf(row), local).single()
        assertEquals(300L, merged(cloud).messageAt)
        assertNull(merged(cloud.copy(messageAt = null)).messageAt)
        assertEquals(200L, merged(cloud.copy(preview = "")).messageAt)
        assertEquals(200L, rows(listOf(cloud), local, cloudAccount = "other").single().messageAt)
        val cleared = merged(cloud.copy(preview = "", clearedAt = 230))
        assertTrue(cleared.detail.isBlank())
        assertNull(cleared.messageAt)
    }

    @Test fun sameHostCloudAndLocalMergeOnceWhileOtherHostsAndAccountsStaySeparate() {
        val local = buddy("writer", unread = BuddyUnread(lastReplyAt = 300, lastReadAt = 100, unreadCount = 2))
        val merged = rows(
            cloud = listOf(CloudPartner(writer, unread = false, preview = "云端最新")),
            local = mapOf(mac to listOf(local))
        ).single()
        assertEquals("cloud/cloud-1", merged.key)
        assertEquals("小安", merged.title)
        assertEquals("云端最新", merged.detail)
        assertSame(writer, merged.actor)
        assertSame(local, merged.buddy)
        assertEquals(mac, merged.computer)
        assertTrue(merged.unread)

        val bothRead = rows(
            cloud = listOf(CloudPartner(writer, unread = false)),
            local = mapOf(mac to listOf(buddy("writer", unread = BuddyUnread(200, 200, 0))))
        ).single()
        assertFalse(bothRead.unread)

        val differentHost = rows(
            cloud = listOf(CloudPartner(writer, unread = true)),
            local = mapOf(other to listOf(buddy("writer")))
        )
        assertEquals(2, differentHost.size)
        assertTrue(differentHost.single { it.actor != null }.unread)
        assertFalse(differentHost.single { it.actor == null }.unread)

        val wrongAccount = rows(
            cloud = listOf(CloudPartner(writer, unread = true, confirmedMainReadAt = 300)),
            local = mapOf(mac to listOf(buddy("writer", unread = BuddyUnread(300, 100, 1)))),
            account = "one",
            cloudAccount = "two"
        ).single()
        assertNull(wrongAccount.actor)
        assertTrue(wrongAccount.unread)
    }

    @Test fun migratedOrOtherHostTasksNeverCrossPartnerRows() {
        val oldHost = mac.copy(id = "old", name = "Old")
        val newActor = writer.copy(homeDeviceId = "new")
        val oldLocal = buddy("writer", unread = BuddyUnread())
        val rows = rows(
            cloud = listOf(CloudPartner(newActor, unread = true)),
            local = mapOf(oldHost to listOf(oldLocal)),
            boards = listOf(board(oldHost, listOf(task("old-task", "writer")),
                listOf(Attention("old-task", "Done", "completed"))))
        )
        assertEquals(2, rows.size)
        val cloudRow = rows.single { it.actor != null }
        val localRow = rows.single { it.actor == null }
        assertEquals("new", cloudRow.actor?.homeDeviceId)
        assertNull(cloudRow.computer)
        assertNull(cloudRow.buddy)
        assertTrue(cloudRow.unread)
        assertEquals(oldHost, localRow.computer)
        assertFalse(localRow.unread)

        val onlyOldTask = rows(
            cloud = listOf(CloudPartner(newActor, unread = false)),
            boards = listOf(board(oldHost, listOf(task("old-task", "writer")),
                listOf(Attention("old-task", "Done", "completed"))))
        ).single()
        assertFalse(onlyOldTask.unread)
    }

    @Test fun taskResultsNeverLightBuddyRowsOrThePartnerTab() {
        val local = buddy("writer", unread = BuddyUnread())
        val completed = task("task-done", "writer")
        val attention = Attention(completed.id, "Done", "completed")
        assertFalse(rows(
            cloud = listOf(CloudPartner(writer, unread = false)),
            local = mapOf(mac to listOf(local)),
            boards = listOf(board(mac, listOf(completed), listOf(attention)))
        ).single().unread)

        val unreadRun = task("task-run", "writer")
        assertFalse(rows(
            local = mapOf(mac to listOf(local)),
            boards = listOf(board(mac, listOf(unreadRun), runs = mapOf(unreadRun.id to UnreadRuns(listOf("run-1")))))
        ).single().unread)

        for (bad in listOf(
            board(mac, listOf(task("other", "other-tool")), listOf(Attention("other", "Done", "completed"))),
            board(mac, listOf(completed.copy(running = true)), listOf(attention)),
            board(mac, listOf(completed.copy(archived = true)), listOf(attention)),
            board(mac, listOf(completed.copy(needsInput = true)), listOf(attention)),
            board(mac, listOf(completed), listOf(Attention(completed.id, "Error", "error"))),
            board(mac, listOf(unreadRun), runs = mapOf(unreadRun.id to UnreadRuns(listOf("run-1"), hasFailure = true)))
        )) {
            assertFalse(rows(local = mapOf(mac to listOf(local)), boards = listOf(bad)).single().unread)
        }

        val cloudAcrossHosts = rows(
            cloud = listOf(CloudPartner(writer, unread = false)),
            boards = listOf(board(other, listOf(completed), listOf(attention)))
        ).single()
        assertFalse(cloudAcrossHosts.unread)

        val localOnOtherHost = rows(
            cloud = listOf(CloudPartner(writer, unread = false)),
            local = mapOf(mac to listOf(local), other to listOf(buddy("writer"))),
            boards = listOf(board(other, listOf(completed), listOf(attention)))
        )
        assertFalse(localOnOtherHost.single { it.computer == mac }.unread)
        assertFalse(localOnOtherHost.single { it.computer == other }.unread)
    }

    @Test fun confirmedMainReadClearsOnlyOlderMainRepliesAndPreservesTopicsAndNewerReplies() {
        val mainAndTopic = BuddyUnread(lastReplyAt = 300, lastReadAt = 100, unreadCount = 2, topicUnreadCount = 1)
        val topicKept = rows(
            cloud = listOf(CloudPartner(writer, unread = false, confirmedMainReadAt = 300)),
            local = mapOf(mac to listOf(buddy("writer", unread = mainAndTopic)))
        ).single()
        assertTrue(topicKept.unread)

        val mainOnly = rows(
            cloud = listOf(CloudPartner(writer, unread = false, confirmedMainReadAt = 300)),
            local = mapOf(mac to listOf(buddy("writer", unread = mainAndTopic.copy(topicUnreadCount = 0))))
        ).single()
        assertFalse(mainOnly.unread)

        val newerReply = rows(
            cloud = listOf(CloudPartner(writer, unread = false, confirmedMainReadAt = 300)),
            local = mapOf(mac to listOf(buddy("writer", unread = BuddyUnread(400, 100, 1))))
        ).single()
        assertTrue(newerReply.unread)

        val taskKept = rows(
            cloud = listOf(CloudPartner(writer, unread = false, confirmedMainReadAt = 300)),
            local = mapOf(mac to listOf(buddy("writer", unread = mainAndTopic.copy(topicUnreadCount = 0)))),
            boards = listOf(board(mac, listOf(task()), listOf(Attention("task", "Done", "completed"))))
        ).single()
        assertFalse(taskKept.unread)

        val beforeReadWithTask = rows(
            cloud = listOf(CloudPartner(writer, unread = false)),
            local = mapOf(mac to listOf(buddy("writer", unread = BuddyUnread(300, 100, 1)))),
            boards = listOf(board(mac, listOf(task()), listOf(Attention("task", "Done", "completed"))))
        ).single()
        assertTrue(beforeReadWithTask.unread)
        val afterReadWithTask = rows(
            cloud = listOf(CloudPartner(writer, unread = false, confirmedMainReadAt = 300)),
            local = mapOf(mac to listOf(buddy("writer", unread = BuddyUnread(300, 100, 1)))),
            boards = listOf(board(mac, listOf(task()), listOf(Attention("task", "Done", "completed"))))
        ).single()
        assertFalse(afterReadWithTask.unread)
    }

    @Test fun delayedConfirmationAndStaleReceiptsDoNotHideNewerUnreadWork() {
        val local = buddy("writer", unread = BuddyUnread(lastReplyAt = 400, lastReadAt = 100, unreadCount = 1))
        val before = rows(
            cloud = listOf(CloudPartner(writer, unread = true)),
            local = mapOf(mac to listOf(local))
        ).single()
        assertTrue(before.unread)

        val finished = rows(
            cloud = listOf(CloudPartner(writer, unread = false, confirmedMainReadAt = 400)),
            local = mapOf(mac to listOf(local))
        ).single()
        assertFalse(finished.unread)

        val stale = rows(
            cloud = listOf(CloudPartner(writer, unread = false, confirmedMainReadAt = 300)),
            local = mapOf(mac to listOf(local))
        ).single()
        assertTrue(stale.unread)

        val olderClosed = rows(
            cloud = listOf(CloudPartner(writer, unread = false, confirmedMainReadAt = 300)),
            local = mapOf(mac to listOf(buddy("writer", unread = BuddyUnread(200, 100, 1))))
        ).single()
        assertFalse(olderClosed.unread)
    }

    @Test fun optimisticDisplayedReadClearsOldLocalCursorButPreservesNewRepliesAndTopics() {
        val oldMain = BuddyUnread(lastReplyAt = 300, lastReadAt = 100, unreadCount = 1)
        val cleared = rows(
            cloud = listOf(CloudPartner(writer, unread = false, optimisticMainReadAt = 300)),
            local = mapOf(mac to listOf(buddy("writer", unread = oldMain)))
        ).single()
        assertFalse(cleared.unread)

        val newer = rows(
            cloud = listOf(CloudPartner(writer, unread = false, optimisticMainReadAt = 300)),
            local = mapOf(mac to listOf(buddy("writer", unread = BuddyUnread(400, 100, 1))))
        ).single()
        assertTrue(newer.unread)

        val topic = rows(
            cloud = listOf(CloudPartner(writer, unread = false, optimisticMainReadAt = 300)),
            local = mapOf(mac to listOf(buddy("writer", unread = BuddyUnread(300, 100, 0, 1))))
        ).single()
        assertTrue(topic.unread)

        val wrongAccount = rows(
            cloud = listOf(CloudPartner(writer, unread = false, optimisticMainReadAt = 300)),
            local = mapOf(mac to listOf(buddy("writer", unread = oldMain))),
            account = "one",
            cloudAccount = "two"
        ).single()
        assertNull(wrongAccount.actor)
        assertTrue(wrongAccount.unread)
    }

    @Test fun quietOrIdlePartnersWithoutRealUnreadNeverGetADot() {
        val idle = rows(
            cloud = listOf(CloudPartner(CompanionActor("cloud-2", "idle", "安静", "mac"),
                unread = false, preview = "你好")),
            local = mapOf(mac to listOf(buddy("idle", unread = BuddyUnread(100, 100, 0)))),
            boards = listOf(board(mac, listOf(task("running", "idle", Task("x", "", null, "", "", 0, true, "")))))
        ).single()
        assertFalse(idle.unread)
        assertFalse(rows(local = mapOf(mac to listOf(buddy("other")))).single().unread)
    }

    @Test fun primaryConversationTasksAreNotCountedAgainAndIdsMustBePresent() {
        val local = buddy("writer", unread = BuddyUnread(), session = "room-writer")
        val rows = rows(
            local = mapOf(mac to listOf(local)),
            boards = listOf(board(mac, listOf(task("room-writer")), listOf(Attention("room-writer", "Done", "completed"))))
        ).single()
        assertFalse(rows.unread)
        assertNull(rosterPartnerKey("", "writer"))
        assertNull(rosterPartnerKey("mac", " "))
        assertEquals(RosterPartnerKey("mac", "writer"), rosterPartnerKey("mac", "writer"))
    }
}
