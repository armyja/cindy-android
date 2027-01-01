package dev.armyja.cindylite.net

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PeerLinksTest {
    private class Link : AutoCloseable {
        var closed = 0
        var usable = true
        var parked = false
        var subscribed = false
        var relay = "one"
        override fun close() { closed++ }
    }
    private val key = PeerLinks.Key("account", "phone", "desktop", true)
    private val pool = PeerLinks<Link> { it.usable && it.closed == 0 }

    private fun shared(retire: suspend (Link) -> Unit = { it.close() }) = PeerLinks<Link>(
        uplink = { it.relay },
        park = { link -> (!link.subscribed).also { link.parked = it } },
        resume = { it.parked = false },
        retire = retire,
        usable = { it.usable && it.closed == 0 }
    )

    @Test fun shortReadStaysReachableOnlyWhileSameUplinkHasAnotherBorrower() = runTest {
        val links = shared()
        val mac = Link().apply { subscribed = true }
        val win = Link()
        val other = key.copy(peer = "other")
        links.use(key, { mac }) {
            links.use(other, { win }) { assertFalse(it.parked) }
            delay(125_000)
            assertTrue(win.parked)
            assertEquals(0, win.closed)
            links.use(other, { error("duplicate dial") }) { assertSame(win, it); assertFalse(it.parked) }
            assertTrue(win.parked)
        }
        assertEquals(1, mac.closed)
        assertEquals(1, win.closed)
        links.use(other, { Link() }) { assertNotSame(win, it) }
    }

    @Test fun neverParkSubscribersBrokenTransportsOrAnotherIdentity() = runTest {
        val links = shared()
        val other = key.copy(peer = "other")
        links.use(key, { Link() }) {
            for (k in listOf(other.copy(phone = "second"), other.copy(owner = "another"), other.copy(encrypted = false))) {
                val value = links.use(k, { Link() }) { it }
                assertEquals(1, value.closed)
            }
            for (value in listOf(Link().apply { relay = "new-generation" }, Link().apply { subscribed = true }, Link())) {
                links.use(other, { value }) { if (!it.subscribed && it.relay == "one") it.usable = false }
                assertEquals(1, value.closed)
            }
        }
        links.use(key.copy(encrypted = false), { Link() }) {
            val legacy = links.use(other.copy(encrypted = false), { Link() }) { it }
            assertEquals(1, legacy.closed)
        }
    }

    @Test fun aParkedFailureIsDiscardedAndTheReplacementHasANewLifetime() = runTest {
        val links = shared()
        val other = key.copy(peer = "other")
        val stale = Link()
        val fresh = Link()
        links.use(key, { Link() }) {
            links.use(other, { stale }) {}
            stale.usable = false
            links.use(other, { fresh }) {
                assertSame(fresh, it)
                assertEquals(1, stale.closed)
            }
        }
        assertEquals(1, stale.closed)
        assertEquals(1, fresh.closed)
    }

    @Test fun cancellationDrainsAllPortsAndABorrowerWaitsOnlyForItsOwnDetach() = runTest {
        val entered = CompletableDeferred<Unit>()
        val closing = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val previous = Link()
        val parked = Link()
        val links = shared { old ->
            if (old === previous) { closing.complete(Unit); release.await() }
            old.close()
        }
        val borrower = launch {
            links.use(key, { previous }) {
                links.use(key.copy(peer = "short"), { parked }) {}
                entered.complete(Unit)
                CompletableDeferred<Unit>().await()
            }
        }
        entered.await()
        borrower.cancel()
        closing.await()
        val next = async { links.use(key, { assertEquals(1, previous.closed); Link() }) { it } }
        links.use(key.copy(peer = "independent"), { Link() }) {}
        assertFalse(next.isCompleted)
        release.complete(Unit)
        borrower.join()
        assertEquals(1, next.await().closed)
        assertEquals(1, previous.closed)
        assertEquals(1, parked.closed)
    }

    @Test fun repeatedVisitsKeepOnlyABoundedNumberOfShortReadPorts() = runTest {
        val links = shared()
        val values = List(12) { Link() }
        links.use(key, { Link() }) {
            values.forEachIndexed { i, link -> links.use(key.copy(peer = "peer-$i"), { link }) {} }
            assertEquals(4, values.count { it.closed == 0 })
        }
        assertTrue(values.all { it.closed == 1 })
    }

    @Test fun failedOrCancelledReadsNeverLeaveAParkedLink() = runTest {
        val links = shared()
        val short = key.copy(peer = "short")
        links.use(key, { Link() }) {
            val failed = Link()
            val error = runCatching { links.use(short, { failed }) { throw IOException() } }.exceptionOrNull()
            assertTrue(error is IOException)
            assertEquals(1, failed.closed)
            val cancelled = Link()
            val started = CompletableDeferred<Unit>()
            val request = launch {
                links.use(short, { cancelled }) { started.complete(Unit); CompletableDeferred<Unit>().await() }
            }
            started.await()
            request.cancelAndJoin()
            assertEquals(1, cancelled.closed)
        }
    }

    @Test fun oneCloseFailureDoesNotStrandOtherSlots() = runTest {
        val broken = Link()
        val idle = Link()
        val links = shared { it.close(); if (it === broken) throw IOException() }
        val other = key.copy(peer = "idle")
        val error = runCatching {
            links.use(key, { broken }) { links.use(other, { idle }) {} }
        }.exceptionOrNull()
        assertTrue(error is IOException)
        assertEquals(1, idle.closed)
        links.use(other, { Link() }) { assertNotSame(idle, it) }
    }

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
