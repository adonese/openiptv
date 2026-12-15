package dev.mohamed.openiptv.network

import dev.mohamed.openiptv.data.withRemoteProgramPermit
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Request
import okhttp3.Response
import okio.Timeout
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAwaitTest {
    @Test
    fun timeoutCancelsUnderlyingCallAndReleasesGuidePermit() = runBlocking {
        val call = HangingCall()
        val semaphore = Semaphore(1)

        val result = withTimeoutOrNull(50L) {
            withRemoteProgramPermit(semaphore) {
                call.awaitCancellableResponseBody { Unit }
            }
        }

        assertNull(result)
        assertTrue("Coroutine cancellation must cancel OkHttp", call.isCanceled())
        withTimeout(1_000L) {
            withRemoteProgramPermit(semaphore) { Unit }
        }
        assertTrue("The Guide permit must be returned", semaphore.availablePermits == 1)
    }
}

private class HangingCall : Call {
    private val executed = AtomicBoolean(false)
    private val cancelled = AtomicBoolean(false)
    private val request = Request.Builder().url("https://example.invalid/guide").build()
    @Volatile private var callback: Callback? = null

    override fun request(): Request = request

    override fun execute(): Response = throw IOException("This fake call only supports enqueue")

    override fun enqueue(responseCallback: Callback) {
        check(executed.compareAndSet(false, true)) { "Already executed" }
        callback = responseCallback
    }

    override fun cancel() {
        cancelled.set(true)
        callback?.onFailure(this, IOException("cancelled"))
    }

    override fun isExecuted(): Boolean = executed.get()

    override fun isCanceled(): Boolean = cancelled.get()

    override fun timeout(): Timeout = Timeout.NONE

    override fun clone(): Call = HangingCall()
}
