package reikai.data.chapter

import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import dev.zacsweers.metro.Inject
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import tachiyomi.data.Chapter_file_claim
import tachiyomi.data.Chapter_relink

/** All methods run under the same file lock as the download managers. Queue inside the address transaction. */
@Inject
class ReleaseTransfers(private val ledger: ReleaseLedger) {
    private val q = ledger.queries

    suspend fun claims(id: Long) = q.claims(id).awaitAsList()

    suspend fun protect(id: Long, root: String, path: String, proof: String) {
        val claim = claims(id).singleOrNull()
        if (claim == null) {
            check(q.claim(id, root, ChapterFiles.pathKey(path), path, proof, 1) == 1L)
        } else {
            check(
                claim.storage_root == root && claim.relative_path == path && claim.proof == proof &&
                    claim.verified == 1L,
            )
        }
    }

    suspend fun release(claim: Chapter_file_claim) {
        check(q.releaseClaim(claim.recovery_id, claim.storage_root, claim.path_key) == 1L)
    }

    suspend fun queue(id: Long, seq: Long, file: FileBinding, undo: Boolean) {
        protect(id, file.root, file.from, file.proof)
        val dest = ChapterFiles.pathKey(file.to)
        check(q.claim(id, file.root, dest, file.to, file.proof, 0) == 1L)
        val direction = if (undo) "undo" else "forward"
        check(q.queue(id, seq, direction, file.root, ChapterFiles.pathKey(file.from), dest) == 1L)
    }

    /** Drop a move that can no longer finish: [root] is not where it began, or neither of its files is left. */
    suspend fun abandon(id: Long, root: String, files: ChapterFiles): Boolean {
        val job = q.transfer(id).awaitAsOneOrNull() ?: return false
        val claims = claims(id)
        if (job.storage_root == root && claims.any { !files.missing(it.relative_path, it.proof) }) return false
        ledger.atomic {
            check(q.finish(id, job.sequence) == 1L)
            claims.forEach { release(it) }
            if (job.direction == "undo") check(q.forget(id, job.sequence) == 1L)
        }
        return true
    }

    /** A failed copy leaves both paths reserved. A verified destination survives loss of the original. */
    suspend fun finish(
        id: Long,
        root: String,
        files: ChapterFiles,
        fresh: Boolean,
        stillOwned: suspend (Chapter_relink, Boolean) -> Unit,
    ) {
        val job = q.transfer(id).awaitAsOneOrNull() ?: return
        val record = checkNotNull(ledger.record(id))
        check(job.storage_root == root && job.sequence == record.sequence && record.storage_root == root)
        val undo = job.direction == "undo"
        val claims = claims(id)
        val from = claims.single { it.path_key == job.from_key && it.verified == 1L }
        val to = claims.single { it.path_key == job.to_key && it.verified == 0L }
        check(from.proof == record.proof && to.proof == record.proof && claims.size == 2)
        check(from.relative_path == if (undo) record.new_path else record.old_path)
        check(to.relative_path == if (undo) record.old_path else record.new_path)
        stillOwned(record, undo)
        if (job.phase == "queued") {
            if (fresh) {
                files.copy(from.relative_path, to.relative_path, from.proof)
            } else {
                files.resume(from.relative_path, to.relative_path, from.proof)
            }
            stillOwned(record, undo)
            check(q.verify(id, job.sequence) == 1L)
        }
        files.verified(to.relative_path, to.proof)
        currentCoroutineContext().ensureActive()
        stillOwned(record, undo)
        if (files.present(from.relative_path)) files.delete(from.relative_path, from.proof)
        files.finishRetired(from.relative_path, from.proof, to.relative_path)
        files.verified(to.relative_path, to.proof)
        ledger.atomic {
            stillOwned(record, undo)
            check(q.finish(id, job.sequence) == 1L)
            release(from)
            release(to)
            if (undo) {
                if (record.binding(true).since != null) protect(id, root, to.relative_path, to.proof)
                check(q.forget(id, job.sequence) == 1L)
            }
        }
    }
}
