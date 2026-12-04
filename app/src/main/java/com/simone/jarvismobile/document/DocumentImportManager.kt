package com.simone.jarvismobile.document

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.simone.jarvismobile.core.document.Checksums
import com.simone.jarvismobile.core.document.BlockKind
import com.simone.jarvismobile.core.document.DocumentChunker
import com.simone.jarvismobile.core.document.DocumentFormatPolicy
import com.simone.jarvismobile.core.document.DocumentKind
import com.simone.jarvismobile.core.document.DocumentSampler
import com.simone.jarvismobile.core.document.EvidenceBlock
import com.simone.jarvismobile.core.document.ImportFailure
import com.simone.jarvismobile.core.document.commitDocument
import com.simone.jarvismobile.core.document.ImportRecovery
import com.simone.jarvismobile.core.document.PassageSanitizer
import com.simone.jarvismobile.core.document.DocumentRecord
import com.simone.jarvismobile.core.document.DocumentRetrieval
import com.simone.jarvismobile.core.document.DocumentSource
import com.simone.jarvismobile.core.document.DocumentStatus
import com.simone.jarvismobile.core.document.DocumentSection
import com.simone.jarvismobile.core.document.HybridDocumentRetriever
import com.simone.jarvismobile.core.document.ParsedDocument
import com.simone.jarvismobile.core.document.ParsedMetadata
import com.simone.jarvismobile.core.document.ParserRegistry
import com.simone.jarvismobile.core.document.SafeFileName
import com.simone.jarvismobile.data.SettingsRepository
import com.simone.jarvismobile.memory.VaultRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.coroutineContext

/**
 * Imports a document from a picked [Uri] into JARVIS: it copies the file to
 * app-private storage (and optionally into the Obsidian vault), hashes it for
 * duplicate detection, extracts and chunks its text, and indexes the chunks in
 * Room — all off the main thread, so the chat never blocks.
 *
 * This is the local-first, offline document pipeline. Nothing leaves the device.
 * Each import runs as its own cancellable [Job]; the chat keeps working while a
 * document indexes, and cancelling one import never disturbs another.
 *
 * It is also the document [com.simone.jarvismobile.core.document.Retriever]
 * source: [documentEvidence] runs BEFORE generation so the model answers from
 * cited passages, not from a half-remembered file.
 */
@Singleton
class DocumentImportManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: DocumentDao,
    private val vault: VaultRepository,
    private val settings: SettingsRepository,
    private val categoryClassifier: com.simone.jarvismobile.memory.MemoryCategoryClassifier,
) {
    /** A duplicate the user must resolve before it is (re-)imported. */
    data class DuplicatePrompt(
        val existing: DocumentRecord,
        val uri: String,
        val saveToVault: Boolean,
        val displayName: String,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val jobs = ConcurrentHashMap<String, Job>()

    private val _documents = MutableStateFlow<List<DocumentRecord>>(emptyList())
    /** Every known document, newest first, for the chat cards and the archive UI. */
    val documents: StateFlow<List<DocumentRecord>> = _documents.asStateFlow()

    private val _duplicate = MutableStateFlow<DuplicatePrompt?>(null)
    val duplicate: StateFlow<DuplicatePrompt?> = _duplicate.asStateFlow()

    private val textRegistry = ParserRegistry.textOnly()

    // A warm retriever over every READY chunk, rebuilt when the corpus changes.
    @Volatile private var retriever: HybridDocumentRetriever? = null

    /** Loads the persisted documents into the UI state at startup. */
    suspend fun refresh() {
        val loaded = runCatching { dao.allDocuments().map { it.toRecord() } }.getOrDefault(emptyList())
        // An import killed half-way (process death, crash) must not stay "in progress" forever.
        val stuck = ImportRecovery.interrupted(loaded, jobs.keys.toSet())
        stuck.forEach { runCatching { dao.upsertDocument(it.toEntity()) } }
        val byId = stuck.associateBy { it.id }
        _documents.value = loaded.map { byId[it.id] ?: it }
    }

    fun dismissDuplicate() { _duplicate.value = null }

    /**
     * Starts importing [uri]. [saveToVault] copies the file into the vault and
     * marks it a permanent [DocumentSource.VAULT_IMPORT]; otherwise it is a
     * conversation-only attachment. [folder] files the document straight into
     * an Archivio folder from the very first (draft) record — set once, before
     * any suspending work, so there is no race against [moveToFolder] trying to
     * update a row the import job hasn't written yet. Returns the generated id
     * immediately — progress shows through [documents]. When [force] is false
     * and the same bytes are already indexed, it raises a [duplicate] prompt
     * instead of importing again.
     */
    fun import(uri: Uri, saveToVault: Boolean, force: Boolean = false, folder: String = ""): String {
        val id = UUID.randomUUID().toString()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            runImport(id, uri, saveToVault, force, folder)
        }
        jobs[id] = job
        job.invokeOnCompletion { jobs.remove(id, job) }
        job.start()
        return id
    }

    /** Uses the already-indexed copy instead of importing the duplicate again. */
    fun useExisting() { _duplicate.value = null }

    /** Cancels an in-flight import without turning a completed import into a delete. */
    fun cancel(id: String) {
        jobs[id]?.cancel()
    }

    /** Removes a document and its passages entirely (the original file is left). */
    fun remove(id: String) {
        jobs.remove(id)?.cancel()
        scope.launch {
            // Delete the app-private copy too (never the user's original), unless another record
            // still points at the very same file (a forced duplicate import shares it).
            runCatching {
                val rec = dao.findById(id)?.toRecord()
                if (rec != null && _documents.value.none { it.id != id && it.fileName == rec.fileName }) {
                    localFile(rec).delete()
                }
            }
            runCatching {
                dao.deleteChunks(id)
                dao.deleteDocument(id)
            }
            rebuildRetriever()
            refresh()
        }
    }

    /**
     * Renames [id]'s display label (§ richiesta esplicita dell'utente: "vorrei
     * poterlo rinominare... quello che si fa in un archivio classico"). The
     * file on disk and [DocumentRecord.fileName] are untouched — only the
     * name shown in Archivio changes, same as renaming a file's label rather
     * than moving it.
     */
    fun rename(id: String, displayName: String) {
        val name = displayName.trim()
        if (name.isBlank()) return
        scope.launch {
            val existing = dao.findById(id)?.toRecord() ?: return@launch
            persist(existing.copy(displayName = name, modifiedAt = System.currentTimeMillis()))
        }
    }

    /**
     * Files [id] under [folder] (or clears it back to the root with ""), the
     * same "folder creation/organization" ask as above. Stored as a tag, the
     * same pattern already used for the AI category ([DOCUMENT_CATEGORY_TAG])
     * — no schema change, and it round-trips through the existing tags column.
     */
    fun moveToFolder(id: String, folder: String) {
        scope.launch {
            val existing = dao.findById(id)?.toRecord() ?: return@launch
            val next = existing.tags.filterNot { it.startsWith(DOCUMENT_FOLDER_TAG) } +
                listOfNotNull(folder.trim().takeIf { it.isNotBlank() }?.let { "$DOCUMENT_FOLDER_TAG$it" })
            persist(existing.copy(tags = next, modifiedAt = System.currentTimeMillis()))
        }
    }

    /**
     * The app-private on-disk copy of [record] — where [copyToPrivate] wrote
     * it. Used by "Archivio locale" (§ richiesta esplicita dell'utente) to
     * open/share a file outside JARVIS via [androidx.core.content.FileProvider],
     * the only reader of this beyond the import pipeline itself.
     */
    fun localFile(record: DocumentRecord): java.io.File =
        java.io.File(java.io.File(context.filesDir, PRIVATE_DIR), record.fileName)

    private suspend fun runImport(id: String, uri: Uri, saveToVault: Boolean, force: Boolean, folder: String = "") {
        val meta = queryMeta(uri)
        val displayName = meta.first
        val declaredSize = meta.second
        val mime = context.contentResolver.getType(uri) ?: guessMime(displayName)

        // Draft record so the card appears immediately as SELECTED.
        var record = DocumentRecord(
            id = id,
            fileName = SafeFileName.of(displayName),
            displayName = displayName,
            originalUri = uri.toString(),
            vaultPath = null,
            mimeType = mime,
            fileSize = declaredSize,
            checksumSha256 = "",
            importedAt = System.currentTimeMillis(),
            modifiedAt = System.currentTimeMillis(),
            parserVersion = DocumentTextExtractors.PARSER_VERSION,
            indexVersion = INDEX_VERSION,
            status = DocumentStatus.SELECTED,
            tags = listOfNotNull(folder.trim().takeIf { it.isNotBlank() }?.let { "$DOCUMENT_FOLDER_TAG$it" }),
            source = if (saveToVault) DocumentSource.VAULT_IMPORT else DocumentSource.CHAT_ATTACHMENT,
        )
        var committedReady = false
        try {
            requirePersist(record)
            // Reject what can never work BEFORE reading a single byte: unsupported format, or a
            // declared size over the limit.
            val kind = DocumentFormatPolicy.kindOf(displayName, mime)
            DocumentFormatPolicy.checkMetadata(displayName, mime, declaredSize)?.let { fail(record, it); return }

            // COPYING: read the bytes once (bounded) and copy to app-private store.
            record = record.copy(status = DocumentStatus.COPYING); requirePersist(record)
            val bytes = readBytes(uri)
            if (bytes == null) { fail(record, ImportFailure.UNREADABLE); return }
            DocumentFormatPolicy.checkBytes(kind ?: DocumentKind.TEXT, bytes)?.let { fail(record, it); return }
            coroutineContext.ensureActive()
            val checksum = Checksums.sha256(bytes)

            // Duplicate detection before doing the expensive work (if enabled).
            if (!force && settings.docDedup.first()) {
                val existing = dao.findByChecksum(checksum)
                if (existing != null && existing.status == DocumentStatus.READY.name) {
                    dao.deleteDocument(id) // drop the draft
                    refresh()
                    _duplicate.value = DuplicatePrompt(
                        existing = existing.toRecord(),
                        uri = uri.toString(),
                        saveToVault = saveToVault,
                        displayName = displayName,
                    )
                    return
                }
            }

            val safeName = SafeFileName.uniqueOf(displayName, checksum)
            copyToPrivate(safeName, bytes)

            // Optional permanent copy into the vault (never modifies the original).
            var vaultPath: String? = null
            if (saveToVault) {
                vaultPath = vault.writeVaultDocument(VAULT_IMPORT_DIRS, safeName, bytes, mime)
                if (vaultPath == null) Log.w(TAG, "vault_copy_unavailable id=$id")
            }
            record = record.copy(
                fileName = safeName,
                checksumSha256 = checksum,
                fileSize = bytes.size.toLong(),
                vaultPath = vaultPath,
            )

            // Images: OCR only if the user has opted in; otherwise the picture is
            // kept as an attachment (no text) and marked ready directly.
            val ocrText = if (mime.startsWith("image/")) {
                if (settings.docOcrImages.first()) {
                    record = record.copy(status = DocumentStatus.PARSING); requirePersist(record)
                    withContext(Dispatchers.Default) { ImageOcr.recognize(bytes) }
                } else {
                    record = record.copy(status = DocumentStatus.READY, modifiedAt = System.currentTimeMillis())
                    requirePersist(record)
                    committedReady = true
                    return
                }
            } else {
                null
            }

            // PARSING — images that already produced OCR text skip the file parser.
            val parsed = if (ocrText != null) {
                if (ocrText.isBlank()) {
                    record = record.copy(status = DocumentStatus.READY, modifiedAt = System.currentTimeMillis())
                    requirePersist(record)
                    committedReady = true
                    return
                }
                ParsedDocument(
                    documentId = id,
                    text = ocrText,
                    sections = listOf(DocumentSection("", null, ocrText)),
                    metadata = ParsedMetadata(title = displayName.substringBeforeLast('.')),
                )
            } else {
                record = record.copy(status = DocumentStatus.PARSING); requirePersist(record)
                coroutineContext.ensureActive()
                withContext(Dispatchers.Default) {
                    when {
                        // PDF/DOCX need platform code (PDFBox / DOCX zip) — Android side.
                        DocumentTextExtractors.isBinary(mime, safeName) ->
                            DocumentTextExtractors.extract(context, id, safeName, mime, bytes)
                        // EPUB/XLSX are ZIP+XML: pure-Kotlin, handled in :core.
                        com.simone.jarvismobile.core.document.OfficeExtractors.isContainer(mime, safeName) ->
                            com.simone.jarvismobile.core.document.OfficeExtractors.extract(id, safeName, mime, bytes)
                        // Everything text-native (txt/md/html/json/csv) → the registry.
                        else -> {
                            val text = bytes.toString(Charsets.UTF_8)
                            val parser = textRegistry.parserFor(mime, displayName)
                                ?: textRegistry.parserFor("text/plain", "x.txt")!!
                            parser.parse(id, safeName, text)
                        }
                    }
                }
            }
            if (parsed.text.isBlank()) {
                // Say WHY: a scan needs OCR (not available for PDFs), a broken file is broken.
                val why = when (parsed.metadata.extra[DocumentTextExtractors.EXTRA_KEY]) {
                    DocumentTextExtractors.SCANNED_PDF -> ImportFailure.SCANNED_PDF
                    DocumentTextExtractors.CORRUPT -> ImportFailure.CORRUPT
                    else -> ImportFailure.NO_TEXT
                }
                fail(record.copy(pageCount = parsed.metadata.pageCount), why)
                return
            }
            record = record.copy(
                title = parsed.metadata.title,
                author = parsed.metadata.author,
                pageCount = parsed.metadata.pageCount,
                language = parsed.metadata.language,
            )

            // Auto-index unless the user turned it off: then it stays a ready
            // attachment (kept and citable by name, but not searched).
            if (!settings.docAutoIndex.first()) {
                record = record.copy(status = DocumentStatus.READY, modifiedAt = System.currentTimeMillis())
                requirePersist(record)
                committedReady = true
                classifyInBackground(id, parsed)
                return
            }

            // INDEXING
            record = record.copy(status = DocumentStatus.INDEXING); requirePersist(record)
            coroutineContext.ensureActive()
            val chunks = withContext(Dispatchers.Default) { DocumentChunker.chunk(parsed, safeName) }
            dao.deleteChunks(id)
            dao.upsertChunks(chunks.map { it.toEntity() })

            // READY — the document is searchable now; the AI macro-category
            // (§ same classifier as Memoria's) is sorted in the background
            // instead of blocking here, same reasoning as MemoryIndex.remember():
            // an on-device model classification can take several seconds, and
            // making every import wait for it was a real, avoidable slowdown
            // (§ richiesta esplicita dell'utente: "migliora drasticamente velocità").
            record = record.copy(status = DocumentStatus.READY, modifiedAt = System.currentTimeMillis())
            requirePersist(record)
            committedReady = true
            rebuildRetriever()
            classifyInBackground(id, parsed)
            Log.i(TAG, "document_ready id=$id chunks=${chunks.size} vault=${vaultPath != null}")
        } catch (t: Throwable) {
            if (t is CancellationException) {
                withContext(NonCancellable) {
                    runCatching {
                        dao.discardPartialImport(id)
                        val stored = dao.findById(id)?.toRecord()
                        if (stored == null) _documents.update { records -> records.filterNot { it.id == id } }
                        else publish(stored)
                    }.onFailure { Log.w(TAG, "import_cancel_cleanup_failed ${it.javaClass.simpleName}") }
                }
                throw t
            }
            Log.w(TAG, "import_failed id=$id ${t.javaClass.simpleName}")
            if (!committedReady) {
                val reason = when (t) {
                    is DocumentWriteRejected -> ImportFailure.STORAGE_WRITE
                    is OutOfMemoryError -> ImportFailure.OUT_OF_MEMORY
                    else -> ImportFailure.UNREADABLE
                }
                fail(record, reason)
            }
        }
    }

    /**
     * Passages from the imported documents that support [question], formatted with
     * their citation, or null when nothing is relevant enough. Mirrors the offline
     * library's contract so the coordinator can merge both grounding sources.
     */
    suspend fun documentEvidence(question: String, maxContext: Int = DocumentRetrieval.MAX_CONTEXT): String? {
        val blocks = evidenceBlocks(question, null, maxContext)
        if (blocks.isEmpty()) return null
        return blocks.joinToString("\n") { b ->
            "- [" + b.citation + "] " + PassageSanitizer.clean(b.text, EVIDENCE_CHARS).replace('\n', ' ')
        }
    }

    /**
     * Retrieval as structured blocks whose citation is built from the document's REAL metadata
     * (visible name + page/section). [onlyDocs] restricts the search to those documents; null
     * searches every READY one with the warm index (never rebuilt per message).
     */
    suspend fun evidenceBlocks(
        question: String,
        onlyDocs: Set<String>?,
        maxContext: Int = DocumentRetrieval.MAX_CONTEXT,
    ): List<EvidenceBlock> {
        val hits = if (onlyDocs == null) {
            val r = retriever ?: rebuildRetrieverOrThrow().let { retriever } ?: return emptyList()
            DocumentRetrieval.select(question, r, maxContext = maxContext)
        } else {
            val ready = _documents.value.filter { it.id in onlyDocs && it.status == DocumentStatus.READY }.map { it.id }
            if (ready.isEmpty()) return emptyList()
            val chunks = withContext(Dispatchers.IO) { readOrThrow("chunks", { Log.w(TAG, it) }) { readHook?.invoke(); dao.chunksFor(ready).map { it.toChunk() } } }
            if (chunks.isEmpty()) return emptyList()
            DocumentRetrieval.select(question, HybridDocumentRetriever(chunks), maxContext = maxContext)
        }
        return hits.map { toBlock(it.chunk) }
    }

    /** Evenly spaced passages of one document for a summary, plus whether they cover all of it. */
    suspend fun sampleBlocks(documentId: String, tokenBudget: Int): Pair<List<EvidenceBlock>, DocumentSampler.Sample>? {
        val chunks = withContext(Dispatchers.IO) { readOrThrow("sample", { Log.w(TAG, it) }) { readHook?.invoke(); dao.chunksFor(listOf(documentId)).map { it.toChunk() } } }
        if (chunks.isEmpty()) return null
        val sample = DocumentSampler.sample(chunks, tokenBudget)
        return sample.chunks.map { toBlock(it) } to sample
    }

    /** READY documents, newest first. */
    suspend fun readyDocuments(): List<DocumentRecord> {
        if (_documents.value.isEmpty()) refresh()
        return _documents.value.filter { it.status == DocumentStatus.READY }
    }

    private fun toBlock(chunk: com.simone.jarvismobile.core.document.DocumentChunk): EvidenceBlock {
        val record = _documents.value.firstOrNull { it.id == chunk.documentId }
        val name = record?.displayName?.ifBlank { null } ?: chunk.documentTitle.ifBlank { chunk.fileName }
        val citation = when {
            chunk.page != null -> "$name — pagina ${chunk.page}"
            chunk.section.isNotBlank() -> "$name — sezione ${chunk.section}"
            else -> name
        }
        return EvidenceBlock(BlockKind.DOCUMENT, citation, chunk.text, fileName = name, page = chunk.page, groupLabel = name)
    }

    /** True if at least one document is ready to be queried. */
    suspend fun hasReadyDocuments(): Boolean =
        (retriever ?: rebuildRetriever().let { retriever }) != null

    /**
     * Every chunk of the one READY document whose name matches [needle], joined
     * in order — a specific-attachment lookup ("cosa c'è scritto nel PDF X?"),
     * as opposed to [documentEvidence]'s cross-document relevance search. Fails
     * closed (null) on no match or on ambiguity, same rule as every other
     * by-name lookup in this app (see [com.simone.jarvismobile.memory.MemoryIndex.deleteByText]).
     */
    suspend fun contextFor(needle: String, maxChars: Int = 1_500): Pair<DocumentRecord, String>? {
        val n = needle.trim()
        if (n.length < 2) return null
        val match = _documents.value.filter {
            it.status == DocumentStatus.READY &&
                (it.displayName.contains(n, ignoreCase = true) || it.title?.contains(n, ignoreCase = true) == true)
        }
        val doc = match.singleOrNull() ?: return null
        val chunks = runCatching { dao.chunksFor(listOf(doc.id)) }.getOrDefault(emptyList())
        if (chunks.isEmpty()) return null
        val text = chunks.sortedBy { it.chunkIndex }.joinToString("\n") { it.text }.take(maxChars)
        return doc to text
    }

    /**
     * Photos/scans only (mimeType starting with "image/"), matched by title/tag/OCR text
     * (spec §8/§9: "search_images" as a distinct, narrower search than
     * [documentEvidence]'s cross-document relevance ranking — a "trova la
     * ricevuta delle gomme" should not also surface a PDF that happens to
     * mention gomme). Lexical only, same as the rest of this pragmatic photo
     * feature; no visual embedding model exists to rank by yet.
     */
    suspend fun searchImages(query: String, limit: Int = 5): List<DocumentRecord> {
        val n = query.trim()
        if (n.length < 2) return emptyList()
        val images = _documents.value.filter { it.status == DocumentStatus.READY && it.mimeType.startsWith("image/") }
        if (images.isEmpty()) return emptyList()
        val byMetadata = images.filter {
            it.displayName.contains(n, ignoreCase = true) ||
                it.title?.contains(n, ignoreCase = true) == true ||
                it.tags.any { tag -> tag.contains(n, ignoreCase = true) }
        }
        val chunks = runCatching { dao.chunksFor(images.map { it.id }) }.getOrDefault(emptyList())
        val byOcr = chunks.filter { it.text.contains(n, ignoreCase = true) }
            .mapNotNull { chunk -> images.firstOrNull { it.id == chunk.documentId } }
        return (byMetadata + byOcr).distinctBy { it.id }.take(limit)
    }

    /**
     * Sorts the document into the same AI macro-categories as memory, from its
     * title + a sample of the (possibly OCR'd) text, so the archive groups
     * files/photos/documents like notes. Stored as a "cat:" tag — no schema
     * change — and best-effort (empty when no model is loaded). Runs after the
     * document is already READY rather than blocking the import on an LLM
     * classification call.
     */
    private fun classifyInBackground(id: String, parsed: ParsedDocument) {
        scope.launch {
            val category = runCatching {
                val sample = listOfNotNull(parsed.metadata.title, parsed.text.take(600)).joinToString(". ")
                categoryClassifier.classify(sample)
            }.getOrDefault("")
            if (category.isBlank()) return@launch
            val existing = dao.findById(id)?.toRecord() ?: return@launch
            persist(
                existing.copy(
                    tags = (existing.tags.filterNot { it.startsWith(DOCUMENT_CATEGORY_TAG) } + "$DOCUMENT_CATEGORY_TAG$category")
                        .distinct(),
                ),
            )
        }
    }

    /**
     * Fault-injection seam for instrumented tests (null in production): runs just before every read that answers a question, and may suspend
     * (to test cancellation during a read) or throw (to test a failing DAO).
     */
    @Volatile internal var readHook: (suspend () -> Unit)? = null

    /** Same as [rebuildRetriever] for the paths that ANSWER from documents: a database error surfaces instead of becoming an empty archive. */
    private suspend fun rebuildRetrieverOrThrow(): Unit = withContext(Dispatchers.Default) {
        val chunks = readOrThrow("index", { Log.w(TAG, it) }) { readHook?.invoke(); dao.readyChunks().map { it.toChunk() } }
        retriever = if (chunks.isEmpty()) null else HybridDocumentRetriever(chunks)
    }

    private suspend fun rebuildRetriever(): Unit = withContext(Dispatchers.Default) {
        val chunks = runCatching { dao.readyChunks().map { it.toChunk() } }.getOrDefault(emptyList())
        retriever = if (chunks.isEmpty()) null else HybridDocumentRetriever(chunks)
    }

    /**
     * Writes [record] to Room and patches it into [_documents] directly,
     * instead of re-reading + re-mapping the whole table (what [refresh] does)
     * on every single status transition. An import ticks through 5-7 statuses
     * (SELECTED → COPYING → PARSING → INDEXING → READY); with the old
     * behaviour, importing one file into an archive of N documents cost
     * O(N) DB reads that many times over — the real reason imports got
     * noticeably slower as the archive grew (§ richiesta esplicita
     * dell'utente: "è un po' lento, migliora drasticamente velocità").
     */
    private suspend fun persist(record: DocumentRecord): Boolean = commitDocument(
        record = record,
        write = { dao.upsertDocument(it.toEntity()) },
        publish = ::publish,
        onWriteFailure = { Log.w(TAG, "document_write_failed ${it.javaClass.simpleName}") },
    )

    private fun publish(record: DocumentRecord) {
        _documents.update { records ->
            (records.filterNot { it.id == record.id } + record).sortedByDescending { it.importedAt }
        }
    }

    private suspend fun requirePersist(record: DocumentRecord) {
        if (!persist(record)) throw DocumentWriteRejected()
    }

    private class DocumentWriteRejected : Exception()

    private suspend fun fail(record: DocumentRecord, reason: ImportFailure) {
        Log.w(TAG, "import_failed_reason ${record.id} ${reason.name}")
        val failed = record.copy(
            status = DocumentStatus.FAILED,
            modifiedAt = System.currentTimeMillis(),
            tags = ImportFailure.withReason(record.tags, reason),
        )
        if (!persist(failed)) {
            // Storage is unavailable. Show an error for this session, never a non-durable READY record.
            publish(failed.copy(tags = ImportFailure.withReason(failed.tags, ImportFailure.STORAGE_WRITE)))
        }
    }

    private fun copyToPrivate(safeName: String, bytes: ByteArray) {
        runCatching {
            val dir = java.io.File(context.filesDir, PRIVATE_DIR).apply { mkdirs() }
            java.io.File(dir, safeName).writeBytes(bytes)
        }.onFailure { Log.w(TAG, "private_copy_failed ${it.javaClass.simpleName}") }
    }

    /** Reads at most the size limit + 1 byte, so a huge file is detected without ever being held in memory. */
    private fun readBytes(uri: Uri): ByteArray? = runCatching {
        context.contentResolver.openInputStream(uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (total <= DocumentFormatPolicy.MAX_FILE_BYTES) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                total += n
            }
            out.toByteArray()
        }
    }.getOrNull()

    private fun queryMeta(uri: Uri): Pair<String, Long> {
        var name = uri.lastPathSegment?.substringAfterLast('/') ?: "documento"
        var size = 0L
        runCatching {
            context.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        }
        return name to size
    }

    private fun guessMime(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "pdf" -> "application/pdf"
        "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
        "md", "markdown" -> "text/markdown"
        "json" -> "application/json"
        "csv" -> "text/csv"
        "html", "htm" -> "text/html"
        "epub" -> "application/epub+zip"
        "xlsx" -> "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        else -> "application/octet-stream"
    }

    private companion object {
        const val TAG = "JarvisDocImport"
        const val INDEX_VERSION = 1
        const val PRIVATE_DIR = "documents"
        const val EVIDENCE_CHARS = 600
        val VAULT_IMPORT_DIRS = listOf("20_KNOWLEDGE", "Documents")
    }
}

/** Tag prefix under which a document's AI macro-category is stored. */
const val DOCUMENT_CATEGORY_TAG = "cat:"

/** The AI macro-category of a document, or "Senza categoria" when unclassified. */
fun DocumentRecord.category(): String =
    tags.firstOrNull { it.startsWith(DOCUMENT_CATEGORY_TAG) }
        ?.removePrefix(DOCUMENT_CATEGORY_TAG)
        ?.takeIf { it.isNotBlank() }
        ?: "Senza categoria"

/** Tag prefix under which a document's user-created Archivio folder is stored. */
const val DOCUMENT_FOLDER_TAG = "folder:"

/** The user-chosen folder a document is filed under, or "" for the Documenti root. */
fun DocumentRecord.folder(): String =
    tags.firstOrNull { it.startsWith(DOCUMENT_FOLDER_TAG) }?.removePrefix(DOCUMENT_FOLDER_TAG) ?: ""
