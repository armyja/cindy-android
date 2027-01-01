package dev.armyja.cindylite.net

import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

/** Small, bounded policy for the first visible connection and first read-only history load. */
internal object LinkRecovery {
    const val MAX_SILENT_LINK_FAILURES = 2
    const val MAX_HISTORY_RETRIES = 2
    private val transientCodes = setOf("NOT_CONNECTED", "LINK_NOT_OPEN", "TIMEOUT", "RELAY_UNAVAILABLE")

    fun retryable(error: Throwable): Boolean = when (error) {
        is LoginRequired -> false
        is LinkError -> error.code in transientCodes
        is SocketTimeoutException, is ConnectException, is UnknownHostException, is SocketException -> true
        is IOException -> true
        else -> false
    }

    /** Hide the first transient failures of one visible link session; show the final error. */
    fun shouldSilenceLinkFailure(error: Throwable, failures: Int): Boolean =
        failures >= 0 && failures < MAX_SILENT_LINK_FAILURES && retryable(error)

    /** Only the first read-only history load gets this bounded in-place recovery. */
    fun canRetryHistory(error: Throwable, retries: Int): Boolean =
        retries >= 0 && retries < MAX_HISTORY_RETRIES && retryable(error)

    fun historyDelayMs(retryIndex: Int): Long = if (retryIndex <= 0) 300L else 800L
}
