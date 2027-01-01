package dev.armyja.cindylite.tasks

import dev.armyja.cindylite.auth.SessionVault
import dev.armyja.cindylite.im.CompanionActor
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class BuddyReadCacheTest {
    private class Vault : SessionVault {
        override val deviceId = "fixture-phone"
        var data: String? = null
        var writes = 0
        override fun read() = data
        override fun write(refreshToken: String?) { data = refreshToken; writes++ }
    }

    @Test fun localReadAfterRestartIsBoundToTheOriginalBuddySessionAndTimestamp() = runTest {
        val vault = Vault()
        val io = StandardTestDispatcher(testScheduler)
        val writer = BuddyReadCache(this, vault, io)
        val buddy = Buddy("local-bot", "Fixture Person", "", "local-session", preview = "Fixture private text",
            unread = BuddyUnread(200, 100, 1))
        writer.saveLocal("account-A", "workstation", buddy, 195)
        writer.saveLocal("account-A", "workstation", buddy, 195)
        testScheduler.runCurrent()
        assertEquals(1, vault.writes)
        val raw = requireNotNull(vault.data)
        for (field in listOf("account-A", "workstation", buddy.id, buddy.name, buddy.sessionId!!, buddy.preview)) {
            assertFalse(raw.contains(field))
        }
        val reader = BuddyReadCache(this, vault, io)
        reader.restore()
        fun status(row: Buddy = buddy, account: String = "account-A", pc: String = "workstation") =
            reader.local(account, pc, listOf(row)).single().unread
        assertEquals(0, status().count)
        assertEquals(100L, status().lastReadAt)
        assertEquals(200L, status().localReadAt)
        assertEquals(1, status(account = "account-B").count)
        assertEquals(1, status(pc = "another").count)
        assertEquals(1, status(buddy.copy(sessionId = "new-session")).count)
        assertEquals(1, status(buddy.copy(id = "another-bot")).count)
        assertEquals(1, status(buddy.copy(unread = buddy.unread.copy(lastReplyAt = 201))).count)
        assertEquals(1, status(buddy.copy(unread = buddy.unread.copy(topicUnreadCount = 1))).count)
        reader.clear()
        testScheduler.runCurrent()
        assertNull(vault.data)
        assertEquals(1, status().count)
    }

    @Test fun restartDuringNetworkWaitRecoversOnlyDisplayedPositionAndExplicitFailureRollsBack() = runTest {
        val vault = Vault()
        val io = StandardTestDispatcher(testScheduler)
        val actor = CompanionActor("actor", "buddy", "name", "host")
        val active = BuddyReadCache(this, vault, io)
        val before = 1.toBigInteger()
        val next = 2.toBigInteger()
        active.saveDirect("owner", actor, "chat", 0, before, 100)
        val finish = requireNotNull(active.beginDisplay("owner", actor, "chat", 0, next, 200))
        testScheduler.runCurrent()
        suspend fun restart(): BuddyPosition? {
            val fresh = BuddyReadCache(this, vault, io)
            fresh.restore()
            return fresh.direct("owner", actor, "chat", 0)
        }
        assertEquals(BuddyPosition(next, 200), restart())
        finish()
        testScheduler.runCurrent()
        assertEquals(BuddyPosition(before, 100), restart())
        val success = requireNotNull(active.beginDisplay("owner", actor, "chat", 0, next, 200))
        testScheduler.runCurrent()
        val writes = vault.writes
        active.saveDirect("owner", actor, "chat", 0, next, 200)
        success()
        testScheduler.runCurrent()
        assertEquals(writes, vault.writes)
        assertEquals(BuddyPosition(next, 200), restart())
    }

    @Test fun directReadDoesNotCrossAccountsRoomsMigrationsOrHistoryClears() = runTest {
        val vault = Vault()
        val io = StandardTestDispatcher(testScheduler)
        val actor = CompanionActor("actor", "buddy", "name", "host")
        val large = "123456789012345678901234567890".toBigInteger()
        val writer = BuddyReadCache(this, vault, io)
        writer.saveDirect("owner", actor, "chat", 0, large, 200)
        writer.saveDirect("owner", actor, "chat", 0, 1.toBigInteger(), 500)
        testScheduler.runCurrent()
        assertEquals(1, vault.writes)
        val reader = BuddyReadCache(this, vault, io)
        reader.restore()
        fun saved(peer: CompanionActor = actor, owner: String = "owner", room: String = "chat", boundary: Long = 0) =
            reader.direct(owner, peer, room, boundary)
        assertEquals(BuddyPosition(large, 200), saved())
        assertNull(saved(actor.copy(homeDeviceId = "other")))
        assertNull(saved(actor.copy(externalId = "other")))
        assertNull(saved(actor.copy(id = "other")))
        assertNull(saved(owner = "foreign"))
        assertNull(saved(room = "new-chat"))
        assertNull(saved(boundary = 300))
        vault.data = "bad record"
        val broken = BuddyReadCache(this, vault, io)
        broken.restore()
        assertNull(broken.direct("owner", actor, "chat", 0))
    }
}
