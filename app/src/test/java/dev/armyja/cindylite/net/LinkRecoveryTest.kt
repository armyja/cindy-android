package dev.armyja.cindylite.net

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException

class LinkRecoveryTest {
    @Test fun onlyTransientTransportFailuresAreRetryable() {
        for (error in listOf(
            LinkError("NOT_CONNECTED"), LinkError("LINK_NOT_OPEN"), LinkError("TIMEOUT"),
            LinkError("RELAY_UNAVAILABLE"), SocketTimeoutException(), IOException("reset")
        )) {
            assertTrue(error.toString(), LinkRecovery.retryable(error))
        }
        for (error in listOf(
            LoginRequired(), LinkError("ACCESS_REVOKED"), LinkError("DEVICE_REVOKED"),
            LinkError("REMOTE_DISABLED"), LinkError("DEVICE_OFFLINE"), LinkError("RATE_LIMITED"),
            LinkError("VERSION_MISMATCH"), LinkError("CHANNEL_NOT_ALLOWED"),
            LinkError("UNSUPPORTED_CAPABILITY"), LinkError("BACKPRESSURE"), IllegalArgumentException()
        )) {
            assertFalse(error.toString(), LinkRecovery.retryable(error))
        }
    }

    @Test fun linkRecoveryIsBoundedAndFinalFailureIsVisible() {
        val transient = LinkError("NOT_CONNECTED")
        assertTrue(LinkRecovery.shouldSilenceLinkFailure(transient, 0))
        assertTrue(LinkRecovery.shouldSilenceLinkFailure(transient, 1))
        assertFalse(LinkRecovery.shouldSilenceLinkFailure(transient, 2))
        assertFalse(LinkRecovery.shouldSilenceLinkFailure(LinkError("DEVICE_OFFLINE"), 0))
        assertFalse(LinkRecovery.shouldSilenceLinkFailure(LinkError("RATE_LIMITED"), 0))
        assertFalse(LinkRecovery.shouldSilenceLinkFailure(LinkError("VERSION_MISMATCH"), 0))
        assertFalse(LinkRecovery.shouldSilenceLinkFailure(LoginRequired(), 0))
    }

    @Test fun readOnlyHistoryRecoveryStopsAfterBoundAndUsesSmallDelays() {
        val transient = LinkError("TIMEOUT")
        assertTrue(LinkRecovery.canRetryHistory(transient, 0))
        assertTrue(LinkRecovery.canRetryHistory(transient, 1))
        assertFalse(LinkRecovery.canRetryHistory(transient, 2))
        assertFalse(LinkRecovery.canRetryHistory(LinkError("ACCESS_REVOKED"), 0))
        assertFalse(LinkRecovery.canRetryHistory(LinkError("DEVICE_OFFLINE"), 0))
        assertEquals(300L, LinkRecovery.historyDelayMs(0))
        assertEquals(800L, LinkRecovery.historyDelayMs(1))
    }
}
