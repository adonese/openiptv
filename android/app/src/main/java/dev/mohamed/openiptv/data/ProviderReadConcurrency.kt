package dev.mohamed.openiptv.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

internal data class ProviderReadBatch<T>(
    val items: List<T>,
    val failureTypes: List<String>,
)

internal class ProviderReadTimeoutException :
    IllegalStateException("Provider did not respond in time")

/** A UI deadline is a retryable read failure; navigation cancellation must still propagate. */
internal suspend fun <T : Any> withProviderReadTimeout(timeoutMs: Long, read: suspend () -> T): T {
    require(timeoutMs > 0L) { "Provider read timeout must be positive" }
    return withTimeoutOrNull(timeoutMs) { read() } ?: throw ProviderReadTimeoutException()
}

internal class ProviderReadConcurrencyBudget(maxConcurrentReads: Int) {
    init {
        require(maxConcurrentReads > 0) { "Provider read concurrency must be positive" }
    }

    internal val windowSize: Int = maxConcurrentReads
    private val semaphore = Semaphore(maxConcurrentReads)

    internal suspend fun <T> withPermit(read: suspend () -> T): T = semaphore.withPermit { read() }
}

private sealed interface ProviderReadAttempt<out T> {
    data class Available<T>(val items: List<T>) : ProviderReadAttempt<T>
    data class Failed(val failureType: String) : ProviderReadAttempt<Nothing>
}

/**
 * Reads providers through a shared concurrency budget and combines successful values in
 * configured-provider order. Provider-sized windows also bound completed values waiting to be
 * reduced; callers that need only a bounded result can use [reduceItems] to avoid retaining every
 * provider's full response. An individual timeout is an ordinary provider failure; cancellation of
 * the aggregate is never converted into a partial result.
 */
internal suspend fun <P, T> aggregateProviderReadsConcurrently(
    providers: List<P>,
    timeoutMs: Long,
    budget: ProviderReadConcurrencyBudget,
    reduceItems: (retained: List<T>, incoming: List<T>) -> List<T> = { retained, incoming ->
        retained + incoming
    },
    read: suspend (P) -> List<T>,
): ProviderReadBatch<T> = coroutineScope {
    require(timeoutMs > 0L) { "Provider read timeout must be positive" }

    var retainedItems = emptyList<T>()
    val failureTypes = mutableListOf<String>()
    providers.chunked(budget.windowSize).forEach { providerWindow ->
        val attempts = providerWindow.map { provider ->
            async {
                try {
                    withTimeoutOrNull(timeoutMs) {
                        budget.withPermit {
                            ProviderReadAttempt.Available(read(provider))
                        }
                    } ?: ProviderReadAttempt.Failed("Timeout")
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    ProviderReadAttempt.Failed(error.failureType())
                }
            }
        }.awaitAll()

        attempts.forEach { attempt ->
            when (attempt) {
                is ProviderReadAttempt.Available -> {
                    retainedItems = reduceItems(retainedItems, attempt.items)
                }
                is ProviderReadAttempt.Failed -> failureTypes += attempt.failureType
            }
        }
    }

    ProviderReadBatch(
        items = retainedItems,
        failureTypes = failureTypes,
    )
}

internal suspend fun <T> withRemoteProgramPermit(
    semaphore: Semaphore,
    read: suspend () -> T,
): T = semaphore.withPermit { read() }

private fun Throwable.failureType(): String =
    javaClass.simpleName.takeIf(String::isNotBlank) ?: "ProviderReadError"
