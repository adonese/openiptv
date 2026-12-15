package dev.mohamed.openiptv.data

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

internal enum class RepositoryInvalidation {
    PROVIDERS,
    CATALOG,
    PERSONALIZATION,
    RECORDINGS,
}

/** Keeps unrelated database writes from presenting as a full catalog mutation to the UI. */
internal class RepositoryInvalidationTracker {
    private val counter = AtomicLong(0L)
    private val _aggregate = MutableStateFlow(0L)
    private val _providers = MutableStateFlow(0L)
    private val _catalog = MutableStateFlow(0L)
    private val _personalization = MutableStateFlow(0L)
    private val _recordings = MutableStateFlow(0L)

    val aggregate: StateFlow<Long> = _aggregate
    val providers: StateFlow<Long> = _providers
    val catalog: StateFlow<Long> = _catalog
    val personalization: StateFlow<Long> = _personalization
    val recordings: StateFlow<Long> = _recordings

    @Synchronized
    fun mark(vararg invalidations: RepositoryInvalidation) {
        require(invalidations.isNotEmpty())
        val revision = counter.incrementAndGet()
        invalidations.toSet().forEach { invalidation ->
            when (invalidation) {
                RepositoryInvalidation.PROVIDERS -> _providers.value = revision
                RepositoryInvalidation.CATALOG -> _catalog.value = revision
                RepositoryInvalidation.PERSONALIZATION -> _personalization.value = revision
                RepositoryInvalidation.RECORDINGS -> _recordings.value = revision
            }
        }
        _aggregate.value = revision
    }
}
