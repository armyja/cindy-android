package dev.armyja.cindylite.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PeerLinksTest {
    private class Link : AutoCloseable {
        var closed = 0
        var usable = true
        override fun close() { closed++ }
    }
    private val key = PeerLinks.Key("account", "phone", "desktop", true)
    private val pool = PeerLinks<Link> { it.usable && it.closed == 0 }

    @Test fun overlappingReadsShareAnOpeningAndCloseAfterTheLastReader() = runTest {
        val opened = CompletableDeferred<Unit>()
        val active = CompletableDeferred<Unit>()
        val leave = CompletableDeferred<Unit>()
        val link = Link()
        val owner = async { pool.use(key, { opened.await(); link }) { active.await() } }
        val second = async { pool.use(key, { error("duplicate") }) {
            assertSame(link, it)
            active.complete(Unit)
            leave.await()
        } }
        opened.complete(Unit)
        owner.await()
        assertEquals(0, link.closed)
        second.cancelAndJoin()
        assertEquals(1, link.closed)
    }

    @Test fun differentPeerPhoneAccountOrProtocolNeverSharesALink() = runTest {
        val primary = Link()
        pool.use(key, { primary }) {
            for (other in listOf(key.copy(phone = "another"), key.copy(owner = "other"),
                key.copy(peer = "laptop"), key.copy(encrypted = false))) {
                val separate = pool.use(other, { Link() }) { it }
                assertNotSame(primary, separate)
                assertEquals(1, separate.closed)
                assertEquals(0, primary.closed)
            }
        }
        assertEquals(1, primary.closed)
    }

    @Test fun failedCommandIsNotReplayedAndNewUsersCanReplaceADeadTransport() = runTest {
        var attempts = 0
        val stale = Link()
        pool.use(key, { stale }) { first ->
            first.usable = false
            val fresh = Link()
            try {
                pool.use(key, { fresh }) {
                    assertSame(fresh, it)
                    attempts++
                    throw IOException()
                }
            } catch (_: IOException) {}
            assertEquals(1, attempts)
            assertEquals(1, stale.closed)
            assertEquals(0, fresh.closed)
        }
        assertEquals(1, stale.closed)
    }

    @Test fun aCancelledHandshakeNeverStrandsAnotherWaiter() = runTest {
        val started = CompletableDeferred<Unit>()
        val first = async { pool.use(key, { started.complete(Unit); CompletableDeferred<Link>().await() }) {} }
        started.await()
        val next = async { pool.use(key, { Link() }) { it } }
        first.cancelAndJoin()
        assertEquals(1, next.await().closed)
    }
}
