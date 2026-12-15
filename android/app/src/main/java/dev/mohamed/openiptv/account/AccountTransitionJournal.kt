package dev.mohamed.openiptv.account

import org.json.JSONArray

/**
 * Durable cleanup journal for the account identity that owned the provider registry before a new
 * token is accepted. The journal is committed before the old account summary is removed, so a
 * process death can never leave a new token paired with the previous subject on restart.
 */
internal fun stageAccountTokenTransition(
    store: AccountStateStore,
    activeSubject: String?,
    durableSubject: String?,
    interruptedSubject: String?,
) {
    val subjects = readPendingAccountCleanupSubjects(store).toMutableSet()
    listOf(activeSubject, durableSubject, interruptedSubject)
        .filterNotNull()
        .forEach { subject -> subjects += requireCleanupSubject(subject) }
    writePendingAccountCleanupSubjects(store, subjects)
    store.remove(ACCOUNT_SUMMARY_RECORD)
}

internal fun appendPendingAccountCleanupSubjects(
    store: AccountStateStore,
    subjects: Collection<String>,
) {
    if (subjects.isEmpty()) return
    val merged = readPendingAccountCleanupSubjects(store).toMutableSet()
    subjects.forEach { subject -> merged += requireCleanupSubject(subject) }
    writePendingAccountCleanupSubjects(store, merged)
}

internal fun removePendingAccountCleanupSubjects(
    store: AccountStateStore,
    subjects: Collection<String>,
) {
    if (subjects.isEmpty()) return
    val remaining = readPendingAccountCleanupSubjects(store).toMutableSet().apply {
        removeAll(subjects.toSet())
    }
    writePendingAccountCleanupSubjects(store, remaining)
}

internal fun readPendingAccountCleanupSubjects(store: AccountStateStore): Set<String> {
    val raw = store.get(PENDING_ACCOUNT_CLEANUP_RECORD) ?: return emptySet()
    val array = runCatching { JSONArray(raw) }.getOrElse {
        throw AccountStorageException("Secure account state is unreadable")
    }
    if (array.length() > MAX_PENDING_ACCOUNT_CLEANUP_SUBJECTS) {
        throw AccountStorageException("Secure account state is unreadable")
    }
    return linkedSetOf<String>().apply {
        repeat(array.length()) { index ->
            val subject = runCatching { array.getString(index) }.getOrElse {
                throw AccountStorageException("Secure account state is unreadable")
            }
            add(requireCleanupSubject(subject))
        }
    }
}

private fun writePendingAccountCleanupSubjects(
    store: AccountStateStore,
    subjects: Collection<String>,
) {
    if (subjects.size > MAX_PENDING_ACCOUNT_CLEANUP_SUBJECTS) {
        throw AccountStorageException("Too many pending account cleanup records")
    }
    if (subjects.isEmpty()) {
        store.remove(PENDING_ACCOUNT_CLEANUP_RECORD)
        return
    }
    val payload = JSONArray()
    subjects.map(::requireCleanupSubject).sorted().forEach(payload::put)
    store.put(PENDING_ACCOUNT_CLEANUP_RECORD, payload.toString())
}

private fun requireCleanupSubject(subject: String): String = subject.also {
    if (it.isBlank() || it.length > MAX_CLEANUP_SUBJECT_CHARS || '\u0000' in it) {
        throw AccountStorageException("Secure account state is unreadable")
    }
}

internal const val ACCOUNT_SUMMARY_RECORD = "account"
internal const val PENDING_ACCOUNT_CLEANUP_RECORD = "pending_cleanup_subjects"
private const val MAX_PENDING_ACCOUNT_CLEANUP_SUBJECTS = 512
private const val MAX_CLEANUP_SUBJECT_CHARS = 1024
