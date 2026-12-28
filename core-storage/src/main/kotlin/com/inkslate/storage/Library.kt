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
    @Query("DELETE FROM documents WHERE id=:id") abstract suspend fun deleteDocument(id: String)
    @Query("DELETE FROM pages WHERE id=:id AND documentId=:doc") abstract suspend fun deletePage(doc: String,id: String)
    @Query("SELECT id FROM documents") abstract suspend fun documentIds(): List<String>

    @Transaction open suspend fun create(doc: DocumentEntity,first: PageEntity) {
        require(first.documentId == doc.id && first.pageIndex == 0)
        insertDocument(doc)
        insertPage(first)
    }
    @Transaction open suspend fun deleteTree(folder: String): List<String> {
        val before = documentIds()
        deleteFolder(folder)
        return before - documentIds().toSet()
    }
    @Transaction open suspend fun removePage(doc: String,id: String) {
        require(pages(doc).size > 1)
        deletePage(doc,id)
        // Increasing sparse indices keep the composite UNIQUE constraint valid at every step.
    }
}

@Database(entities = [FolderEntity::class,DocumentEntity::class,PageEntity::class], version = 1,exportSchema = true)
abstract class Library : RoomDatabase() {
    abstract fun dao(): LibraryDao
}
