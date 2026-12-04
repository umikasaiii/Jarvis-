package com.simone.jarvismobile.core.document

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

class DocumentCommitTest {
    @Test fun rejectedReadyWriteCannotCreateAnInMemoryDocumentThatDisappearsOnReload() = runTest {
        val storage = mutableMapOf<String, DocumentStatus>()
        val visible = mutableMapOf<String, DocumentStatus>()
        val rejected = IllegalStateException("synthetic write failure")
        var reported: Exception? = null

        val saved = commitDocument(DocumentStatus.READY, { throw rejected },
            { visible["synthetic"] = it }, { reported = it })

        assertFalse(saved)
        assertSame(rejected, reported)
        assertEquals(storage, visible)
    }

    @Test fun successfulWritePublishesOnlyAfterTheRecordExistsInStorage() = runTest {
        var stored = DocumentStatus.INDEXING
        val saved = commitDocument(DocumentStatus.READY, { stored = it },
            { assertEquals(it, stored) }, { throw AssertionError(it) })
        assertTrue(saved)
        assertEquals(DocumentStatus.READY, stored)
    }

    @Test fun cancellationIsNotAWriteFailureAndNeverPublishesReady() = runTest {
        val cancelled = CancellationException("synthetic cancellation")
        assertSame(cancelled, assertFailsWith<CancellationException> {
            commitDocument(DocumentStatus.READY, { throw cancelled },
                { error("Must not publish a cancelled write") }, { error("Must not swallow cancellation") })
        })
    }
}
