package com.inkslate.storage

import androidx.room.withTransaction
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.serialization.*

@Serializable
private data class SwitchRecord(val token: String,val single: String?,val hadOriginal: Boolean)

private fun File.moveTo(destination: File) {
    check(!destination.exists())
    Files.move(toPath(),destination.toPath(),StandardCopyOption.ATOMIC_MOVE)
}

private fun File.synced(bytes: ByteArray) = outputStream().use { it.write(bytes); it.fd.sync() }

/**
 * The committed Room token decides which generation owns documents/. Renames stay
 * on the private volume. Recovery is itself restartable: the old directory vanishes
 * only when it has moved back into place or Room committed the new generation.
 */
internal class RestoreSwitch(private val root: File,private val db: Library) {
    private val journal = File(root,"restore.journal")
    private val dao = db.dao()
    private fun target(single: String?) = File(root,if (single == null) "documents" else "documents/$single")
    private fun old(token: String) = File(root,"restore-old-$token")

    suspend fun recover() {
        if (!journal.exists()) return
        val record = archiveJson.decodeFromString<SwitchRecord>(journal.readText())
        require(record.token.matches(validId) && record.single?.matches(validId) != false)
        val previous = old(record.token)
        val live = target(record.single)
        if (dao.marker() != record.token) {
            if (previous.exists() || !record.hadOriginal) {
                if (live.exists()) live.moveTo(File(root,"restore-rejected-${record.token}"))
                if (previous.exists()) previous.moveTo(live)
            }
        }
        check(live.exists() || !record.hadOriginal)
        check(journal.delete())
        previous.deleteRecursively()
        File(root,"restore-rejected-${record.token}").deleteRecursively()
    }

    suspend fun install(stage: File,single: String?,checkpoint: (String) -> Unit,metadata: suspend () -> Unit) {
        check(!journal.exists())
        val token = UUID.randomUUID().toString()
        val live = target(single)
        val next = if (single == null) File(stage,"documents") else File(stage,"documents/$single")
        next.mkdirs()
        live.parentFile!!.mkdirs()
        require(single == null || !live.exists())
        val record = SwitchRecord(token,single,live.exists())
        val pending = File(root,"restore.pending")
        pending.synced(archiveJson.encodeToString(record).encodeToByteArray())
        pending.moveTo(journal)
        try {
            db.withTransaction {
                metadata()
                dao.mark(RestoreMarker(token=token))
                currentCoroutineContext().ensureActive()
                if (record.hadOriginal) live.moveTo(old(token))
                checkpoint("retired")
                next.moveTo(live)
                checkpoint("swapped")
            }
            checkpoint("committed")
        } catch (failure: Throwable) {
            if (failure !is Exception && failure !is OutOfMemoryError && failure !is StackOverflowError) throw failure
            withContext(NonCancellable) { recover() }
            throw failure
        }
        withContext(NonCancellable) { recover() }
    }
}

suspend fun recoverLibrary(root: File,db: Library) {
    PageSwitch(root,db).recover()
    RestoreSwitch(root,db).recover()
}
