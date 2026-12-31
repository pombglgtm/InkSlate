package com.inkslate.storage

import androidx.room.*
import androidx.room.ForeignKey.Companion.CASCADE
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.inkslate.canvas.BackgroundMode
import com.inkslate.canvas.PageMargins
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
    val favorite: Boolean = false, val trashedAt: Long? = null,
    @ColumnInfo(defaultValue = "0") val createdAt: Long = 0L,
    @ColumnInfo(defaultValue = "0") val updatedAt: Long = 0L,
    val defaultBackgroundAsset: String? = null,
    @ColumnInfo(defaultValue = "'FILL'") val defaultBackgroundMode: BackgroundMode = BackgroundMode.FILL
) {
    @get:Ignore val isTrashed get() = trashedAt != null

    internal fun dated(fallback: Long): DocumentEntity {
        val created = createdAt.takeIf { it > 0 } ?: fallback.coerceAtLeast(1L)
        return copy(createdAt=created,updatedAt=maxOf(created,updatedAt))
    }
}

@Serializable
@Entity(tableName = "pages",
    foreignKeys = [ForeignKey(entity = DocumentEntity::class,parentColumns = ["id"],childColumns = ["documentId"],onDelete = CASCADE)],
    indices = [Index(value = ["documentId","pageIndex"],unique = true)])
data class PageEntity(
    @PrimaryKey val id: String, val documentId: String, val pageIndex: Int, val width: Float,
    val height: Float, val template: String, val sourcePdfPageIndex: Int? = null,
    val backgroundAssetName: String? = null,
    @ColumnInfo(defaultValue = "'FILL'") val backgroundMode: BackgroundMode = BackgroundMode.FILL,
    @ColumnInfo(defaultValue = "0") val bookmarked: Boolean = false,
    @ColumnInfo(defaultValue = "0") val marginLeft: Float = 0f,
    @ColumnInfo(defaultValue = "0") val marginRight: Float = 0f,
    @ColumnInfo(defaultValue = "0") val marginTop: Float = 0f,
    @ColumnInfo(defaultValue = "0") val marginBottom: Float = 0f,
    @ColumnInfo(defaultValue = "'BLANK'") val marginTemplate: String = "BLANK"
) {
    @get:Ignore val margins get() = PageMargins(marginLeft,marginRight,marginTop,marginBottom,
        PageMargins.pattern(marginTemplate))
    @get:Ignore val totalW get() = width + marginLeft + marginRight
    @get:Ignore val totalH get() = height + marginTop + marginBottom
    @get:Ignore val pdfRect get() = margins.rect(width,height)

    fun withMargins(value: PageMargins): PageEntity {
        value.checkSize(width,height)
        return copy(marginLeft=value.left,marginRight=value.right,marginTop=value.top,
            marginBottom=value.bottom,marginTemplate=value.pattern.name)
    }
}

enum class ShelfOrder { MODIFIED, CREATED, NAME }

@Dao
abstract class LibraryDao : CatalogDao() {
    // Only a successful file write changes the document clock. Rebuilding derived
    // search rows on a read must leave the user's shelf order alone.
    @Transaction open suspend fun syncPage(doc: String,scene: com.inkslate.canvas.PageScene,
                                           saved: Boolean = false,
                                           undoNotes: Map<String,ExcerptLinkEntity> = emptyMap()): List<ExcerptLinkEntity> {
        val page = scene.pageId
        if (!exists(doc,page)) return emptyList()
        if (saved) touch(doc,System.currentTimeMillis())
        indexNotes(doc,page,scene.elements.filterIsInstance<com.inkslate.canvas.TextElement>().map { it.markdownText })
        // Rebuilding the index must not replace independently edited notes with defaults.
        val previous = targetLinks(page).associateBy { it.excerptId }
        val current = scene.cards.mapNotNull { card ->
            if (!hasOrigin(card.sourceDocId,card.sourcePageIndex)) null
            else card.link(doc,page).withSavedNote(previous[card.excerptId] ?: undoNotes[card.excerptId])
        }
        if (previous.size != current.size || current.any { previous[it.excerptId] != it }) {
            clearLinks(page)
            current.forEach { insertLink(it) }
        }
        val retained = current.mapTo(hashSetOf()) { it.excerptId }
        return previous.values.filter { it.note.isNotEmpty() && it.excerptId !in retained }
    }

    @Query("UPDATE folders SET parentId=:target WHERE id=:id")
    protected abstract suspend fun moveFolder(id: String,target: String?)

    @Query("UPDATE documents SET folderId=:target WHERE id=:id")
    protected abstract suspend fun moveDocument(id: String,target: String?)

    /** A picker is a snapshot. Re-read the live parent and the entire tree in the write transaction. */
    @Transaction open suspend fun moveItem(id: String,folder: Boolean,from: String?,target: String?): Boolean {
        val rows = allFolders()
        val live = rows.filter { it.trashedAt == null }.associateBy { it.id }
        require(target == null || target in live) { "目标文件夹已失效，请重新选择" }
        val parent = if (folder) {
            val source = requireNotNull(live[id]) { "文件夹已移除" }
            require(target == null || target !in rows.tree(id)) { "不能移入自身或子文件夹" }
            source.parentId
        } else {
            requireNotNull(document(id)?.takeUnless { it.isTrashed }) { "文档已移除" }.folderId
        }
        if (parent == target) return false
        require(parent == from) { "所在目录已改变，请重新选择" }
        if (folder) moveFolder(id,target) else moveDocument(id,target)
        return true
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
    @Query("""SELECT * FROM documents WHERE trashedAt IS NULL ORDER BY
        CASE :orderBy WHEN 'MODIFIED' THEN updatedAt WHEN 'CREATED' THEN createdAt END DESC,
        title COLLATE NOCASE ASC,id ASC""")
    abstract fun notebooks(orderBy: ShelfOrder = ShelfOrder.MODIFIED): Flow<List<DocumentEntity>>
    @Query("SELECT * FROM pages WHERE documentId=:doc ORDER BY pageIndex")
    abstract suspend fun pages(doc: String): List<PageEntity>
    internal suspend fun revised(doc: String,rows: List<PageEntity>) {
        if (rows.isNotEmpty()) updatePages(rows)
        touch(doc,System.currentTimeMillis())
    }

    @Query("UPDATE pages SET bookmarked=:marked WHERE documentId=:doc AND id=:page")
    abstract suspend fun setBookmark(doc: String,page: String,marked: Boolean): Int
    @Query("SELECT EXISTS(SELECT 1 FROM pages WHERE id=:page AND documentId=:doc)")
    abstract suspend fun exists(doc: String,page: String): Boolean
    @Insert abstract suspend fun insertFolder(folder: FolderEntity)
    @Insert protected abstract suspend fun insertRow(doc: DocumentEntity)
    internal suspend fun insertDocument(doc: DocumentEntity): DocumentEntity =
        doc.dated(System.currentTimeMillis()).also { insertRow(it) }

    @Insert protected abstract suspend fun insertPageRow(page: PageEntity)
    @Transaction open suspend fun insertPage(page: PageEntity) {
        insertPageRow(page)
        touch(page.documentId,System.currentTimeMillis())
    }

    @Query("""UPDATE documents SET updatedAt = MAX(:now,updatedAt+1)
        WHERE id=:id AND updatedAt < 9223372036854775807""")
    protected abstract suspend fun touch(id: String,now: Long)
    @Query("SELECT * FROM pages WHERE id=:id")
    protected abstract suspend fun pageById(id: String): PageEntity?
    @Query("SELECT * FROM pages WHERE documentId=:id ORDER BY pageIndex LIMIT 1")
    abstract suspend fun firstPage(id: String): PageEntity?
    @Query("UPDATE folders SET title=:title WHERE id=:id") abstract suspend fun renameFolder(id: String,title: String)
    @Query("UPDATE documents SET title=:title WHERE id=:id AND title<>:title")
    protected abstract suspend fun changeTitle(id: String,title: String): Int
    @Transaction open suspend fun renameDocument(id: String,title: String) {
        if (changeTitle(id,title)>0) touch(id,System.currentTimeMillis())
    }
    suspend fun setTemplate(id: String,template: String) =
        setPaper(id,template,null,BackgroundMode.FILL,PaperScope.PAGE)

    @Transaction open suspend fun setPaper(id: String,template: String,asset: String?,
                                           mode: BackgroundMode,scope: PaperScope) {
        val page = checkNotNull(pageById(id))
        require(page.sourcePdfPageIndex == null)
        val doc = checkNotNull(document(page.documentId))
        com.inkslate.canvas.PageTemplate.valueOf(template)
        if (asset != null) require(doc.type != "INFINITE_CANVAS" && assetNamePattern.matches(asset))
        val layout = if (asset == null) BackgroundMode.FILL else mode
        val next = if (scope == PaperScope.PAGE) doc else doc.copy(defaultTemplate=template,
            defaultBackgroundAsset=asset,defaultBackgroundMode=layout)
        val targets = if (scope == PaperScope.ALL) pages(doc.id) else listOf(page)
        val changed = targets.mapNotNull { row ->
            if (row.sourcePdfPageIndex != null) null else row.copy(template=template,backgroundAssetName=asset,
                backgroundMode=layout).takeUnless { it == row }
        }
        if (doc != next) updateDoc(next)
        if (changed.isNotEmpty()) updatePages(changed)
        if (doc != next || changed.isNotEmpty()) touch(doc.id,System.currentTimeMillis())
    }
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
        if (!exists(doc,id)) return
        removePage(doc,id)
        touch(doc,System.currentTimeMillis())
    }
    private suspend fun removePage(doc: String,id: String) {
        origin(doc,id)?.let { clearOrigin(doc,it) }
        deletePageRow(doc,id)
        clearText(doc,id)
    }
    @Query("SELECT id FROM documents") abstract suspend fun documentIds(): List<String>

    @Query("SELECT documentId, COUNT(*) AS total FROM pages GROUP BY documentId")
    abstract fun counts(): Flow<List<PageCount>>

    // Bulk import and restore insert metadata with the original document clock.
    @Insert internal abstract suspend fun insertPages(rows: List<PageEntity>)
    @Update protected abstract suspend fun updatePages(rows: List<PageEntity>)
    @Query("UPDATE pages SET pageIndex=-1-pageIndex WHERE documentId=:doc")
    protected abstract suspend fun park(doc: String)
    @Query("DELETE FROM pdf_text WHERE documentId=:doc AND pageId=:id")
    protected abstract suspend fun clearText(doc: String, id: String)
    @Query("DELETE FROM pdf_text WHERE documentId=:doc")
    protected abstract suspend fun clearDocument(doc: String)
    @Insert protected abstract suspend fun saveText(text: PdfText)

    @Transaction open suspend fun importPdf(doc: DocumentEntity, rows: List<PageEntity>): DocumentEntity {
        require(rows.isNotEmpty() && rows.withIndex().all { (i, p) ->
            p.documentId == doc.id && p.pageIndex == i && p.sourcePdfPageIndex == i
        })
        val inserted = insertDocument(doc)
        insertPages(rows)
        return inserted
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
        if (before == after) return
        park(doc)
        for (id in old.keys - ids) removePage(doc,id)
        updatePages(after.filter { it.id in old })
        insertPages(after.filterNot { it.id in old })
        touch(doc,System.currentTimeMillis())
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
        substr(t.content,max(1,instr(lower(t.content),lower(:literal))-25),length(:literal)+64) AS snippet,NULL AS excerptId
        FROM pdf_text AS t JOIN pages AS p ON p.id=t.pageId AND p.documentId=t.documentId
        WHERE t.documentId=:doc AND t.tokens MATCH :match AND instr(lower(t.content),lower(:literal))>0
        ORDER BY p.pageIndex, t.sourcePdfPageIndex DESC""")
    protected abstract suspend fun hits(doc: String, match: String, literal: String): List<SearchHit>

    open suspend fun search(doc: String, query: String): List<SearchHit> {
        val text = query.trim().take(128)
        return if (text.isEmpty()) emptyList() else hits(doc, tokens(text).split(" ").take(12).joinToString(" "), text) +
            noteMatches(doc,text).map { SearchHit(checkNotNull(it.pageId),checkNotNull(it.sourceIndex),it.snippet,it.excerptId) }
    }

    @Transaction open suspend fun create(doc: DocumentEntity,first: PageEntity) {
        require(first.documentId == doc.id && first.pageIndex == 0)
        insertDocument(doc)
        insertPageRow(first)
    }
    @Transaction open suspend fun deleteTree(folder: String): List<String> {
        val before = documentIds()
        deleteFolder(folder)
        return (before - documentIds().toSet()).also { ids -> ids.forEach { clearDocument(it) } }
    }
}

@Database(entities = [FolderEntity::class,DocumentEntity::class,PageEntity::class,PdfText::class,
    TagEntity::class,DocumentTagCrossRef::class,ExcerptLinkEntity::class,RestoreMarker::class], version = 6,exportSchema = true)
abstract class Library : RoomDatabase() {
    abstract fun dao(): LibraryDao
}

val LIBRARY_3_4 = object : Migration(3,4) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE documents ADD COLUMN createdAt INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE documents ADD COLUMN updatedAt INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE documents ADD COLUMN defaultBackgroundAsset TEXT")
        db.execSQL("ALTER TABLE documents ADD COLUMN defaultBackgroundMode TEXT NOT NULL DEFAULT 'FILL'")
        db.execSQL("ALTER TABLE pages ADD COLUMN backgroundAssetName TEXT")
        db.execSQL("ALTER TABLE pages ADD COLUMN backgroundMode TEXT NOT NULL DEFAULT 'FILL'")
        // Older releases recorded no creation time. Backfill once without scanning page files.
        val now = System.currentTimeMillis().coerceAtLeast(1L)
        db.execSQL("UPDATE documents SET createdAt=?, updatedAt=?", arrayOf(now,now))
    }
}

val LIBRARY_4_5 = object : Migration(4,5) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE pages ADD COLUMN bookmarked INTEGER NOT NULL DEFAULT 0")
    }
}

val LIBRARY_5_6 = object : Migration(5,6) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE pages ADD COLUMN marginLeft REAL NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE pages ADD COLUMN marginRight REAL NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE pages ADD COLUMN marginTop REAL NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE pages ADD COLUMN marginBottom REAL NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE pages ADD COLUMN marginTemplate TEXT NOT NULL DEFAULT 'BLANK'")
        db.execSQL("ALTER TABLE excerpt_links ADD COLUMN note TEXT NOT NULL DEFAULT ''")
    }
}

fun RoomDatabase.Builder<Library>.withLibraryMigrations() =
    addMigrations(LIBRARY_1_2,LIBRARY_2_3,LIBRARY_3_4,LIBRARY_4_5,LIBRARY_5_6)
