package com.inkslate.notes

import androidx.compose.runtime.*
import com.inkslate.canvas.excerptNotePrefix
import com.inkslate.storage.ExcerptLinkEntity
import kotlinx.coroutines.*

/** A pane owns its input, while writes outlive configuration changes in the
 * document IO scope. Keep at most one update in flight and one pending value. */
internal class ExcerptNoteDraft(
    val link: ExcerptLinkEntity,
    private val io: CoroutineScope,
    private val save: suspend (String) -> Unit
) {
    var text by mutableStateOf(link.note)
        private set
    var failed by mutableStateOf(false)
        private set
    private var pending: String? = null
    private var saving: Deferred<Boolean>? = null

    @Synchronized fun change(input: String) {
        val value = input.excerptNotePrefix()
        if (text == value) return
        text = value
        pending = value
        flush()
    }

    @Synchronized fun flush(): Deferred<Boolean> {
        saving?.let { return it }
        if (pending == null) return CompletableDeferred(true)
        failed = false
        return io.async(start=CoroutineStart.LAZY) { drain() }.also {
            saving = it
            it.start()
        }
    }

    private suspend fun drain(): Boolean {
        while (true) {
            val value = synchronized(this) { checkNotNull(pending) }
            val ok = try {
                save(value)
                true
            } catch (e: CancellationException) { throw e }
              catch (_: Exception) { false }
            synchronized(this) {
                if (pending == value) {
                    saving = null
                    if (ok) pending = null
                    failed = !ok
                    return ok
                }
            }
        }
    }
}

internal fun NotebookModel.editNote(link: ExcerptLinkEntity) {
    if (busy || desk?.locked == true) return
    val doc = document ?: return
    val latest = doc.excerpts[link.sourcePageIndex]?.find { it.link.excerptId == link.excerptId } ?: return
    rich?.noteDraft = doc.noteDraft(latest.link)
}

internal fun NotebookModel.finishNote(draft: ExcerptNoteDraft) = action {
    if (draft.flush().await() && rich?.noteDraft === draft) rich?.noteDraft = null
}
