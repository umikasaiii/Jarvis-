package com.simone.jarvismobile.core.document

import kotlinx.coroutines.CancellationException

/** The archive can expose a record only after its storage write has succeeded. */
suspend fun <T> commitDocument(
    record: T,
    write: suspend (T) -> Unit,
    publish: (T) -> Unit,
    onWriteFailure: (Exception) -> Unit,
): Boolean {
    try {
        write(record)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        onWriteFailure(failure)
        return false
    }
    publish(record)
    return true
}
