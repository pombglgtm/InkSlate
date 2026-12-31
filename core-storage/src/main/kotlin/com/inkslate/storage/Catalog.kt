package com.inkslate.storage

import androidx.room.*
import androidx.room.ForeignKey.Companion.CASCADE
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.inkslate.canvas.*
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.Serializable

@Serializable
@Entity(tableName="tags", indices=[Index("title",unique=true)])
data class TagEntity(@PrimaryKey val id: String, val title: String)

@Serializable
@Entity(tableName="document_tags", primaryKeys=["documentId","tagId"], indices=[Index("tagId")],
    foreignKeys=[
        ForeignKey(entity=DocumentEntity::class,parentColumns=["id"],childColumns=["documentId"],onDelete=CASCADE),
        ForeignKey(entity=TagEntity::class,parentColumns=["id"],childColumns=["tagId"],onDelete=CASCADE)])
data class DocumentTagCrossRef(val documentId: String,val tagId: String)

@Serializable
@Entity(tableName="excerpt_links", indices=[Index("sourceDocId","sourcePageIndex"),Index("targetPageId"),Index("targetDocId")],
    foreignKeys=[
        ForeignKey(entity=DocumentEntity::class,parentColumns=["id"],childColumns=["sourceDocId"],onDelete=CASCADE),
        ForeignKey(entity=DocumentEntity::class,parentColumns=["id"],childColumns=["targetDocId"],onDelete=CASCADE),
        ForeignKey(entity=PageEntity::class,parentColumns=["id"],childColumns=["targetPageId"],onDelete=CASCADE)])
data class ExcerptLinkEntity(
    @PrimaryKey val excerptId: String, val targetDocId: String, val targetPageId: String,
    val sourceDocId: String, val sourcePageIndex: Int,
    val normalizedLeft: Float, val normalizedTop: Float, val normalizedRight: Float,
    val normalizedBottom: Float, val createdAt: Long,
    @ColumnInfo(defaultValue = "''") val note: String = ""
) {
    fun rect() = Bounds(normalizedLeft,normalizedTop,normalizedRight,normalizedBottom)
}

fun ExcerptCardElement.link(doc: String,page: String) = normalizedRect.run {
    ExcerptLinkEntity(excerptId,doc,page,sourceDocId,sourcePageIndex,l,t,r,b,createdAt)
}

data class ExcerptDestination(@Embedded val link: ExcerptLinkEntity,val targetTitle: String)

fun ExcerptLinkEntity.sameCard(other: ExcerptLinkEntity?) =
    other != null && other.copy(note=note) == this

internal fun ExcerptLinkEntity.withSavedNote(saved: ExcerptLinkEntity?) =
    if (saved != null && saved.copy(note="") == this) saved else this

@Entity(tableName="restore_marker")
data class RestoreMarker(@PrimaryKey val slot: Int=1,val token: String)

data class GlobalHit(val documentId: String,val title: String,val kind: String,val snippet: String,
    val pageId: String?,val pageIndex: Int?,val sourceIndex: Int?,val excerptId: String? = null)

abstract class CatalogDao {
    @Query("SELECT * FROM documents") abstract suspend fun allDocs(): List<DocumentEntity>
    @Query("SELECT * FROM documents WHERE id=:id") abstract suspend fun document(id: String): DocumentEntity?
    @Query("SELECT * FROM folders") abstract suspend fun allFolders(): List<FolderEntity>
    @Query("SELECT * FROM pages ORDER BY documentId,pageIndex") abstract suspend fun allPages(): List<PageEntity>
    @Query("SELECT * FROM tags ORDER BY title") abstract fun tags(): Flow<List<TagEntity>>
    @Query("SELECT * FROM tags") abstract suspend fun allTags(): List<TagEntity>
    @Query("SELECT * FROM document_tags") abstract fun assignments(): Flow<List<DocumentTagCrossRef>>
    @Query("SELECT * FROM document_tags") abstract suspend fun allAssignments(): List<DocumentTagCrossRef>
    @Query("SELECT * FROM documents WHERE trashedAt IS NOT NULL ORDER BY trashedAt DESC")
    abstract fun trash(): Flow<List<DocumentEntity>>
    @Query("SELECT * FROM folders WHERE trashedAt IS NOT NULL ORDER BY trashedAt DESC")
    abstract fun trashFolders(): Flow<List<FolderEntity>>
    @Insert abstract suspend fun addTag(tag: TagEntity)
    @Query("UPDATE tags SET title=:title WHERE id=:id") abstract suspend fun renameTag(id: String,title: String)
    @Query("DELETE FROM tags WHERE id=:id") abstract suspend fun deleteTag(id: String)
    @Insert abstract suspend fun assign(ref: DocumentTagCrossRef)
    @Delete abstract suspend fun unassign(ref: DocumentTagCrossRef)
    @Query("UPDATE documents SET favorite=:value WHERE id=:id")
    abstract suspend fun favorite(id: String,value: Boolean)
    @Update abstract suspend fun updateDoc(doc: DocumentEntity)
    @Update abstract suspend fun updateFolder(folder: FolderEntity)
    @Query("SELECT * FROM excerpt_links") abstract suspend fun links(): List<ExcerptLinkEntity>
    @Query("SELECT * FROM excerpt_links WHERE excerptId=:id") abstract suspend fun link(id: String): ExcerptLinkEntity?
    @Query("""SELECT x.*,d.title AS targetTitle FROM excerpt_links x
        JOIN documents d ON d.id=x.targetDocId WHERE x.sourceDocId=:doc
        ORDER BY x.createdAt DESC,x.excerptId""")
    abstract fun excerpts(doc: String): Flow<List<ExcerptDestination>>

    @Query("UPDATE excerpt_links SET note=:note WHERE excerptId=:id")
    protected abstract suspend fun writeExcerptNote(id: String,note: String)

    @Transaction open suspend fun updateNote(link: ExcerptLinkEntity,note: String) {
        require(note == note.excerptNotePrefix()) { "摘录备注最多 500 字" }
        check(link.sameCard(link(link.excerptId))) { "摘录已移除" }
        writeExcerptNote(link.excerptId,note)
    }

    @Query("DELETE FROM excerpt_links WHERE excerptId=:id")
    abstract suspend fun deleteLink(id: String)

    @Query("SELECT * FROM excerpt_links WHERE sourceDocId=:doc AND sourcePageIndex=:idx")
    abstract suspend fun backlinks(doc: String,idx: Int): List<ExcerptLinkEntity>
    @Query("DELETE FROM excerpt_links WHERE sourceDocId=:doc AND sourcePageIndex=:idx")
    abstract suspend fun clearOrigin(doc: String,idx: Int)
    @Query("SELECT * FROM excerpt_links WHERE targetPageId=:page")
    protected abstract suspend fun targetLinks(page: String): List<ExcerptLinkEntity>
    @Query("DELETE FROM excerpt_links WHERE targetPageId=:page") abstract suspend fun clearLinks(page: String)
    @Query("SELECT EXISTS(SELECT 1 FROM pages WHERE documentId=:doc AND sourcePdfPageIndex=:idx)")
    abstract suspend fun hasOrigin(doc: String,idx: Int): Boolean
    @Insert abstract suspend fun insertLink(link: ExcerptLinkEntity)
    @Query("SELECT token FROM restore_marker WHERE slot=1") abstract suspend fun marker(): String?
    @Query("SELECT token FROM restore_marker WHERE slot=2") internal abstract suspend fun pageMarker(): String?
    @Upsert abstract suspend fun mark(row: RestoreMarker)
    @Query("DELETE FROM documents") abstract suspend fun wipeDocuments()
    @Query("DELETE FROM folders") abstract suspend fun wipeFolders()
    @Query("DELETE FROM tags") abstract suspend fun wipeTags()
    @Query("DELETE FROM pdf_text") abstract suspend fun wipeSearch()

    @Query("""SELECT d.id AS documentId,d.title,'标题' AS kind,d.title AS snippet,
        NULL AS pageId,NULL AS pageIndex,NULL AS sourceIndex,NULL AS excerptId FROM documents d
        WHERE d.trashedAt IS NULL AND instr(lower(d.title),lower(:literal))>0
        UNION ALL SELECT d.id,d.title,'标签',g.title,NULL,NULL,NULL,NULL
        FROM documents d JOIN document_tags x ON x.documentId=d.id JOIN tags g ON x.tagId=g.id
        WHERE d.trashedAt IS NULL AND instr(lower(g.title),lower(:literal))>0
        UNION ALL SELECT d.id,d.title,CASE WHEN t.sourcePdfPageIndex<0 THEN '文本框' ELSE 'PDF原文' END,
        substr(t.content,max(1,instr(lower(t.content),lower(:literal))-25),length(:literal)+64),
        p.id,(SELECT COUNT(*) FROM pages prior WHERE prior.documentId=p.documentId AND prior.pageIndex<p.pageIndex),
        t.sourcePdfPageIndex,NULL
        FROM pdf_text t JOIN pages p ON p.id=t.pageId AND p.documentId=t.documentId
        JOIN documents d ON d.id=p.documentId
        WHERE d.trashedAt IS NULL AND t.tokens MATCH :match AND instr(lower(t.content),lower(:literal))>0""")
    protected abstract suspend fun globalHits(literal: String,match: String): List<GlobalHit>

    // A bound instr argument matches '%' and '_' literally, including punctuation-only queries.
    @Query("""SELECT d.id AS documentId,d.title,'摘录备注' AS kind,x.note AS snippet,p.id AS pageId,
        (SELECT COUNT(*) FROM pages prior WHERE prior.documentId=p.documentId AND prior.pageIndex<p.pageIndex) AS pageIndex,
        x.sourcePageIndex AS sourceIndex,x.excerptId
        FROM excerpt_links x JOIN documents d ON d.id=x.sourceDocId
        JOIN documents target ON target.id=x.targetDocId
        JOIN pages p ON p.documentId=d.id AND p.sourcePdfPageIndex=x.sourcePageIndex
        WHERE (:doc IS NULL OR d.id=:doc) AND d.trashedAt IS NULL AND target.trashedAt IS NULL
        AND instr(lower(x.note),lower(:literal))>0 ORDER BY d.id,p.pageIndex,x.createdAt,x.excerptId""")
    protected abstract suspend fun noteMatches(doc: String?,literal: String): List<GlobalHit>

    suspend fun global(query: String): List<GlobalHit> {
        val literal = query.trim().take(128)
        return if (literal.isEmpty()) emptyList() else globalHits(literal,tokens(literal).split(' ').take(12).joinToString(" ")) +
            noteMatches(null,literal)
    }
}

fun List<FolderEntity>.tree(id: String): Set<String> {
    val children = groupBy { it.parentId }
    val todo = ArrayDeque(listOf(id))
    val result = mutableSetOf<String>()
    while (todo.isNotEmpty()) {
        val next = todo.removeFirst()
        if (result.add(next)) children[next]?.forEach { todo.add(it.id) }
    }
    return result
}

val LIBRARY_2_3 = object : Migration(2,3) {
    override fun migrate(db: SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE folders ADD COLUMN trashedAt INTEGER")
        db.execSQL("CREATE TABLE tags (id TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL)")
        db.execSQL("CREATE UNIQUE INDEX index_tags_title ON tags(title)")
        db.execSQL("""CREATE TABLE document_tags (documentId TEXT NOT NULL, tagId TEXT NOT NULL,
            PRIMARY KEY(documentId,tagId), FOREIGN KEY(documentId) REFERENCES documents(id) ON DELETE CASCADE,
            FOREIGN KEY(tagId) REFERENCES tags(id) ON DELETE CASCADE)""")
        db.execSQL("CREATE INDEX index_document_tags_tagId ON document_tags(tagId)")
        db.execSQL("""CREATE TABLE excerpt_links (excerptId TEXT NOT NULL PRIMARY KEY,
            targetDocId TEXT NOT NULL,targetPageId TEXT NOT NULL,sourceDocId TEXT NOT NULL,
            sourcePageIndex INTEGER NOT NULL,normalizedLeft REAL NOT NULL,normalizedTop REAL NOT NULL,
            normalizedRight REAL NOT NULL,normalizedBottom REAL NOT NULL,createdAt INTEGER NOT NULL,
            FOREIGN KEY(sourceDocId) REFERENCES documents(id) ON DELETE CASCADE,
            FOREIGN KEY(targetDocId) REFERENCES documents(id) ON DELETE CASCADE,
            FOREIGN KEY(targetPageId) REFERENCES pages(id) ON DELETE CASCADE)""")
        db.execSQL("CREATE INDEX index_excerpt_links_sourceDocId_sourcePageIndex ON excerpt_links(sourceDocId,sourcePageIndex)")
        db.execSQL("CREATE INDEX index_excerpt_links_targetPageId ON excerpt_links(targetPageId)")
        db.execSQL("CREATE INDEX index_excerpt_links_targetDocId ON excerpt_links(targetDocId)")
        db.execSQL("CREATE TABLE restore_marker (slot INTEGER NOT NULL PRIMARY KEY, token TEXT NOT NULL)")
    }
}
