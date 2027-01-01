package dev.armyja.cindylite.net

import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response

/** Register cancellation before starting I/O so a saturated pool cannot delay Call.cancel(). */
internal suspend fun <T> withCancellableCall(
    client: OkHttpClient, request: Request, block: suspend (Response) -> T
): T = coroutineScope {
    val call = client.newCall(request)
    val guard = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
        try {
            awaitCancellation()
        } finally {
            call.cancel()
        }
    }
    try {
        withContext(Dispatchers.IO) {
            val response = call.execute()
            try {
                block(response)
            } finally {
                response.close()
            }
        }
    } finally {
        guard.cancel()
        call.cancel()
    }
}
