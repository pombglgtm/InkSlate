package com.inkslate.storage

import androidx.room.*
import androidx.room.ForeignKey.Companion.CASCADE
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName = "folders",
    foreignKeys = [ForeignKey(entity = FolderEntity::class,parentColumns = ["id"],childColumns = ["parentId"],onDelete = CASCADE)],
    indices = [Index("parentId")])
data class FolderEntity(@PrimaryKey val id: String, val parentId: String?, val title: String,
    val trashedAt: Long? = null)

@Serializable
@Entity(tableName = "documents",
    foreignKeys = [ForeignKey(entity = FolderEntity::class,parentColumns = ["id"],childColumns = ["folderId"],onDelete = CASCADE)],
    indices = [Index("folderId"),Index("trashedAt")])
data class DocumentEntity(
    @PrimaryKey val id: String, val folderId: String?, val title: String, val paperSize: String,
    val width: Float, val height: Float, val defaultTemplate: String, val type: String = "NOTE",
    val favorite: Boolean = false, val trashedAt: Long? = null
) {
    @get:Ignore val isTrashed get() = trashedAt != null
}

@Serializable
@Entity(tableName = "pages",
    foreignKeys = [ForeignKey(entity = DocumentEntity::class,parentColumns = ["id"],childColumns = ["documentId"],onDelete = CASCADE)],
    indices = [Index(value = ["documentId","pageIndex"],unique = true)])
data class PageEntity(
    @PrimaryKey val id: String, val documentId: String, val pageIndex: Int, val width: Float,
    val height: Float, val template: String, val sourcePdfPageIndex: Int? = null
)

@Dao
abstract class LibraryDao : CatalogDao() {
    @Transaction open suspend fun syncPage(doc: String,scene: com.inkslate.canvas.PageScene) {
        val page = scene.pageId
        if (!exists(doc,page)) return
        indexNotes(doc,page,scene.elements.filterIsInstance<com.inkslate.canvas.TextElement>().map { it.markdownText })
        clearLinks(page)
        for (card in scene.cards) if (hasOrigin(card.sourceDocId,card.sourcePageIndex))
            insertLink(card.link(doc,page))
    }

    @Transaction open suspend fun softDelete(id: String, folder: Boolean, time: Long = System.currentTimeMillis()): List<String> {
        val rows = allFolders()
        val tree = if (folder) rows.tree(id) else emptySet()
        for (row in rows) if (row.id in tree && row.trashedAt == null) updateFolder(row.copy(trashedAt=time))
        val docs = allDocs().filter { !it.isTrashed && (if (folder) it.folderId in tree else it.id == id) }
        docs.forEach { updateDoc(it.copy(trashedAt=time)) }
        return docs.map { it.id }
    }

    @Transaction open suspend fun restoreItem(id: String,folder: Boolean) {
        val rows = allFolders()
        val live = rows.filter { it.trashedAt == null }.mapTo(mutableSetOf()) { it.id }
        if (!folder) {
            val doc = document(id) ?: return
            updateDoc(doc.copy(trashedAt=null,folderId=doc.folderId?.takeIf(live::contains)))
            return
        }
        val time = rows.find { it.id == id }?.trashedAt ?: return
        val tree = rows.tree(id)
        val restored = rows.filter { it.id in tree && it.trashedAt == time }
        live.addAll(restored.map { it.id })
        for (row in restored) updateFolder(row.copy(trashedAt=null,parentId=row.parentId?.takeIf(live::contains)))
        for (doc in allDocs()) if (doc.folderId in tree && doc.folderId in live && doc.trashedAt == time)
            updateDoc(doc.copy(trashedAt=null))
    }

    @Transaction open suspend fun purge(id: String?,folder: Boolean): List<String> {
        if (id != null && !folder) {
            require(document(id)?.isTrashed == true)
            deleteDocument(id)
            return listOf(id)
        }
        val rows = allFolders()
        val tree = if (id == null) rows.filter { it.trashedAt != null }.map { it.id }.toSet() else rows.tree(id)
        require(rows.none { it.id in tree && it.trashedAt == null })
        val docs = allDocs().filter { if (id == null) it.isTrashed else it.folderId in tree }
        require(docs.all { it.isTrashed })
        docs.forEach { deleteDocument(it.id) }
        tree.forEach { deleteFolder(it) }
        return docs.map { it.id }
    }

    @Query("SELECT * FROM folders WHERE trashedAt IS NULL ORDER BY title") abstract fun folders(): Flow<List<FolderEntity>>
    @Query("SELECT * FROM documents WHERE trashedAt IS NULL ORDER BY title")
    abstract fun notebooks(): Flow<List<DocumentEntity>>
    @Query("SELECT * FROM pages WHERE documentId=:doc ORDER BY pageIndex")
    abstract suspend fun pages(doc: String): List<PageEntity>
    @Query("SELECT EXISTS(SELECT 1 FROM pages WHERE id=:page AND documentId=:doc)")
    abstract suspend fun exists(doc: String,page: String): Boolean
    @Insert abstract suspend fun insertFolder(folder: FolderEntity)
    @Insert abstract suspend fun insertDocument(doc: DocumentEntity)
    @Insert abstract suspend fun insertPage(page: PageEntity)
    @Query("UPDATE folders SET title=:title WHERE id=:id") abstract suspend fun renameFolder(id: String,title: String)
    @Query("UPDATE documents SET title=:title WHERE id=:id") abstract suspend fun renameDocument(id: String,title: String)
    @Query("UPDATE pages SET template=:template WHERE id=:id") abstract suspend fun setTemplate(id: String,template: String)
    @Query("DELETE FROM folders WHERE id=:id") abstract suspend fun deleteFolder(id: String)
    @Query("DELETE FROM documents WHERE id=:id") protected abstract suspend fun deleteRow(id: String)
    @Transaction open suspend fun deleteDocument(id: String) {
        clearDocument(id)
        deleteRow(id)
    }
    @Query("DELETE FROM pages WHERE id=:id AND documentId=:doc")
    protected abstract suspend fun deletePageRow(doc: String,id: String)
    @Query("SELECT sourcePdfPageIndex FROM pages WHERE id=:id AND documentId=:doc")
    protected abstract suspend fun origin(doc: String,id: String): Int?
    @Transaction open suspend fun deletePage(doc: String,id: String) {
        origin(doc,id)?.let { clearOrigin(doc,it) }
        deletePageRow(doc,id)
        clearText(doc,id)
    }
    @Query("SELECT id FROM documents") abstract suspend fun documentIds(): List<String>

    @Query("SELECT documentId, COUNT(*) AS total FROM pages GROUP BY documentId")
    abstract fun counts(): Flow<List<PageCount>>

    @Insert protected abstract suspend fun insertPages(rows: List<PageEntity>)
    @Update protected abstract suspend fun updatePages(rows: List<PageEntity>)
    @Query("UPDATE pages SET pageIndex=-1-pageIndex WHERE documentId=:doc")
    protected abstract suspend fun park(doc: String)
    @Query("DELETE FROM pdf_text WHERE documentId=:doc AND pageId=:id")
    protected abstract suspend fun clearText(doc: String, id: String)
    @Query("DELETE FROM pdf_text WHERE documentId=:doc")
    protected abstract suspend fun clearDocument(doc: String)
    @Insert protected abstract suspend fun saveText(text: PdfText)

    @Transaction open suspend fun importPdf(doc: DocumentEntity, rows: List<PageEntity>) {
        require(rows.isNotEmpty() && rows.withIndex().all { (i, p) ->
            p.documentId == doc.id && p.pageIndex == i && p.sourcePdfPageIndex == i
        })
        insertDocument(doc)
        insertPages(rows)
    }

    // Reject stale plans and park every ordinal below zero to avoid UNIQUE collisions.
    @Transaction open suspend fun applyPlan(doc: String, before: List<PageEntity>, after: List<PageEntity>) {
        require(pages(doc) == before && after.isNotEmpty())
        val old = before.associateBy { it.id }
        val ids = after.map { it.id }.toSet()
        require(ids.size == after.size)
        after.forEachIndexed { i, p ->
            require(p.documentId == doc && p.pageIndex == i)
            val previous = old[p.id]
            require(if (previous == null) p.sourcePdfPageIndex == null else previous.copy(pageIndex = i) == p)
        }
        park(doc)
        for (id in old.keys - ids) deletePage(doc,id)
        updatePages(after.filter { it.id in old })
        insertPages(after.filterNot { it.id in old })
    }

    // Only PDF source rows use non-negative source indices. A note row is a
    // derived index of a text box, never part of the PageEntity mapping.
    @Query("SELECT pageId FROM pdf_text WHERE documentId=:doc AND sourcePdfPageIndex>=0")
    abstract suspend fun indexed(doc: String): List<String>
    @Query("""SELECT DISTINCT pageId FROM pdf_text
        WHERE tokens MATCH 'inkslatenote' AND documentId=:doc AND sourcePdfPageIndex<0""")
    abstract suspend fun annotationPages(doc: String): List<String>

    @Query("DELETE FROM pdf_text WHERE documentId=:doc AND pageId=:id AND sourcePdfPageIndex>=0")
    protected abstract suspend fun clearSource(doc: String,id: String)
    @Query("""DELETE FROM pdf_text
        WHERE tokens MATCH 'inkslatenote' AND documentId=:doc AND pageId=:id AND sourcePdfPageIndex<0""")
    protected abstract suspend fun clearNotes(doc: String,id: String)
    @Query("""SELECT content FROM pdf_text WHERE tokens MATCH 'inkslatenote'
        AND documentId=:doc AND pageId=:id AND sourcePdfPageIndex<0
        ORDER BY sourcePdfPageIndex DESC""")
    protected abstract suspend fun notes(doc: String,id: String): List<String>

    @Transaction open suspend fun indexNotes(doc: String,id: String,texts: List<String>) {
        if (notes(doc,id) == texts || !exists(doc,id)) return
        clearNotes(doc,id)
        texts.forEachIndexed { i, text -> saveText(PdfText(doc,id,-1-i,text,"inkslatenote "+tokens(text))) }
    }

    @Transaction open suspend fun indexPage(page: PageEntity, content: String) {
        if (!exists(page.documentId, page.id)) return
        clearSource(page.documentId, page.id)
        saveText(PdfText(page.documentId, page.id, requireNotNull(page.sourcePdfPageIndex), content, tokens(content)))
    }

    @Query("""SELECT t.pageId, t.sourcePdfPageIndex,
        substr(t.content,max(1,instr(lower(t.content),lower(:literal))-25),length(:literal)+64) AS snippet
        FROM pdf_text AS t JOIN pages AS p ON p.id=t.pageId AND p.documentId=t.documentId
        WHERE t.documentId=:doc AND t.tokens MATCH :match AND instr(lower(t.content),lower(:literal))>0
        ORDER BY p.pageIndex, t.sourcePdfPageIndex DESC""")
    protected abstract suspend fun hits(doc: String, match: String, literal: String): List<SearchHit>

    open suspend fun search(doc: String, query: String): List<SearchHit> {
        val text = query.trim().take(128)
        return if (text.isEmpty()) emptyList() else hits(doc, tokens(text).split(" ").take(12).joinToString(" "), text)
    }

    @Transaction open suspend fun create(doc: DocumentEntity,first: PageEntity) {
        require(first.documentId == doc.id && first.pageIndex == 0)
        insertDocument(doc)
        insertPage(first)
    }
    @Transaction open suspend fun deleteTree(folder: String): List<String> {
        val before = documentIds()
        deleteFolder(folder)
        return (before - documentIds().toSet()).also { ids -> ids.forEach { clearDocument(it) } }
    }
}

@Database(entities = [FolderEntity::class,DocumentEntity::class,PageEntity::class,PdfText::class,
    TagEntity::class,DocumentTagCrossRef::class,ExcerptLinkEntity::class,RestoreMarker::class], version = 3,exportSchema = true)
abstract class Library : RoomDatabase() {
    abstract fun dao(): LibraryDao
}
