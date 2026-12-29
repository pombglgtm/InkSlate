package com.inkslate.storage

import androidx.room.*
import androidx.room.ForeignKey.Companion.CASCADE
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "folders",
    foreignKeys = [ForeignKey(entity = FolderEntity::class,parentColumns = ["id"],childColumns = ["parentId"],onDelete = CASCADE)],
    indices = [Index("parentId")])
data class FolderEntity(@PrimaryKey val id: String, val parentId: String?, val title: String)

@Entity(tableName = "documents",
    foreignKeys = [ForeignKey(entity = FolderEntity::class,parentColumns = ["id"],childColumns = ["folderId"],onDelete = CASCADE)],
    indices = [Index("folderId"),Index("trashedAt")])
data class DocumentEntity(
    @PrimaryKey val id: String, val folderId: String?, val title: String, val paperSize: String,
    val width: Float, val height: Float, val defaultTemplate: String, val type: String = "NOTE",
    val favorite: Boolean = false, val trashedAt: Long? = null
)

@Entity(tableName = "pages",
    foreignKeys = [ForeignKey(entity = DocumentEntity::class,parentColumns = ["id"],childColumns = ["documentId"],onDelete = CASCADE)],
    indices = [Index(value = ["documentId","pageIndex"],unique = true)])
data class PageEntity(
    @PrimaryKey val id: String, val documentId: String, val pageIndex: Int, val width: Float,
    val height: Float, val template: String, val sourcePdfPageIndex: Int? = null
)

@Dao
abstract class LibraryDao {
    @Query("SELECT * FROM folders ORDER BY title") abstract fun folders(): Flow<List<FolderEntity>>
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
    @Query("DELETE FROM pages WHERE id=:id AND documentId=:doc") abstract suspend fun deletePage(doc: String,id: String)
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
        for (id in old.keys - ids) {
            deletePage(doc, id)
            clearText(doc, id)
        }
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

@Database(entities = [FolderEntity::class,DocumentEntity::class,PageEntity::class,PdfText::class], version = 2,exportSchema = true)
abstract class Library : RoomDatabase() {
    abstract fun dao(): LibraryDao
}
